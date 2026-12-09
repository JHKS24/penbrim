package kr.penlens.update

import android.app.Activity
import kr.penlens.ui.PenDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import kr.penlens.provider.Credentials
import kr.penlens.sync.AutoSync
import kr.penlens.update.GitHubRelease.toHex
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.Executors

internal class NextUpdater(
    private val activity: Activity,
    private val creds: Credentials,
    private val safe: () -> Boolean,
    private val report: (String) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val work = Executors.newSingleThreadExecutor()
    private var disposed = false
    private var foreground = false
    private var generation = 0
    private var checking = false
    private var installation: Int? = null
    private var waitingForPermission = false
    private var confirmation: Intent? = null
    private var pauseAutomaticInstall = false
    private var modal: PenDialog? = null
    private var stagingInstall = false
    private var ready: Ready? = null
    private var lastSyncSuccess = (AutoSync.state as? AutoSync.State.Idle)?.lastSuccess
    private data class Ready(val update: GitHubRelease.Update, val path: File)
    private val installer get() = activity.packageManager.packageInstaller
    internal var latestStatus = "Penbrim 공개 릴리스에서 확인해요."
        private set
    init {
        work.execute {
            activity.cacheDir.listFiles { f -> f.name.startsWith("penlens-next-update-") && f.name.endsWith(".apk") }
                ?.forEach { it.delete() }
            installer.mySessions.forEach { runCatching { installer.abandonSession(it.sessionId) } }
        }
    }

    private val syncObservation = AutoSync.observe { state ->
        val success = (state as? AutoSync.State.Idle)?.lastSuccess
        if (success != null && success != lastSyncSuccess) {
            lastSyncSuccess = success
            checkForUpdates(false)
        }
    }

    val currentRepo get() = GitHubRelease.effective(creds.value(REPO))
    val tokenSaved get() = creds.secret(TOKEN) != null
    val auto get() = creds.value(AUTO, "1") == "1"

    fun save(repo: String, token: String, clearToken: Boolean, automatic: Boolean) {
        val saved = GitHubRelease.stored(repo)
        val entered = token.trim()
        if (entered.isNotEmpty()) GitHubRelease.validateToken(entered)
        check(installation == null && !stagingInstall) { "설치가 끝난 뒤 변경해 주세요." }
        ++generation
        ready?.path?.delete()
        ready = null
        waitingForPermission = false
        confirmation = null
        pauseAutomaticInstall = false
        if (entered.isNotEmpty()) creds.setSecret(TOKEN, entered)
        else if (clearToken || !GitHubRelease.effective(saved).equals(currentRepo, ignoreCase = true)) creds.forgetSecret(TOKEN)
        creds.setValue(REPO, saved)
        creds.setValue(AUTO, if (automatic) "1" else "0")
        creds.setValue(LAST, "0")
        latestStatus = "업데이트 설정을 저장했어요."
    }

    fun resume() {
        foreground = true
        if (confirmation != null) {
            if (auto && !pauseAutomaticInstall) main.post { if (foreground && !disposed) offerManual() }
            return
        }
        if (waitingForPermission && activity.packageManager.canRequestPackageInstalls()) {
            waitingForPermission = false
            main.post { if (foreground && !disposed) offerManual() }
            return
        }
        checkForUpdates(false)
    }

    fun pause() { foreground = false }

    fun windowReady() {
        if (!disposed && foreground && auto && !pauseAutomaticInstall && safe() && activity.hasWindowFocus() &&
            activity.packageManager.canRequestPackageInstalls() && confirmation == null) {
            ready?.let { stage(it) }
        }
    }

    fun checkForUpdates(interactive: Boolean) {
        if (disposed || (interactive && !foreground)) return
        if (interactive && confirmation != null) { offerManual(); return }
        if (installation != null || stagingInstall || checking) {
            if (interactive) status("업데이트를 처리 중이에요.", true)
            return
        }
        if (ready != null && !interactive) {
            windowReady()
            return
        }
        val repo = currentRepo
        if (repo.isBlank()) {
            if (interactive) status("GitHub 저장소를 먼저 저장하세요.", true)
            return
        }
        if (!interactive && !foreground &&
            (activity.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager)?.isActiveNetworkMetered != false) return
        val now = System.currentTimeMillis()
        val lastCheck = creds.value(LAST).toLongOrNull() ?: 0L
        if (!UpdateCheckPolicy.due(now, lastCheck, auto, interactive)) return
        ready?.path?.delete()
        ready = null
        creds.setValue(LAST, now.toString())
        val token = creds.secret(TOKEN)
        val job = generation
        checking = true
        status("GitHub 업데이트를 확인하고 있어요.", false)
        work.execute {
            var temp: File? = null
            val result = runCatching {
                val latest = GitHubRelease.fetch(repo, token) ?: return@runCatching ResultStatus(null,
                    "안정 릴리스가 없어요. 비공개 저장소면 토큰 권한을 확인하세요.")
                val installed = installed()
                if (latest.code <= installed.longVersionCode) return@runCatching ResultStatus(null, "최신 버전을 사용 중이에요.")
                val destination = File.createTempFile("penlens-next-update-", ".apk", activity.cacheDir)
                temp = destination
                GitHubRelease.download(repo, token, latest, destination)
                verifyArchive(destination, latest)
                ResultStatus(Ready(latest, destination), "GitHub에서 ${latest.version}을 받았어요. APK를 검증했어요.")
            }
            val produced = result.getOrNull()?.candidate
            if (produced == null) temp?.delete()
            main.post callback@{
                checking = false
                if (disposed || job != generation) { produced?.path?.delete(); return@callback }
                val outcome = result.getOrNull()
                ready = outcome?.candidate
                status(outcome?.message ?: "업데이트를 확인하거나 검증하지 못했어요. 저장소와 연결을 확인하세요.", interactive && foreground)
                if (foreground && produced != null) {
                    if (interactive) offerManual()
                    else if (activity.packageManager.canRequestPackageInstalls()) windowReady()
                    else status("GitHub에서 ${produced.update.version}을 받았어요. 설정에서 설치를 허용하세요.", true)
                }
            }
        }
    }

    private data class ResultStatus(val candidate: Ready?, val message: String)

    private fun offerManual() {
        if (!foreground || disposed || modal?.isShowing == true) return
        val confirm = confirmation
        if (confirm != null) {
            if (!safe()) { status("노트와 녹음을 닫은 뒤 업데이트를 설치하세요.", true); return }
            modal = PenDialog.Builder(activity).setTitle("Android 설치 확인")
                .setMessage("Android에서 최종 설치 확인이 필요해요.")
                .setNegativeButton("나중에") { _, _ -> pauseAutomaticInstall = true }
                .setNeutralButton("설치 취소") { _, _ ->
                    pauseAutomaticInstall = true
                    confirmation = null
                    val id = installation
                    installation = null
                    if (id != null) runCatching { installer.abandonSession(id) }
                }
                .setPositiveButton("설치 확인") { _, _ ->
                    if (!safe()) return@setPositiveButton
                    confirmation = null
                    runCatching { activity.startActivity(confirm) }.onFailure {
                        installation = null
                        status("설치 확인 화면을 열지 못했어요.", true)
                    }
                }.show()
            return
        }
        val item = ready ?: return
        if (!safe()) { status("노트와 녹음을 닫은 뒤 업데이트를 설치하세요.", true); return }
        val allowed = activity.packageManager.canRequestPackageInstalls()
        modal = PenDialog.Builder(activity).setTitle("Penbrim ${item.update.version}")
            .setMessage(if (allowed) "필기는 유지되고 앱이 다시 시작될 수 있어요."
            else "Android 설정에서 Penbrim의 앱 설치를 허용해야 해요.")
            .setNegativeButton("나중에", null)
            .setPositiveButton(if (allowed) "설치" else "설정 열기") { _, _ ->
                modal = null
                if (allowed) main.postDelayed({
                    if (activity.hasWindowFocus()) stage(item)
                    else if (foreground && !disposed) status("앱이 비어 있을 때 설치를 다시 시작하세요.", true)
                }, 350L)
                else {
                    waitingForPermission = true
                    runCatching {
                        activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.fromParts("package", activity.packageName, null)))
                    }.onFailure { waitingForPermission = false; status("설치 권한 설정을 열지 못했어요.", true) }
                }
            }.show()
    }

    private fun stage(item: Ready) {
        if (!foreground || disposed || !safe() || ready !== item || installation != null || stagingInstall ||
            !activity.packageManager.canRequestPackageInstalls()) return
        stagingInstall = true
        work.execute {
            val staged = runCatching {
                verifyArchive(item.path, item.update)
                val id = installer.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(GitHubRelease.PACKAGE)
                    setSize(item.update.size)
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                })
                try {
                    installer.openSession(id).use { session ->
                        session.openWrite("base.apk", 0L, item.update.size).use { output ->
                            item.path.inputStream().use { it.copyTo(output) }
                            session.fsync(output)
                        }
                    }
                    id
                } catch (e: Exception) {
                    runCatching { installer.abandonSession(id) }
                    throw e
                }
            }
            main.post callback@{
                stagingInstall = false
                val id = staged.getOrNull()
                if (id == null) {
                    pauseAutomaticInstall = true
                    if (!disposed) status("설치 준비에 실패했어요.", true)
                    return@callback
                }
                if (!foreground || disposed || !safe() || ready !== item || !activity.hasWindowFocus()) {
                    runCatching { installer.abandonSession(id) }
                    return@callback
                }
                installation = id
                UpdateInstallReceiver.callback = ::installStatus
                modal = PenDialog.Builder(activity).setTitle("Penbrim 업데이트")
                    .setMessage("Android 설치를 확인하고 있어요.").setCancelable(false).show()
                runCatching {
                    val intent = Intent(activity, UpdateInstallReceiver::class.java).putExtra(UpdateInstallReceiver.OWN_SESSION, id)
                    val result = PendingIntent.getBroadcast(activity, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
                    installer.openSession(id).use { it.commit(result.intentSender) }
                }.onFailure {
                    modal?.dismiss()
                    modal = null
                    installation = null
                    pauseAutomaticInstall = true
                    runCatching { installer.abandonSession(id) }
                    status("Android 설치를 시작하지 못했어요.", true)
                }
                main.postDelayed({
                    if (installation == id && confirmation == null) {
                        pauseAutomaticInstall = true
                        modal?.dismiss()
                        modal = null
                        val active = runCatching { installer.getSessionInfo(id) }.getOrNull()
                        if (active == null) installation = null
                        status("설치 상태를 확인하지 못했어요.", foreground)
                    }
                }, 45_000L)
            }
        }
    }

    private fun installStatus(intent: Intent) {
        if (disposed || installation == null ||
            intent.getIntExtra(UpdateInstallReceiver.OWN_SESSION, -1) != installation) return
        modal?.dismiss()
        modal = null
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                confirmation = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                if (confirmation == null) {
                    installation = null
                    status("Android 설치 확인을 받지 못했어요.", foreground)
                } else if (foreground && safe()) offerManual()
            }
            PackageInstaller.STATUS_SUCCESS -> {
                installation = null
                confirmation = null
                ready?.path?.delete()
                ready = null
            }
            else -> {
                installation = null
                confirmation = null
                pauseAutomaticInstall = true
                status("설치가 취소됐거나 Android에서 완료하지 못했어요.", foreground)
            }
        }
    }

    fun close() {
        disposed = true
        foreground = false
        syncObservation.close()
        UpdateInstallReceiver.callback = null
        modal?.dismiss()
        ready?.path?.delete()
        work.shutdownNow()
    }

    private fun installed() = activity.packageManager.getPackageInfo(
        activity.packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))

    private fun signing(info: PackageInfo): List<String> {
        val signer = info.signingInfo?.apkContentsSigners ?: throw IOException("서명이 없어요.")
        return signer.map { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).toHex() }.sorted()
            .also { if (it.size != 1) throw IOException("서명 형식이 맞지 않아요.") }
    }

    private fun verifyArchive(file: File, update: GitHubRelease.Update) {
        val installed = installed()
        val info = activity.packageManager.getPackageArchiveInfo(file.path,
            PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))
            ?: throw IOException("APK를 읽지 못했어요.")
        if (file.length() != update.size || installed.packageName != GitHubRelease.PACKAGE ||
            info.packageName != installed.packageName || info.longVersionCode != update.code ||
            info.longVersionCode <= installed.longVersionCode || info.versionName != update.version ||
            signing(info) != signing(installed)) throw IOException("업데이트의 서명, 패키지, 버전이 맞지 않아요.")
    }

    private fun status(message: String, notify: Boolean) {
        latestStatus = message
        if (notify) report(message)
    }

    companion object {
        private const val REPO = "next.update.repo"
        private const val TOKEN = "next.update.token"
        private const val AUTO = "next.update.auto"
        private const val LAST = "next.update.last"
    }
}

class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (context.packageName == GitHubRelease.PACKAGE) callback?.invoke(intent)
    }
    companion object {
        internal const val OWN_SESSION = "penlens.update.ownSession"
        internal var callback: ((Intent) -> Unit)? = null
    }
}
