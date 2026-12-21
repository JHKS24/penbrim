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
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode
import kr.penlens.error.checkCoded
import kr.penlens.error.line
import kr.penlens.R
import kr.penlens.ui.ErrorShown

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
    internal var latestStatus = activity.getString(R.string.next_update_from_release)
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
    private val checkKey = LAST
    private val autoKey = AUTO
    val auto get() = creds.value(autoKey, "1") == "1"
    var onStatus: ((String) -> Unit)? = null

    fun save(repo: String, token: String, clearToken: Boolean, automatic: Boolean) {
        val saved = GitHubRelease.stored(repo)
        val entered = token.trim()
        if (entered.isNotEmpty()) GitHubRelease.validateToken(entered)
        checkCoded(installation == null && !stagingInstall, ErrorCode.UPD_506)
        ++generation
        ready?.path?.delete()
        ready = null
        waitingForPermission = false
        confirmation = null
        pauseAutomaticInstall = false
        if (entered.isNotEmpty()) creds.setSecret(TOKEN, entered)
        else if (clearToken || !GitHubRelease.effective(saved).equals(currentRepo, ignoreCase = true)) creds.forgetSecret(TOKEN)
        creds.setValue(REPO, saved)
        creds.setValue(autoKey, if (automatic) "1" else "0")
        creds.setValue(checkKey, "0")
        latestStatus = activity.getString(R.string.next_update_saved)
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
            if (interactive) status(activity.getString(R.string.next_update_busy), true)
            return
        }
        if (ready != null && !interactive) {
            windowReady()
            return
        }
        val repo = currentRepo
        if (repo.isBlank()) {
            if (interactive) status(activity.getString(R.string.next_update_repo_first), true)
            return
        }
        if (!interactive && !foreground &&
            (activity.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager)?.isActiveNetworkMetered != false) return
        val now = System.currentTimeMillis()
        val lastCheck = creds.value(checkKey).toLongOrNull() ?: 0L
        if (!UpdateCheckPolicy.due(now, lastCheck, auto, interactive)) return
        ready?.path?.delete()
        ready = null
        creds.setValue(checkKey, now.toString())
        val token = creds.secret(TOKEN)
        val job = generation
        checking = true
        status(activity.getString(R.string.next_update_checking), false)
        work.execute {
            var temp: File? = null
            val result = runCatching {
                val latest = GitHubRelease.fetch(repo, token) ?: return@runCatching ResultStatus(null,
                    activity.getString(R.string.next_update_no_release))
                val installed = installed()
                if (latest.code <= installed.longVersionCode) return@runCatching ResultStatus(null, activity.getString(R.string.next_update_latest))
                val destination = File.createTempFile("penlens-next-update-", ".apk", activity.cacheDir)
                temp = destination
                GitHubRelease.download(repo, token, latest, destination)
                verifyArchive(destination, latest)
                ResultStatus(Ready(latest, destination), activity.getString(R.string.next_update_downloaded, latest.version))
            }
            val produced = result.getOrNull()?.candidate
            if (produced == null) temp?.delete()
            main.post callback@{
                checking = false
                if (disposed || job != generation) { produced?.path?.delete(); return@callback }
                val outcome = result.getOrNull()
                ready = outcome?.candidate
                status(outcome?.message ?: ErrorShown.known(activity, result.exceptionOrNull()) ?: failure(ErrorCode.UPD_512), interactive && foreground)
                if (foreground && produced != null) {
                    if (interactive) offerManual()
                    else if (activity.packageManager.canRequestPackageInstalls()) windowReady()
                    else status(activity.getString(R.string.next_update_allow_install, produced.update.version), true)
                }
            }
        }
    }

    private data class ResultStatus(val candidate: Ready?, val message: String)

    private fun offerManual() {
        if (!foreground || disposed || modal?.isShowing == true) return
        val confirm = confirmation
        if (confirm != null) {
            if (!safe()) { status(activity.getString(R.string.next_update_close_first), true); return }
            modal = PenDialog.Builder(activity).setTitle(activity.getString(R.string.next_update_confirm_title))
                .setMessage(activity.getString(R.string.next_update_confirm_message))
                .setNegativeButton(activity.getString(R.string.next_update_later)) { _, _ -> pauseAutomaticInstall = true }
                .setNeutralButton(activity.getString(R.string.next_update_cancel_install)) { _, _ ->
                    pauseAutomaticInstall = true
                    confirmation = null
                    val id = installation
                    installation = null
                    if (id != null) runCatching { installer.abandonSession(id) }
                }
                .setPositiveButton(activity.getString(R.string.next_update_confirm)) { _, _ ->
                    if (!safe()) return@setPositiveButton
                    confirmation = null
                    runCatching { activity.startActivity(confirm) }.onFailure {
                        installation = null
                        status(failure(ErrorCode.UPD_513), true)
                    }
                }.show()
            return
        }
        val item = ready ?: return
        if (!safe()) { status(activity.getString(R.string.next_update_close_first), true); return }
        val allowed = activity.packageManager.canRequestPackageInstalls()
        modal = PenDialog.Builder(activity).setTitle(activity.getString(R.string.next_update_version_title, item.update.version))
            .setMessage(activity.getString(if (allowed) R.string.next_update_keeps_ink
            else R.string.next_update_allow_needed))
            .setNegativeButton(activity.getString(R.string.next_update_later), null)
            .setPositiveButton(activity.getString(if (allowed) R.string.next_update_install else R.string.next_update_open_settings)) { _, _ ->
                modal = null
                if (allowed) main.postDelayed({
                    if (activity.hasWindowFocus()) stage(item)
                    else if (foreground && !disposed) status(activity.getString(R.string.next_update_restart_when_idle), true)
                }, 350L)
                else {
                    waitingForPermission = true
                    runCatching {
                        activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.fromParts("package", activity.packageName, null)))
                    }.onFailure { waitingForPermission = false; status(failure(ErrorCode.UPD_514), true) }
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
                    if (!disposed) status(failure(ErrorCode.UPD_515), true)
                    return@callback
                }
                if (!foreground || disposed || !safe() || ready !== item || !activity.hasWindowFocus()) {
                    runCatching { installer.abandonSession(id) }
                    return@callback
                }
                installation = id
                UpdateInstallReceiver.callback = ::installStatus
                modal = PenDialog.Builder(activity).setTitle(activity.getString(R.string.next_update_dialog_title))
                    .setMessage(activity.getString(R.string.next_update_installing)).setCancelable(false).show()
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
                    status(failure(ErrorCode.UPD_516), true)
                }
                main.postDelayed({
                    if (installation == id && confirmation == null) {
                        pauseAutomaticInstall = true
                        modal?.dismiss()
                        modal = null
                        val active = runCatching { installer.getSessionInfo(id) }.getOrNull()
                        if (active == null) installation = null
                        status(failure(ErrorCode.UPD_517), foreground)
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
                    status(failure(ErrorCode.UPD_518), foreground)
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
                status(failure(ErrorCode.UPD_519), foreground)
            }
        }
    }

    fun close() {
        disposed = true
        foreground = false
        onStatus = null
        syncObservation.close()
        UpdateInstallReceiver.callback = null
        modal?.dismiss()
        ready?.path?.delete()
        work.shutdownNow()
    }

    private fun installed() = activity.packageManager.getPackageInfo(
        activity.packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))

    private fun signing(info: PackageInfo): List<String> {
        val signer = info.signingInfo?.apkContentsSigners ?: throw CodedIOException(ErrorCode.UPD_507)
        return signer.map { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).toHex() }.sorted()
            .also { if (it.size != 1) throw CodedIOException(ErrorCode.UPD_508) }
    }

    private fun verifyArchive(file: File, update: GitHubRelease.Update) {
        val installed = installed()
        val info = activity.packageManager.getPackageArchiveInfo(file.path,
            PackageManager.PackageInfoFlags.of((PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_META_DATA).toLong()))
            ?: throw CodedIOException(ErrorCode.UPD_509)
        val expectedChannel = "public"
        if (info.applicationInfo?.metaData?.getString("kr.penlens.channel") != expectedChannel ||
            file.length() != update.size || installed.packageName != GitHubRelease.PACKAGE ||
            info.packageName != installed.packageName || info.longVersionCode != update.code ||
            info.longVersionCode <= installed.longVersionCode || info.versionName != update.version ||
            signing(info) != signing(installed)) throw CodedIOException(ErrorCode.UPD_510)
    }

    private fun failure(code: ErrorCode) = ErrorShown.line(activity, code.line())

    private fun status(message: String, notify: Boolean) {
        latestStatus = message
        onStatus?.invoke(message)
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
