package kr.penlens.ui

import android.Manifest
import kr.penlens.R
import android.app.Activity
import android.content.Intent
import kr.penlens.artifact.Artifact
import kr.penlens.artifact.ArtifactFiles
import kr.penlens.artifact.ArtifactStore
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.view.View
import android.view.WindowInsets
import android.widget.EditText
import android.widget.Toast
import kr.penlens.domain.Editor
import kr.penlens.domain.Region
import kr.penlens.domain.Kind
import kr.penlens.domain.Library
import kr.penlens.domain.FolderPath
import kr.penlens.domain.Notebook
import kr.penlens.domain.Provider
import kr.penlens.domain.Question
import kr.penlens.context.Conversation
import kr.penlens.context.ConversationExport
import kr.penlens.context.ConversationStore
import kr.penlens.context.AiRecord
import kr.penlens.context.Turn
import kr.penlens.oauth.ChatGptOAuth
import kr.penlens.oauth.ChatGptSession
import kr.penlens.oauth.ChatGptOAuthException
import kr.penlens.oauth.signInHost
import android.widget.CheckBox
import android.widget.ScrollView
import kr.penlens.domain.Answer
import kr.penlens.ocr.OfflineOcr
import kr.penlens.assist.NoteAssist
import kr.penlens.assist.PdfOverlay
import kr.penlens.assist.RecordingTimeline
import kr.penlens.render.PaperView
import kr.penlens.provider.ApiConfig
import kr.penlens.provider.ApiModel
import kr.penlens.provider.ApiProblem
import kr.penlens.provider.ChatAnswer
import kr.penlens.provider.ChatPdf
import kr.penlens.provider.ChatRequest
import kr.penlens.provider.ChatTurn
import kr.penlens.provider.Credentials
import kr.penlens.provider.ModelApi
import kr.penlens.provider.GoogleDriveAuth
import kr.penlens.sync.CloudNotebooks
import kr.penlens.sync.CloudTarget
import kr.penlens.sync.DriveLocked
import kr.penlens.sync.DriveOnlyNotes
import kr.penlens.sync.DriveSeal
import kr.penlens.sync.DriveTokens
import kr.penlens.sync.DriveUnsealed
import kr.penlens.sync.GoogleDriveTarget
import kr.penlens.sync.SyncGate
import kr.penlens.sync.WebDavConfig
import kr.penlens.sync.googleDriveAccount
import android.graphics.Bitmap
import android.view.WindowManager
import kr.penlens.render.PdfPages
import kr.penlens.render.PdfExport
import kr.penlens.render.PagePainter
import kr.penlens.domain.PaperSize
import kr.penlens.domain.PageOperation
import kr.penlens.storage.NotePaper
import kr.penlens.storage.SamsungNoteImport
import kr.penlens.storage.LocalNotebooks
import kr.penlens.storage.LocalRecorder
import kr.penlens.storage.PageManagement
import kr.penlens.storage.PageImages
import kr.penlens.storage.TypedBlocks
import java.io.IOException
import kr.penlens.error.ErrorCode
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorLog
import kr.penlens.error.ErrorText

class NoteWindowActivity : MainActivity()

open class MainActivity : Activity() {
    private val documentWindow get() = this is NoteWindowActivity
    private var openingNote: String? = null
    private var recordPage: Pair<String, Int>? = null
    private var openChatAt: Pair<String, String?>? = null
    private val windowNote get() = active?.editor?.notebook?.id ?: openingNote

    private val ui by lazy { Ui(this) }
    private val storage by lazy { LocalNotebooks(this) }
    private val pdfPages = lazy { PdfPages(storage::pdf) }
    private val pdf by pdfPages
    private val library by lazy { Library(storage, pdf::pageCount) }
    private val typed by lazy { TypedBlocks(this) }
    private val pageManagement by lazy { PageManagement(this,storage,typed) }
    private val recorder by lazy { LocalRecorder(this) }
    private val artifactStore by lazy { ArtifactStore(this) }
    private val artifactUi by lazy { ArtifactScreen(ui, artifactStore) }
    private var noteArtifacts: AutoCloseable? = null
    private var artifacts = false
    private var artifact: Artifact? = null
    private var runArtifact = false
    private var exportNotebookId: String? = null
    private var exportPdfAnnotated = true
    private var exportArtifactId: String? = null
    private var chatExportFile: String? = null
    private val importWorker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var artifactImporting = false
    private val notePaper by lazy { NotePaper(this) }
    private val pageImages by lazy { PageImages(this) }
    private val thumbWorker = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "penlens-thumbs").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 2 }
    }
    private var libraryUi: LibraryScreen? = null
    private val credentials by lazy { Credentials(this) }
    private val ocr by lazy { OfflineOcr() }
    private val conversation by lazy { ConversationStore(this).also { it.onForget = ::forgetKept } }
    private val account by lazy { ChatGptOAuth() }
    private val sessionLock = Any()
    private var oauthAttempt: ChatGptOAuth.Attempt? = null
    private var oauthSerial = 0
    private val cloud by lazy {
        CloudNotebooks(applicationContext, storage, kr.penlens.sync.MacTranscription(applicationContext) { driveConnected() })
    }
    private val driveAuth by lazy { GoogleDriveAuth(this) }
    private var driveStatus: ((String) -> Unit)? = null
    private var reconnectShown = false
    private val calls = java.util.concurrent.Executors.newFixedThreadPool(3)
    private data class ModelCache(val data: List<ApiModel>, val at: Long)
    private val modelCache = mutableMapOf<Provider, ModelCache>()
    private val modelRequest = mutableMapOf<Provider, Int>()
    private var videoView: android.webkit.WebView? = null
    private var framePrompt: Pair<String, String>? = null
    private var audioPlayback: TimedPlaybackDialog.Handle? = null
    private var recordingTimeline: RecordingTimeline.Session? = null
    private val speechEngines: SpeechEngines by lazy { DeviceSpeechEngines(this) { credentials.secret("api.OPENAI") } }
    private val listening by lazy { LiveListening(this) { LiveListening.testEngines ?: speechEngines } }
    private var afterMicrophone: (() -> Unit)? = null
    private var afterLocalNetwork: (() -> Unit)? = null
    private var askedLocalNetwork = false
    private var visible = false
    private val lecture by lazy {
        LectureCatchUp(this, ui, { credentials.secret("api.OPENAI") }, ::render, listening).apply {
            onPlace = { guess -> active?.lecturePlaceChanged(guess) }
        }
    }
    private var cloudBusy = false
    @Volatile private var openAfterSync: String? = null
    private var awayIds: Set<String> = emptySet()
    private var cloudDialog: ProgressPenDialog? = null
    private var active: EditorScreen? = null
    @androidx.annotation.VisibleForTesting internal val activeEditor: EditorScreen? get() = active
    private var selected = LibraryScreen.ALL
    private var settings = false
    private val nextUpdater by lazy {
        if (documentWindow || packageName != kr.penlens.update.GitHubRelease.PACKAGE) null
        else kr.penlens.update.NextUpdater(this, credentials, {
            windows.none { it.windowNote != null } && artifact == null && noteArtifacts == null && videoView == null &&
                recorder.since == null && !cloudBusy && !artifactImporting && exportNotebookId == null &&
                exportArtifactId == null && oauthAttempt == null && !isFinishing && !isDestroyed
        }, ::toast)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        Palette.dark = wantsDark(resources.configuration)
        kr.penlens.render.NoteColors.screen = Palette.dark && noteDark()
        AiMark.toolbarOnly = aiMarkToolbar()
        kr.penlens.render.TextFace.load(this)
        setTheme(if (Palette.dark) R.style.PenLensDark else R.style.PenLensLight)
        super.onCreate(savedInstanceState)
        if (android.os.Build.VERSION.SDK_INT < 35) window.setDecorFitsSystemWindows(false)
        applyScreenMode()
        ExitReport.install(this)
        kr.penlens.provider.ApiUsage.shared = kr.penlens.provider.ApiUsage(getSharedPreferences("penlens-api-usage", MODE_PRIVATE))
        windows.add(this)
        watchAutoSync()
        macTranscription.onImported = { _, item, _ -> if (visible) toast(this@MainActivity.getString(R.string.note_mac_transcript_added, item.name)) }
        runCatching { pageManagement.recover() }.onFailure { toast(this@MainActivity.getString(R.string.note_page_recovery_failed)) }
        recorder.recover { saved -> if (saved > 0) runOnUiThread { toast(resources.getQuantityString(R.plurals.rec_recovered_n, saved, saved)) } }
        runCatching { storage.removeUntouchedSamples() }
        storage.inkStore.migrateLegacy()
        selected = savedInstanceState?.getString("folder") ?: selected
        settings = savedInstanceState?.getBoolean("settings") ?: false
        artifacts = savedInstanceState?.getBoolean("artifacts") ?: false
        artifact = savedInstanceState?.getString("artifactId")?.let { id -> artifactStore.list().find { it.id == id } }
        exportNotebookId = savedInstanceState?.getString("exportNotebook")
        exportPdfAnnotated = savedInstanceState?.getBoolean("exportPdfAnnotated", true) ?: true
        chatExportFile = savedInstanceState?.getString("chatExport")
        exportArtifactId = savedInstanceState?.getString("exportArtifact")
        runArtifact = artifact?.let { artifactStore.scriptsAllowed(it) } ?: false
        val document = savedInstanceState?.getString("notebook")
        val previous = document?.let { key -> library.all().find { it.id == key } }
        if (previous != null) open(previous) else if (!documentWindow) render()
        if (!documentWindow) publishShortcuts()
        if (savedInstanceState == null || documentWindow && previous == null) handleLaunch(intent)
        ExitReport.pending(this)?.let(::showExitReport)
    }

    private fun showExitReport(report: ExitReport.Report) {
        PenDialog.Builder(this).setTitle(this@MainActivity.getString(R.string.label_penlens_closed_unexpectedly))
            .setMessage(report.headline + this@MainActivity.getString(R.string.label_if_a_recording_was_in_progress_the_audio))
            .setNegativeButton(this@MainActivity.getString(R.string.c_close), null)
            .setPositiveButton(this@MainActivity.getString(R.string.label_copy_report)) { _, _ ->
                val clip = android.content.ClipData.newPlainText(this@MainActivity.getString(R.string.label_penlens_exit_report), report.details)
                runCatching { getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(clip) }
                    .onSuccess { toast(this@MainActivity.getString(R.string.label_report_copied)) }.onFailure { toast(this@MainActivity.getString(R.string.label_could_not_copy_the_report)) }
            }.show()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleLaunch(intent)
    }

    private fun handleLaunch(intent: Intent?) {
        if (intent?.hasExtra("tutorFake") == true && applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0)
            kr.penlens.tutor.TutorFake.on = intent.getBooleanExtra("tutorFake", false)
        if (documentWindow) {
            val id = intent?.data?.lastPathSegment
            if (id != null && intent.getBooleanExtra("openChat", false)) {
                val turn = intent.getStringExtra("chatTurn")
                if (active?.editor?.notebook?.id == id) active?.openSession(turn) else openChatAt = id to turn
            }
            if (id != null && intent.hasExtra("recordPage")) {
                val slot = intent.getIntExtra("recordPage", 0)
                if (active?.editor?.notebook?.id == id) active?.showRecordPage(slot) else recordPage = id to slot
            }
            if (id != null && windowNote == id) return
            val note = library.all().firstOrNull { it.id == id && it.id !in storage.trashed() }
            if (note == null) { toast(this@MainActivity.getString(R.string.ui_could_not_find_the_note)); finishAndRemoveTask() } else open(note)
            return
        }
        when (intent?.action) {
            RecordingService.OPEN_RECORDING -> windows.firstOrNull { it.recordingOn }?.active?.editor?.notebook?.let { openWindow(it, adjacent = false) }
            Intent.ACTION_VIEW -> intent.data?.takeIf { it.scheme == "content" }?.let { uri ->
                if (kindOf(uri, intent.type) == ImportKind.SAMSUNG) {
                    intent.action = Intent.ACTION_MAIN
                    importSamsungNote(uri, external = true)
                } else importPdf(uri, filename(uri), external = true)
            }
            ACTION_NEW_NOTE -> {
                intent.action = Intent.ACTION_MAIN
                if (active != null) closeEditor()
                createNote()
            }
            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> {
                val uris = handedOver(intent)
                intent.action = Intent.ACTION_MAIN
                if (uris.size == 1 && uris.first().scheme == "content" && (intent.type in ARTIFACT_TYPES ||
                    (intent.type == null || intent.type in setOf("*/*", "application/octet-stream")) &&
                    filename(uris.first()).substringAfterLast('.').lowercase() in setOf("html", "htm", "svg", "zip"))) {
                    val noteId = active?.editor?.notebook?.id
                    importArtifact(uris.first(), noteId, fromShare = true)
                    return
                }
                if (uris.isEmpty()) {
                    val shared = intent.getStringExtra(Intent.EXTRA_HTML_TEXT) ?: intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
                    if (!shared.isNullOrBlank()) {
                        if (ArtifactFiles.validLink(shared.trim())) linkArtifact(shared.trim())
                        else pasteArtifact(shared)
                    }
                    return
                }
                if (active != null) closeEditor()
                importFiles(uris, intent.type)
            }
        }
    }

    private fun handedOver(intent: Intent): List<Uri> {
        val list = ArrayList<Uri>()
        when (intent.action) {
            Intent.ACTION_VIEW -> intent.data?.let { list += it }
            Intent.ACTION_SEND -> intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)?.let { list += it }
            Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)?.let { list += it }
        }
        if (list.isEmpty()) intent.clipData?.let { clip -> for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { list += it } }
        return list
    }

    private var shortcutLocale: java.util.Locale? = null
    private fun publishShortcuts() = runCatching {
        val locale = resources.configuration.locales[0]
        if (shortcutLocale == locale) return@runCatching
        val manager = getSystemService(android.content.pm.ShortcutManager::class.java) ?: return@runCatching
        val newNote = android.content.pm.ShortcutInfo.Builder(this, "new-note")
            .setShortLabel(this@MainActivity.getString(R.string.library_new_note)).setLongLabel(this@MainActivity.getString(R.string.label_create_a_new_note))
            .setIcon(android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_notebook_pen))
            .setIntent(Intent(this, MainActivity::class.java).setAction(ACTION_NEW_NOTE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            .build()
        manager.dynamicShortcuts = listOf(newNote)
        shortcutLocale = locale
    }

    private fun showContent(content: android.view.View) {
        val root = object : android.widget.FrameLayout(this) {
            override fun dispatchKeyEventPreIme(event: android.view.KeyEvent) = airKey(event) || super.dispatchKeyEventPreIme(event)
        }.apply {
            setBackgroundColor(Palette.bg)
            setOnApplyWindowInsetsListener { frame, insets ->
                val area = insets.getInsets(WindowInsets.Type.systemBars() or
                    WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                frame.setPadding(area.left, area.top, area.right, area.bottom)
                WindowInsets.CONSUMED
            }
            addView(content, android.widget.FrameLayout.LayoutParams(-1,-1))
        }
        setContentView(root)
        root.requestApplyInsets()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("folder", selected)
        outState.putBoolean("settings", settings)
        outState.putString("notebook", active?.editor?.notebook?.id)
        outState.putBoolean("artifacts", artifacts)
        outState.putString("artifactId", artifact?.id)
        outState.putString("exportNotebook", exportNotebookId)
        outState.putBoolean("exportPdfAnnotated", exportPdfAnnotated)
        outState.putString("chatExport", chatExportFile)
        outState.putString("exportArtifact", exportArtifactId)
        super.onSaveInstanceState(outState)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyScreenMode(newConfig)
        if (!documentWindow) publishShortcuts()
        render()
    }

    private val screenPrefs get() = getSharedPreferences("penlens-screen", MODE_PRIVATE)

    private fun wantsDark(config: Configuration) = when (getSharedPreferences("penlens-screen", MODE_PRIVATE).getString(SCREEN_MODE, "system")) {
        "light" -> false
        "dark" -> true
        else -> (config.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }

    private fun applyScreenMode(config: Configuration = resources.configuration): Boolean {
        val dark = wantsDark(config)
        val notes = dark && noteDark()
        val changed = dark != Palette.dark || notes != kr.penlens.render.NoteColors.screen
        Palette.dark = dark
        kr.penlens.render.NoteColors.screen = notes
        if (changed) setTheme(if (dark) R.style.PenLensDark else R.style.PenLensLight)
        window.decorView.setBackgroundColor(Palette.bg)
        val light = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
            android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(if (dark) 0 else light, light)
        return changed
    }

    private fun noteDark() = screenPrefs.getBoolean(NOTE_DARK, true)

    private fun aiMarkToolbar() = screenPrefs.getBoolean(AI_MARK_TOOLBAR, false)

    private fun setAiMarkToolbar(on: Boolean) {
        screenPrefs.edit().putBoolean(AI_MARK_TOOLBAR, on).apply()
        AiMark.toolbarOnly = on
        render()
    }

    private fun setNoteDark(on: Boolean) {
        screenPrefs.edit().putBoolean(NOTE_DARK, on).apply()
        kr.penlens.render.NoteColors.screen = Palette.dark && on
        render()
    }

    private fun setScreenMode(mode: String) {
        screenPrefs.edit().putString(SCREEN_MODE, mode).apply()
        if (applyScreenMode()) render()
    }

    @Deprecated("Legacy back dispatch; activity opts out of predictive back")
    override fun onBackPressed() {
        when {
            settings -> closeSettings()
            artifact != null -> closeArtifact()
            artifacts -> leaveArtifacts()
            active?.back() == true -> Unit
            active != null -> closeEditor()
            libraryUi?.back() == true -> Unit
            selected != LibraryScreen.ALL -> { settings = false; selected = LibraryScreen.up(selected); render() }
            else -> super.onBackPressed()
        }
    }

    private var pendingOne: ((Uri?) -> Unit)? = null

    @Suppress("DEPRECATION")
    fun openOne(types: Array<String>, done: (Uri?) -> Unit) {
        pendingOne = done
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (types.size == 1) types[0] else "*/*"
            if (types.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, types)
        }, PICK_ONE)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == PICK_ONE) {
            val done = pendingOne ?: return
            pendingOne = null
            done(data?.data?.takeIf { resultCode == RESULT_OK })
            return
        }
        if (requestCode == DRIVE_AUTH) {
            val status = driveStatus ?: ::toast
            driveStatus = null
            if (resultCode != RESULT_OK) { status(this@MainActivity.getString(R.string.label_google_sign_in_canceled)); return }
            runCatching { driveAuth.finish(data) }.fold(
                { driveAuthorized(it.accessToken, status) }, { status(ErrorShown.line(this@MainActivity, GoogleDriveAuth.line(it))) })
            return
        }
        if (requestCode == IMPORT_SAMSUNG) {
            if (resultCode == RESULT_OK) data?.data?.let { importSamsungNote(it) }
            return
        }
        if (requestCode == IMPORT) {
            if (resultCode != RESULT_OK || data == null) return
            val picked = ArrayList<Uri>()
            data.clipData?.let { clip -> for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { picked += it } }
            if (picked.isEmpty()) data.data?.let { picked += it }
            importFiles(picked)
            return
        }
        if (requestCode == IMPORT_FOLDER) {
            val tree = data?.data
            if (resultCode != RESULT_OK || tree == null) return
            val wait = importProgress(getString(R.string.main2_finding_pdfs))
            background({ pdfsInTree(tree) }) { result ->
                wait.dismiss()
                val found = result.getOrDefault(emptyList())
                if (found.isEmpty()) toast(getString(R.string.main2_no_pdfs_in_folder)) else importFiles(found)
            }
            return
        }
        if (requestCode == PICK_PAGE_IMAGES || requestCode == PICK_PAGE_PDF) {
            val picked = ArrayList<Uri>()
            if (resultCode == RESULT_OK && data != null) {
                data.clipData?.let { clip -> for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { picked += it } }
                if (picked.isEmpty()) data.data?.let { picked += it }
            }
            active?.insertPages(picked, requestCode == PICK_PAGE_PDF)
            return
        }
        if (requestCode == AI_PICTURES || requestCode == AI_FILES) {
            val deliver = pendingAttach
            pendingAttach = null
            val picked = ArrayList<Uri>()
            if (resultCode == RESULT_OK && data != null) {
                data.clipData?.let { clip -> for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { picked += it } }
                if (picked.isEmpty()) data.data?.let { picked += it }
            }
            if (deliver == null || picked.isEmpty()) return
            val named = picked.map { it to filename(it) }
            background({
                ChatAttachments.sweep(this)
                val problems = mutableListOf<String>()
                val copies = named.mapNotNull { (uri, name) ->
                    runCatching { ChatAttachments.copy(this, uri, name, contentResolver.getType(uri)) }
                        .onFailure { problems += it.shown(this@MainActivity) ?: name }.getOrNull()
                }
                copies to problems
            }) { result ->
                val (copies, problems) = result.getOrElse { emptyList<ChatAttachment>() to listOf(it.shown(this@MainActivity).orEmpty()) }
                if (problems.isNotEmpty()) toast(problems.joinToString("\n"))
                if (copies.isNotEmpty()) deliver(copies)
            }
            return
        }
        val uri = data?.data
        if (requestCode == PICK_IMAGE) {
            if (resultCode == RESULT_OK && uri != null)
                active?.insertImage(android.graphics.ImageDecoder.createSource(contentResolver, uri))
            return
        }
        if (requestCode == TAKE_PHOTO) {
            val file = photoFile
            photoFile = null
            if (resultCode == RESULT_OK && file != null && file.length() > 0)
                active?.insertImage(android.graphics.ImageDecoder.createSource(file)) { file.delete() } ?: file.delete()
            else file?.delete()
            return
        }
        if (requestCode == LOCAL_VIDEO) {
            if (resultCode == RESULT_OK && uri != null) localVideoStudy(uri)
            return
        }
        if (requestCode == VIDEO_IMAGE) {
            val requested = framePrompt
            framePrompt = null
            if (resultCode == RESULT_OK && uri != null && requested != null) {
                try {
                    val source = android.graphics.ImageDecoder.createSource(contentResolver, uri)
                    val bitmap = android.graphics.ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                        val scale = minOf(1f, 1440f / maxOf(info.size.width, info.size.height))
                        decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1),
                            (info.size.height * scale).toInt().coerceAtLeast(1))
                        decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                    }
                    askInContext(requested.first, "영상 이미지 질문", bitmap, requested.second, getString(R.string.chat_ref_video_image))
                } catch (_: Exception) { toast(this@MainActivity.getString(R.string.image_read_failed)) }
            }
            return
        }
        if (requestCode == EXPORT_CHAT) {
            val file = chatExportFile?.let { java.io.File(cacheDir, "exports/$it") }
            chatExportFile = null
            if (file != null && resultCode == RESULT_OK && uri != null) background({
                val output = contentResolver.openOutputStream(uri, "wt") ?: throw CodedIOException(ErrorCode.SYS_001, this@MainActivity.getString(R.string.label_could_not_open_the_save_location))
                output.use { out -> file.inputStream().use { it.copyTo(out) } }
                file.delete()
            }) { result -> toast(if (result.isSuccess) this@MainActivity.getString(R.string.ui_conversation_exported) else this@MainActivity.getString(R.string.ui_could_not_save_the_conversation_file)) }
            else file?.delete()
            return
        }
        if (requestCode == EXPORT_PDF) {
            val id = exportNotebookId
            exportNotebookId = null
            if (resultCode == RESULT_OK && uri != null && id != null) writeNotebookExport(uri, id, exportPdfAnnotated)
            return
        }
        if (requestCode == EXPORT_RECORDING) {
            val item = exportRecording
            exportRecording = null
            if (resultCode == RESULT_OK && uri != null && item != null) writeRecordingExport(uri, item)
            return
        }
        if (requestCode == EXPORT_ARTIFACT) {
            val id = exportArtifactId
            exportArtifactId = null
            if (resultCode == RESULT_OK && uri != null && id != null) writeArtifactExport(uri, id)
            return
        }
        if (uri == null || resultCode != RESULT_OK) return
        if (requestCode == IMPORT_NOTE_ARTIFACT) {
            importArtifact(uri, active?.editor?.notebook?.id)
            return
        }
        if (requestCode == IMPORT_ARTIFACT) {
            importArtifact(uri)
            return
        }
        if (requestCode != ATTACH) return
        val name = filename(uri)
        val editor = active?.editor ?: return
        importWorker.execute {
            val message = try {
                (contentResolver.openInputStream(uri) ?: throw IOException()).use { editor.attach(name, it) }
                this@MainActivity.getString(R.string.label_attachment_saved_to_this_device)
            } catch (_: IOException) {
                this@MainActivity.getString(R.string.label_could_not_read_the_file)
            } catch (_: SecurityException) {
                this@MainActivity.getString(R.string.label_the_file_is_locked_or_access_was_denied)
            }
            runOnUiThread { if (!isDestroyed) toast(message) }
        }
    }

    private fun importFiles(uris: List<Uri>, mimeHint: String? = null) {
        val files = uris.distinct()
        if (files.isEmpty()) return
        val kinds = files.map { kindOf(it, mimeHint) }
        val pdfs = kinds.count { it == ImportKind.PDF }
        when {
            files.size == 1 && kinds.first() == ImportKind.SAMSUNG -> importSamsungNote(files.first())
            ImportKind.SAMSUNG in kinds -> importSeparately(files, kinds)
            files.size == 1 && pdfs == 1 -> importPdf(files[0], filename(files[0]))
            pdfs == 0 -> importTogether(files)
            else -> PenDialog.Builder(this)
                .setMessage(this@MainActivity.getString(R.string.ui_import_these_pdfs_as_one_note_or_as_separate_notes))
                .setPositiveButton(this@MainActivity.getString(R.string.ui_create_one_note)) { _, _ -> importTogether(files) }
                .setNegativeButton(this@MainActivity.getString(R.string.ui_create_separate_notes)) { _, _ -> importSeparately(files) }
                .setNeutralButton(this@MainActivity.getString(R.string.c_cancel), null)
                .show()
        }
    }

    private enum class ImportKind { PDF, IMAGE, SAMSUNG, OTHER }

    private fun kindOf(uri: Uri, mimeHint: String? = null): ImportKind {
        val type = runCatching { contentResolver.getType(uri) }.getOrNull().orEmpty()
        val name = filename(uri).lowercase()
        return when {
            name.endsWith(".sdocx") || (!name.endsWith(".pdf") && (type in SAMSUNG_TYPES || mimeHint in SAMSUNG_TYPES)) -> ImportKind.SAMSUNG
            type == "application/pdf" || name.endsWith(".pdf") -> ImportKind.PDF
            type.startsWith("image/") || Regex("\\.(jpe?g|png|webp|heic|heif|gif|bmp)$").containsMatchIn(name) -> ImportKind.IMAGE
            else -> ImportKind.OTHER
        }
    }

    private fun titleOf(uri: Uri) = filename(uri).replace(Regex("\\.[A-Za-z0-9]{1,5}$"), "").ifBlank { "가져온 노트" }

    private fun pdfsInTree(tree: Uri): List<Uri> {
        val found = ArrayList<Pair<String, Uri>>()
        fun walk(parentId: String, path: String, depth: Int) {
            if (depth > 12) return
            val children = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
            contentResolver.query(children, arrayOf(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE), null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1).orEmpty()
                    if (name.startsWith(".")) continue
                    val mime = c.getString(2).orEmpty()
                    if (mime == android.provider.DocumentsContract.Document.MIME_TYPE_DIR) walk(id, "$path$name/", depth + 1)
                    else if (mime == "application/pdf" || name.lowercase().endsWith(".pdf"))
                        found += "$path$name" to android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, id)
                }
            }
        }
        walk(android.provider.DocumentsContract.getTreeDocumentId(tree), "", 0)
        return found.sortedWith(compareBy(kr.penlens.domain.NaturalOrder) { it.first }).map { it.second }
    }

    @Suppress("DEPRECATION")
    private fun importProgress(message: String) =
        ProgressPenDialog(this).apply { setMessage(message); setCancelable(false); show() }

    private fun importSeparately(files: List<Uri>, kinds: List<ImportKind> = files.map { kindOf(it) }) {
        val folder = folderFor("")
        val wait = importProgress(this@MainActivity.getString(R.string.label_importing_files_1, files.size))
        background({
            var done = 0
            val warnings = mutableListOf<String>()
            files.forEachIndexed { i, uri ->
                runOnUiThread { wait.setMessage(this@MainActivity.getString(R.string.import_many_progress, i + 1, files.size)) }
                runCatching {
                    if (kinds[i] == ImportKind.SAMSUNG) {
                        val name = filename(uri)
                        val added = SamsungNoteImport.read(this, storage, uri, name, folder)
                        if (added.warnings.isNotEmpty()) warnings += "$name: " + added.warnings.joinToString { ErrorShown.plain(this@MainActivity, it) }
                        return@runCatching
                    }
                    val bytes = (contentResolver.openInputStream(uri) ?: throw IOException()).use { it.readBytes() }
                    if (bytes.size > 4 && String(bytes, 0, 5, Charsets.ISO_8859_1) == "%PDF-")
                        library.importPdf(titleOf(uri), folder, bytes.inputStream())
                    else mergedImport(listOf(uri), titleOf(uri), folder).first
                }.onSuccess { done++ }.onFailure { error ->
                    if (kinds[i] == ImportKind.SAMSUNG) warnings += "${filename(uri)}: ${error.shown(this@MainActivity) ?: getString(R.string.fallback_file_read_failed)}"
                }
            }
            done to warnings.toList()
        }) { result ->
            wait.dismiss()
            val (done, warnings) = result.getOrElse { 0 to emptyList() }
            render()
            if (warnings.isEmpty()) importReport(done, files.size)
            else PenDialog.Builder(this).setTitle(this@MainActivity.getString(R.string.import_some_files, files.size, done))
                .setMessage(warnings.joinToString("\n") + this@MainActivity.getString(R.string.import_samsung_originals))
                .setPositiveButton(this@MainActivity.getString(R.string.c_close), null).show()
        }
    }

    private fun importTogether(files: List<Uri>) {
        val folder = folderFor("")
        val wait = importProgress(if (files.size == 1) this@MainActivity.getString(R.string.label_importing) else this@MainActivity.getString(R.string.label_combining_files_into_one_note, files.size))
        background({ mergedImport(files, titleOf(files[0]), folder) }) { result ->
            wait.dismiss()
            result.fold({ (book, done) ->
                if (done < files.size) importReport(done, files.size)
                open(book)
            }, { importReport(0, files.size) })
        }
    }

    private fun mergedImport(files: List<Uri>, title: String, folder: String): Pair<Notebook, Int> {
        val temp = java.io.File.createTempFile("import", ".pdf", cacheDir)
        try {
            var done = 0
            java.io.BufferedOutputStream(java.io.FileOutputStream(temp)).use { out ->
                val merge = kr.penlens.render.PdfMerge(out)
                for (uri in files) runCatching {
                    val bytes = (contentResolver.openInputStream(uri) ?: throw IOException()).use { it.readBytes() }
                    if (bytes.size > 4 && String(bytes, 0, 5, Charsets.ISO_8859_1) == "%PDF-") merge.addPdf(bytes)
                    else { val (jpeg, w, h) = pictureAsJpeg(uri); merge.addJpeg(jpeg, w, h) }
                }.onSuccess { done++ }
                merge.finish()
            }
            val book = temp.inputStream().use { library.importPdf(title, folder, it) }
            return book to done
        } finally { temp.delete() }
    }

    private fun pictureAsJpeg(uri: Uri): Triple<ByteArray, Int, Int> {
        val source = android.graphics.ImageDecoder.createSource(contentResolver, uri)
        val picture = android.graphics.ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val scale = minOf(1f, 3000f / maxOf(info.size.width, info.size.height))
            decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1), (info.size.height * scale).toInt().coerceAtLeast(1))
            decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
        }
        val flat = if (!picture.hasAlpha()) picture else
            android.graphics.Bitmap.createBitmap(picture.width, picture.height, android.graphics.Bitmap.Config.ARGB_8888).also {
                val c = android.graphics.Canvas(it); c.drawColor(android.graphics.Color.WHITE); c.drawBitmap(picture, 0f, 0f, null)
            }
        val out = java.io.ByteArrayOutputStream()
        flat.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, out)
        return Triple(out.toByteArray(), flat.width, flat.height)
    }

    private fun importReport(done: Int, total: Int) = when {
        done == total -> toast(resources.getQuantityString(R.plurals.imported_n_files, total, total))
        done == 0 -> toast(if (total == 1) this@MainActivity.getString(R.string.ui_could_not_import_this_file_it_may_be_damaged_or_unsupported)
            else this@MainActivity.getString(R.string.import_many_failure, total))
        else -> toast(this@MainActivity.getString(R.string.import_files_summary, total, done, total - done))
    }

    private fun importSamsungNote(uri: Uri, external: Boolean = false) {
        val name = filename(uri)
        if (name.endsWith(".sdoc", true) || name.endsWith(".spd", true)) {
            toast(this@MainActivity.getString(R.string.ui_save_the_note_in_samsung_notes_format_sdocx_and_try_again)); return
        }
        val folder = folderFor("")
        val wait = importProgress(this@MainActivity.getString(R.string.import_samsung_wait))
        background({ SamsungNoteImport.read(this, storage, uri, name, folder, external) }) { result ->
            wait.dismiss()
            result.fold({ added ->
                fun showNote() { if (external) openWindow(added.notebook, adjacent = false) else open(added.notebook) }
                if (added.warnings.isEmpty()) {
                    showNote()
                    if (!added.reopened) toast(this@MainActivity.getString(R.string.import_samsung_counts, added.notebook.pages, added.strokes))
                } else {
                    if (active == null) render()
                    PenDialog.Builder(this).setTitle(this@MainActivity.getString(R.string.imp_title))
                    .setMessage(this@MainActivity.getString(R.string.import_samsung_counts_line, added.notebook.pages, added.strokes) +
                        added.warnings.joinToString("\n") { ErrorShown.plain(this@MainActivity, it) } + this@MainActivity.getString(R.string.import_samsung_original))
                    .setPositiveButton(this@MainActivity.getString(R.string.imp_open)) { _, _ -> showNote() }.setNegativeButton(this@MainActivity.getString(R.string.c_close), null).show()
                }
            }, { error ->
                val message = if (error is SecurityException) this@MainActivity.getString(R.string.label_access_to_the_selected_file_was_denied) else error.shown(this@MainActivity)
                PenDialog.Builder(this).setTitle(this@MainActivity.getString(R.string.ui_could_not_import_the_samsung_note))
                    .setMessage(message ?: this@MainActivity.getString(R.string.ui_choose_a_sdocx_file)).setPositiveButton(this@MainActivity.getString(R.string.c_close), null).show()
            })
        }
    }

    private fun importPdf(uri: Uri, name: String, external: Boolean = false) {
        val title = name.replace(Regex("(?i)\\.pdf$"), "").ifBlank { "PDF" }
        val folder = folderFor("")
        @Suppress("DEPRECATION")
        val wait = ProgressPenDialog(this).apply { setMessage(this@MainActivity.getString(R.string.import_pdf_wait)); setCancelable(false); show() }
        importWorker.execute {
            val result = runCatching {
                val input = contentResolver.openInputStream(uri) ?: throw IOException()
                input.use { source ->
                    if (!external) return@use library.importPdf(title, folder, source)
                    val tmp = java.io.File.createTempFile("view-pdf-", ".pdf", cacheDir)
                    try {
                        val digest = java.security.MessageDigest.getInstance("SHA-256")
                        tmp.outputStream().use { java.security.DigestInputStream(source, digest).copyTo(it) }
                        val hash = android.util.Base64.encodeToString(digest.digest(), android.util.Base64.NO_WRAP)
                        val sources = getSharedPreferences("pdf-view-sources", MODE_PRIVATE)
                        val key = "$uri#$hash"
                        val oldId = sources.getString(key, null)
                        library.all().firstOrNull { it.id == oldId && it.id !in storage.trashed() }
                            ?: tmp.inputStream().use { library.importPdf(title, folder, it) }.also {
                                sources.edit().putString(key, it.id).apply()
                            }
                    } finally { tmp.delete() }
                }
            }
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                wait.dismiss()
                result.fold({ if (external) openWindow(it, adjacent = false) else open(it) }, { error ->
                    toast(if (error is SecurityException) this@MainActivity.getString(R.string.ui_the_file_is_locked_or_read_permission_is_missing) else this@MainActivity.getString(R.string.ui_could_not_read_the_pdf_it_may_be_damaged))
                })
            }
        }
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean = airKey(event) || super.dispatchKeyEvent(event)

    private fun airKey(event: android.view.KeyEvent): Boolean {
        val code = event.keyCode
        val button = code == android.view.KeyEvent.KEYCODE_AT || code == android.view.KeyEvent.KEYCODE_POUND
        val swipe = code == android.view.KeyEvent.KEYCODE_F7 || code == android.view.KeyEvent.KEYCODE_F8
        val fromKeyboard = event.device?.isVirtual == false || event.flags and android.view.KeyEvent.FLAG_SOFT_KEYBOARD != 0
        val typing = button && currentFocus is android.widget.EditText && fromKeyboard
        if ((button || swipe) && !typing && active != null) {
            if (!settings && !artifacts && event.action == android.view.KeyEvent.ACTION_DOWN && (swipe || event.repeatCount == 0))
                active?.airAction(code)
            return true
        }
        return false
    }

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean {
        if (!settings && !artifacts && active?.key(keyCode, event) == true) return true
        if (keyCode == android.view.KeyEvent.KEYCODE_ESCAPE) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: android.view.KeyEvent): Boolean {
        if (keyCode == android.view.KeyEvent.KEYCODE_ESCAPE && !event.isCanceled) {
            @Suppress("DEPRECATION") onBackPressed()
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == NOTIFY || (requestCode == RECORD && permissions.contains(Manifest.permission.POST_NOTIFICATIONS)))
            getSharedPreferences("penlens-recording", MODE_PRIVATE).edit().putBoolean("asked-notifications", true).apply()
        if (requestCode == NOTIFY) {
            val since = recorder.since
            val book = active?.editor?.notebook
            if (notificationsAllowed() && since != null && book != null && RecordingService.running)
                RecordingService.startSession(this, book.name, System.currentTimeMillis() - (android.os.SystemClock.elapsedRealtime() - since),
                    recording?.sessionId)
            return
        }
        if (requestCode == LOCAL_NET) {
            val then = afterLocalNetwork
            afterLocalNetwork = null
            then?.invoke()
            return
        }
        if (requestCode == DICTATE) {
            val then = afterMicrophone
            afterMicrophone = null
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) then?.invoke()
            else toast(this@MainActivity.getString(R.string.dictation_mic_permission))
            return
        }
        if (requestCode != RECORD) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) toggleRecorder()
        else toast(this@MainActivity.getString(R.string.ui_allow_microphone_access_to_record))
    }

    private fun withMicrophone(then: () -> Unit) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) { then(); return }
        afterMicrophone = then
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), DICTATE)
    }

    private fun localNetworkAllowed() =
        android.os.Build.VERSION.SDK_INT < 37 || checkSelfPermission(LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

    private fun onLocalNetwork(choice: String) = kr.penlens.provider.OtherApis.split(choice)?.first
        ?.let { kr.penlens.provider.OtherApis.find(credentials, it)?.local } == true

    private fun withLocalNetwork(local: Boolean, then: () -> Unit) {
        if (!local || localNetworkAllowed() || askedLocalNetwork) { then(); return }
        askedLocalNetwork = true
        afterLocalNetwork = then
        requestPermissions(arrayOf(LOCAL_NETWORK), LOCAL_NET)
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) LibraryScreen.trimThumbnails()
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            val open = active?.editor?.notebook?.takeIf { it.kind == Kind.PDF }?.id
            memoryPolicy().trim(level, kr.penlens.memory.MemoryPins(pdfDocuments = setOfNotNull(open)))
        }
    }

    private fun memoryPolicy() = kr.penlens.memory.RecordingMemoryPolicy(
        buildList { if (pdfPages.isInitialized()) add(pdf); add(lecture) }, kr.penlens.audio.RecordingRuntime::trim)

    private var deviceTranslation: kr.penlens.assist.DeviceTranslateEngine? = null
    private fun deviceTranslator(): kr.penlens.assist.DeviceTranslateEngine? = deviceTranslation
        ?: runCatching { kr.penlens.assist.AndroidDeviceTranslation.create(this) }.getOrNull()?.also { deviceTranslation = it }

    override fun onResume() {
        super.onResume()
        if (!documentWindow && active == null && libraryUi != null) libraryChanged()
        nextUpdater?.resume()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) nextUpdater?.windowReady()
    }

    override fun onPause() {
        nextUpdater?.pause()
        videoView?.evaluateJavascript("if(typeof player!=='undefined' && player && player.pauseVideo) player.pauseVideo()") {}
        if (artifacts && artifact != null) artifactUi.persistNow()
        active?.rememberView()
        if (!calls.isShutdown) calls.execute { runCatching { storage.flush() } }
        super.onPause()
    }

    override fun onStart() {
        super.onStart()
        val enteredForeground = windows.none { it.visible }
        visible = true
        listening.updateEligibility(true, recordingOn && RecordingService.running)
        memoryPolicy().resume()
        if (enteredForeground) {
            kr.penlens.sync.AutoSync.appForeground()
            if (kr.penlens.sync.AutoSync.enabled && kr.penlens.sync.AutoSync.onIdle) leaveIdleAfterSync()
        }
    }

    override fun onStop() {
        visible = false
        active?.finishTyping()
        releaseAudio()
        if (recordingOn && !RecordingService.running && !RecordingService.requested) {
            finishRecording()
            render()
        }
        listening.updateEligibility(false, recordingOn && RecordingService.running)
        if (!isChangingConfigurations && windows.none { it.visible } && (!isFinishing || windows.any { it !== this && !it.isFinishing }))
            kr.penlens.sync.AutoSync.appBackground()
        super.onStop()
    }

    private fun render() {
        artifactUi.dispose()
        if (settings) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            showContent(ConnectionScreen(ui).make(
                ::closeSettings, ::hasProvider, ::modelName, ::reasoning, ModelApi::efforts,
                ::saveKey, ::loadModels, ::saveModel, ::saveReasoning, ::oauthAction,
                credentials.value("webdav.url"), credentials.value("webdav.user"),
                credentials.secret("webdav.password") != null, ::saveCloud, { action, status -> cloudAction(action, onStatus = status) },
                driveAccount(), ::driveAction, cloudState(), driveCrypto(), nextUpdater,
                keptOnOpenAi = ::keepOnOpenAi,
                keepOnOpenAi = { on -> credentials.setValue("chain.${Provider.OPENAI.name}", if (on) "server" else "local") },
                openAiKeepLength = { kr.penlens.provider.AIConnections.openAIKeepLength(credentials) } to
                    { value: String -> kr.penlens.provider.AIConnections.setOpenAIKeepLength(credentials, value) },
                aiCache = ::aiCache to ::setAiCache,
                driveOnly = driveOnlyCard(),
                translation = ::deviceTranslator,
                screenMode = { screenPrefs.getString(SCREEN_MODE, "system") ?: "system" } to ::setScreenMode,
                noteDark = ::noteDark to ::setNoteDark,
                aiMarkToolbar = ::aiMarkToolbar to ::setAiMarkToolbar,
                apiAutoStart = { lecture.autoStart } to { on: Boolean -> lecture.autoStart = on },
                usage = kr.penlens.provider.ApiUsage.shared,
                oauthInfo = ::oauthInfo, forgetKey = ::forgetKey, other = otherApis,
                tasks = taskModels, advanced = advancedSettings
            ))
            return
        }
        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (artifacts) {
            val item = artifact
            val artifactView = if (item != null) {
                artifactUi.detail(item, runArtifact, ::closeArtifact, ::toggleArtifactScript,
                    export = { launchArtifactExport(item) },
                    contextManager = { showSessions("artifact:${item.id}") },
                    ask = { screenshot -> askArtifact(item, screenshot) },
                    chat = { capture, close -> artifactChat(item,capture,close) }) {
                    if (ArtifactFiles.validLink(item.entry)) {
                        try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(item.entry))) }
                        catch (_: android.content.ActivityNotFoundException) { toast(this@MainActivity.getString(R.string.open_link_browser_missing)) }
                    }
                }
            } else {
                artifactUi.list(::leaveArtifacts, {
                    if (!artifactImporting) picker(IMPORT_ARTIFACT, "*/*") else toast(this@MainActivity.getString(R.string.ui_importing_the_file))
                }, { pasteArtifact() }, { linkArtifact() })
                { chosen -> artifact = chosen; runArtifact = artifactStore.scriptsAllowed(chosen); render() }
            }
            showContent(artifactView)
            return
        }
        val screen = active?.make() ?: run {
            libraryUi?.dispose()
            val lib = LibraryScreen(ui, ::libraryThumbnail)
            libraryUi = lib
            awayIds = cloud.driveOnly.ids()
            val trash = storage.trashed()
            val all = library.all().filter { it.id !in discarding }
            if (selected != LibraryScreen.ALL && selected !in LibraryScreen.RESERVED && selected !in library.folders()) selected = LibraryScreen.ALL
            lib.make(all.filter { it.id !in trash },
                all.filter { it.id in trash }.map { it to (trash[it.id] ?: 0L) }.sortedByDescending { it.second },
                library.folders(), selected, cloudLabel(), libraryActions)
        }
        showContent(screen)
    }

    private val pageCounts = android.util.LruCache<String, Int>(512)
    private val libraryActions = object : LibraryActions {
        override fun pageCount(note: Notebook): Int {
            if (note.id in awayIds) return cloud.driveOnly.record(note.id)?.pages ?: note.pages
            if (note.kind != Kind.NOTE) return note.pages
            val key = "${note.id}:${note.modified}:${note.pages}"
            return pageCounts.get(key) ?: runCatching { pageManagement.order(note).size }.getOrDefault(note.pages)
                .also { pageCounts.put(key, it) }
        }
        override fun navigate(section: String) { selected = section; settings = false; render() }
        override fun open(note: Notebook) = this@MainActivity.open(note)
        override fun openWindow(note: Notebook) = this@MainActivity.openWindow(note)
        override fun away(note: Notebook) = note.id in awayIds
        override fun driveMarks() = if (driveConnected()) cloud.driveOnly.marks() else null
        override fun markNotes(notes: List<Notebook>, on: Boolean) {
            val before = cloud.driveOnly.marks()
            cloud.driveOnly.markNotes(notes.map { it.id }, on)
            marked(on, notes.filter(before::covers))
        }
        override fun markFolder(folder: String, on: Boolean) {
            val before = cloud.driveOnly.marks()
            cloud.driveOnly.markFolder(folder, on)
            marked(on, library.all().filter { FolderPath.within(it.folder, folder) && before.covers(it) })
        }
        override fun newNote() = createNote()
        override fun newNoteStyled() {
            val settings = kr.penlens.input.InkSettings(this@MainActivity)
            val current = kr.penlens.render.PaperTemplate.entries.firstOrNull { it.name == settings.newNoteTemplate }
                ?: kr.penlens.render.PaperTemplate.DEFAULT
            templateDialog(ui, this@MainActivity.getString(R.string.label_new_note_style), current, PaperSize.PORTRAIT.aspect, false,
                this@MainActivity.getString(R.string.label_create_note), startShape = newNoteShape(settings)) { picked, same, shape ->
                if (same) {
                    settings.newNoteTemplate = picked.name
                    shape?.let { settings.newNoteSize = it.size.name; settings.newNoteLayout = it.layout.name }
                }
                createNote(picked, shape)
            }
        }
        override fun importPdf() = picker(IMPORT, "application/pdf", multiple = true)
        @Suppress("DEPRECATION")
        override fun importFolder() = startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), IMPORT_FOLDER)
        override fun importSamsungNote() = picker(IMPORT_SAMSUNG, "*/*")
        override fun addFolder(parent: String) = nameDialog(
            if (parent.isEmpty()) this@MainActivity.getString(R.string.library_add_folder) else this@MainActivity.getString(R.string.label_add_a_folder_inside, FolderPath.name(parent)), this@MainActivity.getString(R.string.label_folder_name)) { name ->
            val path = FolderPath.child(parent, name)
            when {
                FolderPath.problem(name, parent) != null -> toast(FolderPath.problem(name, parent)!!)
                parent.isEmpty() && name in LibraryScreen.RESERVED -> toast(this@MainActivity.getString(R.string.folder_name_reserved))
                path in library.folders() -> toast(this@MainActivity.getString(R.string.ui_a_folder_with_this_name_already_exists))
                else -> { library.addFolder(path); selected = path; settings = false; render() }
            }
        }
        override fun renameFolder(name: String) = nameDialog(this@MainActivity.getString(R.string.label_rename_folder), this@MainActivity.getString(R.string.label_new_name), FolderPath.name(name), this@MainActivity.getString(R.string.label_rename)) { next ->
            val parent = FolderPath.parent(name)
            val path = FolderPath.child(parent, next)
            when {
                path == name -> Unit
                FolderPath.problem(next, parent) != null -> toast(FolderPath.problem(next, parent)!!)
                parent.isEmpty() && next in LibraryScreen.RESERVED -> toast(this@MainActivity.getString(R.string.folder_name_reserved))
                path in library.folders() -> toast(this@MainActivity.getString(R.string.ui_a_folder_with_this_name_already_exists))
                else -> {
                    storage.renameFolder(name, path)
                    LibraryScreen.renameFolderColor(this@MainActivity, name, path)
                    cloud.driveOnly.renameFolder(name, path)
                    if (FolderPath.within(selected, name) && selected !in LibraryScreen.RESERVED) selected = FolderPath.rename(selected, name, path)
                    shelfEdited()
                }
            }
        }
        override fun removeFolder(name: String) = confirm(this@MainActivity.getString(R.string.label_delete_the_folder, FolderPath.name(name)),
            if (library.folders().any { it != name && FolderPath.within(it, name) })
                this@MainActivity.getString(R.string.label_notes_in_this_folder_and_its_subfolders_will)
            else this@MainActivity.getString(R.string.label_notes_in_this_folder_will_move_to_trash), this@MainActivity.getString(R.string.ui_delete_folder)) {
            storage.removeFolder(name); LibraryScreen.forgetFolderColor(this@MainActivity, name); cloud.driveOnly.forgetFolder(name)
            if (selected !in LibraryScreen.RESERVED && FolderPath.within(selected, name)) selected = LibraryScreen.up(name)
            shelfEdited()
        }
        override fun rename(note: Notebook) = nameDialog(this@MainActivity.getString(R.string.c_rename), this@MainActivity.getString(R.string.label_note_name), note.name, this@MainActivity.getString(R.string.c_save)) { next ->
            withContent(listOf(note)) { (fresh) -> storage.save(fresh.copy(name = next, modified = System.currentTimeMillis())); shelfEdited() }
        }
        override fun move(notes: List<Notebook>) = moveNotes(notes)
        override fun trash(notes: List<Notebook>) {
            if (notes.isEmpty()) return
            notes.forEach { storage.moveToTrash(it.id) }
            toast(if (notes.size == 1) this@MainActivity.getString(R.string.label_moved_to_trash, notes[0].name) else this@MainActivity.getString(R.string.label_moved_notes_to_trash, notes.size))
            shelfEdited()
        }
        override fun restore(notes: List<Notebook>) {
            background({
                notes.forEach { book ->
                    if (kr.penlens.sync.ConflictCopies.candidate(book.id) && cloud.hasRecovery(book.id)) {
                        cloud.restoreRecovery(book.id)
                        storage.purge(book.id)
                    } else storage.restoreFromTrash(book.id)
                }
            }) { result ->
                result.fold({ toast(this@MainActivity.getString(R.string.ui_note_restored)) }, { toast(it.shown(this@MainActivity) ?: this@MainActivity.getString(R.string.ui_could_not_restore_the_note)) })
                render()
            }
        }
        override fun purge(notes: List<Notebook>) {
            if (notes.isEmpty()) return
            confirm(if (notes.size == 1) this@MainActivity.getString(R.string.label_delete_permanently) else this@MainActivity.getString(R.string.label_permanently_delete_notes, notes.size),
                this@MainActivity.getString(R.string.label_delete_from_this_device_and_from_other_devices), this@MainActivity.getString(R.string.library_sel_purge)) {
                erase(notes.map { it.id })
            }
        }
        override fun hasRecovery(id: String) = cloud.hasRecovery(id)
        override fun restoreRecovery(note: Notebook) {
            background({ cloud.restoreRecovery(note.id) }) { result ->
                result.onSuccess { open(it) }.onFailure { toast(it.shown(this@MainActivity) ?: this@MainActivity.getString(R.string.label_could_not_open_the_previous_version)) }
            }
        }
        override fun duplicate(note: Notebook) = withContent(listOf(note)) { (fresh) ->
            @Suppress("DEPRECATION")
            val wait = ProgressPenDialog(this@MainActivity).apply { setMessage(this@MainActivity.getString(R.string.note_copying)); setCancelable(false); show() }
            background({ storage.duplicate(fresh, fresh.name.take(480) + " 사본") }) { result ->
                wait.dismiss()
                result.onSuccess { toast(this@MainActivity.getString(R.string.note_copy_created, it.name)); render() }
                    .onFailure { toast(this@MainActivity.getString(R.string.note_copy_failed)) }
            }
        }
        override fun share(note: Notebook) = withContent(listOf(note)) { (fresh) -> shareNote(fresh) }
        override fun exportPdf(note: Notebook) = withContent(listOf(note)) { (fresh) -> launchNotebookExport(fresh) }
        override fun emptyTrash() {
            val ids = storage.trashed().keys.toList()
            if (ids.isEmpty()) return
            confirm(this@MainActivity.getString(R.string.label_empty_trash), this@MainActivity.getString(R.string.label_permanently_delete_the_notes_in_trash_they_will, ids.size),
                this@MainActivity.getString(R.string.label_delete_all_permanently)) { erase(ids) }
        }
        override fun artifacts() { artifacts = true; render() }
        override fun video() = videoInput()
        override fun records() = showSessions()
        override fun settings() = openSettings()
        override fun sync() = syncNow()
    }

    private fun shelfEdited() {
        val trash = storage.trashed()
        val books = library.all().associateBy { it.id }
        for (screen in windows.filter { it.documentWindow && !it.isFinishing }) {
            val id = screen.windowNote ?: continue
            val book = books[id]
            if (book == null || id in trash) { screen.closeEditor(); continue }
            val editor = screen.active?.editor ?: continue
            if (editor.notebook.name != book.name || editor.notebook.folder != book.folder) {
                editor.updateFiling(book)
                screen.setTaskDescription(android.app.ActivityManager.TaskDescription.Builder().setLabel(book.name).build())
                screen.render()
            }
        }
        render()
    }

    private fun erase(ids: List<String>) {
        @Suppress("DEPRECATION")
        val wait = ProgressPenDialog(this).apply { setMessage(this@MainActivity.getString(R.string.notes_deleting)); setCancelable(false); show() }
        background({
            ids.forEach(::eraseNote)
        }) { result ->
            wait.dismiss()
            ids.forEach(pdf::forget)
            if (result.isFailure) toast(this@MainActivity.getString(R.string.ui_could_not_delete_some_notes))
            render()
        }
    }

    private fun eraseNote(id: String) {
        cloud.forget(id); storage.purge(id); cloud.driveOnly.markNotes(listOf(id), false)
        conversation.remove("note:$id")
        getSharedPreferences("penlens-note-view", MODE_PRIVATE).edit().remove("zoom-$id").apply()
        java.io.File(cacheDir, "ink-search/$id").takeIf { it.parentFile?.name == "ink-search" }?.deleteRecursively()
    }

    private fun moveNotes(notes: List<Notebook>) {
        if (notes.isEmpty()) return
        val folders = library.folders()
        val labels = (listOf(this@MainActivity.getString(R.string.label_no_folder)) + folders.map(FolderPath::label) + this@MainActivity.getString(R.string.label_new_folder)).toTypedArray()
        fun moveTo(folder: String) = withContent(notes) { fresh ->
            val now = System.currentTimeMillis()
            fresh.forEach { storage.save(it.copy(folder = folder, modified = now)) }
            toast(if (folder.isBlank()) this@MainActivity.getString(R.string.ui_removed_from_folder) else this@MainActivity.getString(R.string.label_moved_to, FolderPath.name(folder)))
            shelfEdited()
        }
        PenDialog.Builder(this).setTitle(if (notes.size == 1) this@MainActivity.getString(R.string.ui_move_to_which_folder) else this@MainActivity.getString(R.string.label_choose_a_folder_for_the_selected_notes, notes.size))
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> moveTo("")
                    labels.lastIndex -> {
                        val parent = folderFor("")
                        nameDialog(if (parent.isEmpty()) this@MainActivity.getString(R.string.label_new_folder) else this@MainActivity.getString(R.string.label_new_folder_inside, FolderPath.name(parent)), this@MainActivity.getString(R.string.label_folder_name)) { name ->
                            val path = FolderPath.child(parent, name)
                            when {
                                FolderPath.problem(name, parent) != null -> toast(FolderPath.problem(name, parent)!!)
                                parent.isEmpty() && name in LibraryScreen.RESERVED -> toast(this@MainActivity.getString(R.string.folder_name_reserved))
                                else -> { library.addFolder(path); moveTo(path) }
                            }
                        }
                    }
                    else -> moveTo(folders[which - 1])
                }
            }.setNegativeButton(this@MainActivity.getString(R.string.c_cancel), null).show()
    }

    private fun newNoteShape(settings: kr.penlens.input.InkSettings) = NewNoteShape(
        PaperSize.entries.firstOrNull { it.name == settings.newNoteSize } ?: PaperSize.PORTRAIT,
        kr.penlens.domain.NoteLayout.entries.firstOrNull { it.name == settings.newNoteLayout }
            ?: if (settings.singlePage) kr.penlens.domain.NoteLayout.SINGLE else kr.penlens.domain.NoteLayout.CONTINUOUS)

    private fun createNote(template: kr.penlens.render.PaperTemplate? = null, shape: NewNoteShape? = null) {
        val title = "노트 " + java.text.SimpleDateFormat("M월 d일 HH:mm", java.util.Locale.KOREA).format(java.util.Date())
        val note = library.newNote(title, folderFor(""))
        val settings = kr.penlens.input.InkSettings(this)
        val start = shape ?: newNoteShape(settings)
        runCatching { notePaper.saveSize(note, start.size) }
        if (shape != null || settings.newNoteLayout != null) runCatching { notePaper.saveLayout(note, start.layout) }
        (template ?: kr.penlens.render.PaperTemplate.entries.firstOrNull { it.name == settings.newNoteTemplate })
            ?.takeIf { it != kr.penlens.render.PaperTemplate.DEFAULT }?.let { runCatching { notePaper.save(note, it) } }
        freshNote = note.id to note.name
        open(note)
        val tips = getSharedPreferences("penlens_tips", MODE_PRIVATE)
        if (shape == null && !tips.getBoolean("new-note-style", false)) {
            tips.edit().putBoolean("new-note-style", true).apply()
            toast(getString(R.string.tip_new_note_style))
        }
    }

    private var freshNote: Pair<String, String>? = null
    private val discarding = mutableSetOf<String>()

    private fun untouched(id: String, name: String): Boolean = runCatching {
        val book = storage.notebooks().firstOrNull { it.id == id } ?: return false
        book.kind == Kind.NOTE && book.name == name && book.pages <= 1 && !storage.pdf(id).exists() &&
            !kr.penlens.storage.PageNotes(this).exists(id) && !hasUserAttachments(id) &&
            (0 until maxOf(1, book.pages)).none { slot ->
                storage.ink(id, slot).isNotEmpty() || typed.page(id, slot).isNotEmpty() || pageImages.page(id, slot).isNotEmpty()
            } &&
            noteRecordings.list(id).isEmpty() &&
            conversation.read("note:$id").let { space -> space.memories.isEmpty() && space.conversations.all { it.turns.isEmpty() } }
    }.getOrDefault(false)

    private fun isUserAttachment(file: java.io.File): Boolean = file.isFile && !TypedBlocks.isReservedFilename(file.name) &&
        !PageManagement.isReservedFilename(file.name) && !NotePaper.isReservedFilename(file.name) && !PageImages.isReservedFilename(file.name) &&
        !kr.penlens.storage.PageBookmarks.isReservedFilename(file.name) && !kr.penlens.storage.ObjectLocks.isReservedFilename(file.name) &&
        !kr.penlens.storage.PageNotes.isReservedFilename(file.name) && file.name != kr.penlens.context.ConversationWire.NAME &&
        !file.name.startsWith("penlens-ai-file-")

    private fun hasUserAttachments(id: String): Boolean {
        val folder = java.io.File(filesDir, "documents/$id-attachments")
        if (!folder.exists()) return false
        return (folder.listFiles() ?: return true).any { isUserAttachment(it) }
    }

    private fun discardEmpty(id: String) {
        discarding += id
        background({ eraseNote(id) }) { result ->
            discarding -= id
            pdf.forget(id)
            if (result.isFailure) toast(this@MainActivity.getString(R.string.ui_could_not_delete_the_empty_note_delete_it_from_the_library))
            if (active == null && !settings && !artifacts) render()
        }
    }

    private fun confirm(title: String, message: String, action: String, run: () -> Unit) {
        PenDialog.Builder(this).setTitle(title).setMessage(message)
            .setNegativeButton(this@MainActivity.getString(R.string.c_cancel), null).setPositiveButton(action) { _, _ -> run() }.show()
    }

    private fun cloudLabel(): LibrarySyncBadge? {
        if (!cloudConfigured()) return null
        val state = kr.penlens.sync.AutoSync.state
        val message = when (state) {
            kr.penlens.sync.AutoSync.State.WaitingForWifi -> getString(R.string.sync_wait_wifi)
            is kr.penlens.sync.AutoSync.State.Running -> when (state.stage) {
                kr.penlens.sync.SyncStage.CHECK -> getString(R.string.sync_stage_check)
                kr.penlens.sync.SyncStage.RESUME -> getString(R.string.sync_stage_resume)
                kr.penlens.sync.SyncStage.CLEANUP -> getString(R.string.sync_stage_cleanup)
                kr.penlens.sync.SyncStage.NOTES -> if (state.total > 0) getString(R.string.sync_progress, state.done, state.total) else getString(R.string.ui_syncing)
            }
            is kr.penlens.sync.AutoSync.State.Pending -> resources.getQuantityString(R.plurals.pending_sync_notes, state.notes, state.notes)
            is kr.penlens.sync.AutoSync.State.Failed -> if (state.needsReconnect) getString(R.string.sync_failed)
                else getString(if (state.retryAt != null) R.string.sync_waiting_reason else R.string.sync_paused_reason, ErrorShown.stored(this@MainActivity, state.message))
            is kr.penlens.sync.AutoSync.State.Idle -> if (state.waitingForClose > 0) resources.getQuantityString(R.plurals.sync_after_close, state.waitingForClose, state.waitingForClose) else null
            else -> null
        }
        if (message != null) return LibrarySyncBadge(message, when (state) {
            is kr.penlens.sync.AutoSync.State.Failed -> if (state.needsReconnect || state.retryAt == null) Palette.danger else 0xFFB8821E.toInt()
            is kr.penlens.sync.AutoSync.State.Running, is kr.penlens.sync.AutoSync.State.Pending -> Palette.accent
            else -> 0xFFB8821E.toInt()
        })
        val last = credentials.value(if (driveConnected()) "drive.last" else "webdav.last").toLongOrNull()
            ?: return LibrarySyncBadge(getString(R.string.set_sync_now), 0xFFB8821E.toInt())
        val locale = resources.configuration.locales[0]
        val date = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT, locale).format(java.util.Date(last))
        return LibrarySyncBadge(getString(if (kr.penlens.sync.AutoSync.enabled) R.string.sync_last_auto else R.string.sync_last_manual, date), 0xFF2E7D5B.toInt())
    }

    private var syncWatch: java.io.Closeable? = null

    private fun watchAutoSync() {
        kr.penlens.sync.AutoSync.init(applicationContext)
        syncWatch?.close()
        var seen = lastSync()
        syncWatch = kr.penlens.sync.AutoSync.observe { state ->
            if (active == null && !settings && !artifacts) libraryUi?.paintSync(cloudLabel())
            val success = (state as? kr.penlens.sync.AutoSync.State.Idle)?.lastSuccess
            if (success != null && success > seen) { seen = success; leaveIdleAfterSync() }
        }
        kr.penlens.sync.AutoSync.onNotesChanged = { changed, _ ->
            windows.forEach { screen ->
                screen.active?.takeIf { it.editor.notebook.id in changed }?.reloadConversation()
                screen.libraryChanged()
            }
        }
    }

    private var libraryRedraw = false

    private fun libraryChanged() {
        if (libraryRedraw || isDestroyed || active != null || settings || artifacts) return
        libraryRedraw = true
        window.decorView.postDelayed({
            libraryRedraw = false
            if (isDestroyed || active != null || settings || artifacts) return@postDelayed
            val lib = libraryUi
            val folders = library.folders()
            if (lib == null || (selected != LibraryScreen.ALL && selected !in LibraryScreen.RESERVED && selected !in folders)) {
                render()
                return@postDelayed
            }
            val previousAway = awayIds
            awayIds = cloud.driveOnly.ids()
            val trash = storage.trashed()
            val all = library.all().filter { it.id !in discarding }
            lib.update(all.filter { it.id !in trash },
                all.filter { it.id in trash }.map { it to (trash[it.id] ?: 0L) }.sortedByDescending { it.second }, folders, previousAway != awayIds)
        }, 500L)
    }

    private fun cloudState(): String? {
        if (!cloudConfigured()) return null
        val place = if (driveConnected()) "Google Drive" else this@MainActivity.getString(R.string.set_webdav)
        val last = credentials.value(if (driveConnected()) "drive.last" else "webdav.last").toLongOrNull()
            ?: return this@MainActivity.getString(R.string.label_no_sync_yet, place)
        return getString(R.string.cloud_last_sync_time, place, java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT, resources.configuration.locales[0]).format(java.util.Date(last)))
    }

    private fun syncNow() {
        if (!cloudConfigured()) { openSettings(); return }
        cloudAction("sync") { status -> toast(status) }
    }

    private fun driveConnected() = testDrive != null || credentials.value("drive.id").isNotBlank()
    private fun cloudConfigured() = driveConnected() || credentials.value("webdav.url").isNotBlank()
    private fun driveAccount(): String? = if (!driveConnected()) null else credentials.value("drive.account").ifBlank { this@MainActivity.getString(R.string.label_google_account) }

    private fun driveSeal(): DriveSeal? = DriveSeal.decode(credentials.secret("drive.seal"))
    private fun storeSeal(seal: DriveSeal) = credentials.setSecret("drive.seal", seal.encoded())
    private fun forgetSeal() { if (credentials.secret("drive.seal") != null) credentials.forgetSecret("drive.seal") }
    private fun driveCrypto(): String? = if (!driveConnected()) null else credentials.value("drive.crypto").ifBlank {
        if (driveSeal() != null) "sealed" else "plain"
    }

    private fun cloudTarget(): CloudTarget? {
        testDrive?.let { return it }
        if (driveConnected()) return GoogleDriveTarget(driveAuth.tokens(credentials.value("drive.account")), seal = driveSeal())
        val url = credentials.value("webdav.url")
        val user = credentials.value("webdav.user")
        val password = credentials.secret("webdav.password")
        if (url.isBlank() || user.isBlank() || password.isNullOrBlank()) return null
        return WebDavConfig(url, user, password)
    }

    private fun driveAction(action: String, onStatus: (String) -> Unit) {
        if (cloudBusy) return
        when (action) {
            "connect" -> driveAuth.begin(this) { result ->
                result.fold({ answer ->
                    val pending = answer.pendingIntent
                    if (!answer.hasResolution()) driveAuthorized(answer.accessToken, onStatus)
                    else if (pending == null) onStatus(this@MainActivity.getString(R.string.label_could_not_open_google_sign_in))
                    else try {
                        driveStatus = onStatus
                        @Suppress("DEPRECATION")
                        startIntentSenderForResult(pending.intentSender, DRIVE_AUTH, null, 0, 0, 0)
                    } catch (_: android.content.IntentSender.SendIntentException) {
                        driveStatus = null
                        onStatus(this@MainActivity.getString(R.string.label_could_not_open_google_sign_in))
                    }
                }, { onStatus(ErrorShown.line(this@MainActivity, GoogleDriveAuth.line(it))) })
            }
            "disconnect" -> {
                fun disconnect() {
                    listOf("drive.id", "drive.account", "drive.last", "drive.crypto").forEach { credentials.setValue(it, "") }
                    forgetSeal()
                    if (settings) render()
                    toast(this@MainActivity.getString(R.string.ui_google_drive_disconnected_from_this_device_your_drive_backup_rema))
                }
                val away = cloud.driveOnly.ids().size
                if (away == 0) disconnect()
                else confirm(this@MainActivity.getString(R.string.label_disconnect_google_drive), this@MainActivity.getString(R.string.label_reconnect_to_open_notes_stored_only_in_drive, away), this@MainActivity.getString(R.string.label_disconnect)) { disconnect() }
            }
            "unlock" -> askPassphrase(this@MainActivity.getString(R.string.label_enter_sync_passphrase), confirm = false,
                this@MainActivity.getString(R.string.label_enter_the_passphrase_you_set_on_your_other)) { passphrase, done ->
                val target = cloudTarget() as? GoogleDriveTarget ?: return@askPassphrase done(this@MainActivity.getString(R.string.label_check_your_google_drive_connection))
                background({ cloud.unlock(target, passphrase) }) { outcome ->
                    outcome.fold({ seal ->
                        storeSeal(seal)
                        credentials.setValue("drive.crypto", "sealed")
                        done(null)
                        if (settings) render()
                        cloudAction("sync") { status -> toast(status); if (settings) render() }
                    }, { done(it.shownKnown(this@MainActivity) ?: this@MainActivity.getString(R.string.label_could_not_verify_the_sync_passphrase)) })
                }
            }
            "encrypt" -> askPassphrase(this@MainActivity.getString(R.string.label_encrypt_drive_backup), confirm = true,
                this@MainActivity.getString(R.string.label_notes_will_be_encrypted_before_upload_enter_this)) { passphrase, done ->
                val target = cloudTarget() as? GoogleDriveTarget ?: return@askPassphrase done(this@MainActivity.getString(R.string.label_check_your_google_drive_connection))
                done(null)
                driveCryptoWork(this@MainActivity.getString(R.string.label_encrypting_and_uploading_notes)) {
                    cloud.encrypt(target, passphrase) { storeSeal(it) }
                    this@MainActivity.getString(R.string.label_encryption_enabled_drive_now_holds_the_encrypted_files)
                }
            }
            "passphrase" -> askPassphrase(this@MainActivity.getString(R.string.label_change_sync_passphrase), confirm = true,
                this@MainActivity.getString(R.string.label_your_other_devices_will_keep_syncing_use_the)) { passphrase, done ->
                val target = cloudTarget() as? GoogleDriveTarget ?: return@askPassphrase done(this@MainActivity.getString(R.string.label_check_your_google_drive_connection))
                done(null)
                driveCryptoWork(this@MainActivity.getString(R.string.label_changing_sync_passphrase)) {
                    cloud.changePassphrase(target, passphrase)
                    this@MainActivity.getString(R.string.label_sync_passphrase_changed)
                }
            }
            "decrypt" -> PenDialog.Builder(this).setTitle(this@MainActivity.getString(R.string.ui_turn_off_encryption))
                .setMessage(this@MainActivity.getString(R.string.ui_upload_all_notes_again_without_encryption_and_remove_the_encrypte))
                .setNegativeButton(this@MainActivity.getString(R.string.c_cancel), null).setPositiveButton(this@MainActivity.getString(R.string.effort_none)) { _, _ ->
                    val target = cloudTarget() as? GoogleDriveTarget ?: return@setPositiveButton
                    driveCryptoWork(this@MainActivity.getString(R.string.label_turning_off_encryption)) {
                        cloud.decrypt(target) { forgetSeal() }
                        this@MainActivity.getString(R.string.label_encryption_turned_off)
                    }
                }.show()
            "wipe" -> PenDialog.Builder(this).setTitle(getString(R.string.sync_wipe_title))
                .setMessage(this@MainActivity.getString(R.string.wipe_backup_explanation) +
                    cloud.driveOnly.ids().size.let { away -> if (away > 0) resources.getQuantityString(R.plurals.drive_wipe_only, away, away) else "" })
                .setNegativeButton(this@MainActivity.getString(R.string.c_cancel), null).setPositiveButton(this@MainActivity.getString(R.string.ui_delete)) { _, _ ->
                    val target = cloudTarget() as? GoogleDriveTarget ?: return@setPositiveButton
                    driveCryptoWork(this@MainActivity.getString(R.string.label_deleting_the_encrypted_backup), syncAfter = true) {
                        cloud.wipeSealed(target)
                        forgetSeal()
                        this@MainActivity.getString(R.string.label_encrypted_backup_deleted)
                    }
                }.show()
            "plain" -> PenDialog.Builder(this).setTitle(this@MainActivity.getString(R.string.ui_continue_without_encryption_2))
                .setMessage(this@MainActivity.getString(R.string.ui_remove_this_device_s_sync_key_and_upload_future_notes_without_enc))
                .setNegativeButton(this@MainActivity.getString(R.string.c_cancel), null).setPositiveButton(this@MainActivity.getString(R.string.ui_continue)) { _, _ ->
                    forgetSeal()
                    credentials.setValue("drive.crypto", "plain")
                    if (settings) render()
                    cloudAction("sync") { status -> toast(status); if (settings) render() }
                }.show()
        }
    }

    private fun driveCryptoWork(message: String, syncAfter: Boolean = false, work: () -> String) {
        if (cloudBusy) return
        cloudBusy = true
        val progress = ProgressPenDialog(this).apply { setMessage(message); setCancelable(false); show() }
        background({ storage.flush(); work() }) { outcome ->
            cloudBusy = false
            progress.dismiss()
            credentials.setValue("drive.crypto", if (driveSeal() != null) "sealed" else "plain")
            if (outcome.isSuccess) credentials.setValue("drive.last", System.currentTimeMillis().toString())
            if (settings) render()
            toast(outcome.getOrElse { it.shownKnown(this@MainActivity) ?: this@MainActivity.getString(R.string.ui_could_not_finish_the_google_drive_operation) })
            if (outcome.isSuccess) reopenAfterSync()
            if (syncAfter && outcome.isSuccess) cloudAction("sync") { status -> toast(status); if (settings) render() }
        }
    }

    private fun askPassphrase(title: String, confirm: Boolean, note: String, use: (String, (String?) -> Unit) -> Unit) {
        val box = ui.stack().apply { ui.pad(this, 20, 2, 20, 3) }
        fun field(hint: String) = EditText(this).apply {
            this.hint = hint
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val first = field(this@MainActivity.getString(R.string.label_sync_passphrase_at_least_8_characters))
        val second = if (confirm) field(this@MainActivity.getString(R.string.label_enter_passphrase_again)) else null
        box.addView(first)
        second?.let(box::addView)
        val dialog = PenDialog.Builder(this).setTitle(title).setMessage(note).setView(box)
            .setNegativeButton(this@MainActivity.getString(R.string.c_cancel), null).setPositiveButton(this@MainActivity.getString(R.string.ui_ok), null).create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnShowListener {
            val ok = dialog.getButton(PenDialog.BUTTON_POSITIVE)
            ok.setOnClickListener {
                val text = first.text.toString()
                when {
                    text.length < 8 -> first.error = this@MainActivity.getString(R.string.label_enter_at_least_8_characters)
                    second != null && second.text.toString() != text -> second.error = this@MainActivity.getString(R.string.label_passphrases_do_not_match)
                    else -> {
                        ok.isEnabled = false
                        use(text) { error ->
                            if (error == null) dialog.dismiss() else { ok.isEnabled = true; first.error = error }
                        }
                    }
                }
            }
        }
        dialog.show()
    }

    private fun firstDriveSync() {
        val target = cloudTarget() as? GoogleDriveTarget ?: return
        cloudBusy = true
        background({ cloud.inspect(target) }) { outcome ->
            cloudBusy = false
            val backup = outcome.getOrElse {
                toast(it.shownKnown(this@MainActivity) ?: this@MainActivity.getString(R.string.ui_could_not_check_google_drive))
                return@background
            }
            val synced: (String) -> Unit = { status -> toast(status); if (settings) render() }
            when {
                backup.keyring != null -> {
                    credentials.setValue("drive.crypto", "locked")
                    if (settings) render()
                    driveAction("unlock", synced)
                }
                !backup.hasNotes -> PenDialog.Builder(this).setTitle(this@MainActivity.getString(R.string.ui_encrypt_the_drive_backup))
                    .setMessage(this@MainActivity.getString(R.string.ui_encrypt_notes_before_upload_new_devices_will_need_the_passphrase))
                    .setNegativeButton(this@MainActivity.getString(R.string.ui_enable_encryption)) { _, _ -> driveAction("encrypt", synced) }
                    .setPositiveButton(this@MainActivity.getString(R.string.ui_start_without_encryption)) { _, _ -> cloudAction("sync", onStatus = synced) }
                    .setCancelable(false).show()
                else -> cloudAction("sync", onStatus = synced)
            }
        }
    }

    private fun driveAuthorized(token: String?, onStatus: (String) -> Unit) {
        if (token.isNullOrBlank()) { onStatus(this@MainActivity.getString(R.string.label_google_account_permission_was_not_granted)); return }
        val once = object : DriveTokens {
            override fun token() = token
            override fun refused(token: String) { throw CodedIOException(ErrorCode.SYS_001, this@MainActivity.getString(R.string.label_google_account_permission_was_not_granted)) }
        }
        cloudBusy = true
        background({ googleDriveAccount(GoogleDriveTarget(once)) }) { outcome ->
            cloudBusy = false
            outcome.fold({ account ->
                credentials.setValue("drive.account", account.email)
                credentials.setValue("drive.id", account.id)
                credentials.setValue("drive.last", "")
                credentials.setValue("drive.crypto", "")
                forgetSeal()
                if (settings) render()
                firstDriveSync()
            }, { onStatus(it.shownKnown(this@MainActivity) ?: this@MainActivity.getString(R.string.label_could_not_connect_to_google_drive)) })
        }
    }

    private fun keptHere(): KeptHere = KeptHere(
        getSharedPreferences("penlens-library-view", MODE_PRIVATE).getStringSet("favorites", emptySet()).orEmpty().toSet(),
        buildSet { addAll(storage.trashed().keys); windows.mapNotNullTo(this) { it.windowNote } })

    private class KeptHere(val favorites: Set<String>, val held: Set<String>)

    private fun leaveIdle(target: CloudTarget, keep: KeptHere): List<String> = runCatching {
        if (kr.penlens.sync.AutoSync.waitingForWifi()) return emptyList()
        val notes = cloud.driveOnly
        val idle = DriveOnlyNotes.chosen(storage.notebooks(), System.currentTimeMillis(), notes.months.takeIf { notes.enabled },
            keep.favorites, keep.held + listOfNotNull(openAfterSync), notes.marks())
        if (idle.isEmpty()) return emptyList()
        SyncGate.background { cloud.leaveOnDrive(target, idle, ::coverPng, ::shownPages) }.onEach { id ->
            java.io.File(cacheDir, "ink-search/$id").takeIf { it.parentFile?.name == "ink-search" }?.deleteRecursively()
        }
    }.getOrDefault(emptyList())

    private fun coverPng(book: Notebook): ByteArray = thumbWorker.submit(java.util.concurrent.Callable {
        val slot = runCatching { pageManagement.order(book).firstOrNull() }.getOrNull() ?: 0
        val shape = runCatching { pageShape(book, slot) }.getOrDefault(PaperSize.PORTRAIT.aspect)
        val width = (COVER_HEIGHT * shape).toInt().coerceIn(COVER_WIDTH, COVER_WIDTH * 2)
        val image = renderPage(book, slot, width, shape) ?: throw CodedIOException(ErrorCode.SYS_001, this@MainActivity.getString(R.string.label_could_not_draw_the_cover))
        try { java.io.ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray() }
        finally { image.recycle() }
    }).get(30, java.util.concurrent.TimeUnit.SECONDS)

    private fun shownPages(book: Notebook): Int =
        if (book.kind != Kind.NOTE) book.pages else runCatching { pageManagement.order(book).size }.getOrDefault(book.pages)

    private fun online(): Boolean = runCatching {
        val manager = getSystemService(android.net.ConnectivityManager::class.java) ?: return true
        val network = manager.activeNetwork ?: return false
        manager.getNetworkCapabilities(network)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }.getOrDefault(true)

    private fun withContent(notes: List<Notebook>, then: (List<Notebook>) -> Unit) {
        val away = notes.filter { cloud.driveOnly.has(it.id) }
        if (away.isEmpty()) { then(notes); return }
        if (cloudBusy) { toast(getString(R.string.drive_wait)); return }
        val target = cloudTarget() as? GoogleDriveTarget
            ?: run { toast(getString(R.string.drive_download_reconnect)); return }
        if (!online()) { toast(getString(R.string.label_connect_to_the_internet_to_download_the_note)); return }
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val dialog = DriveDownload(this, if (away.size == 1) away[0].name else this@MainActivity.getString(R.string.label_notes, away.size)) { stop.set(true) }
        cloudBusy = true
        dialog.show()
        background({
            for (note in away) cloud.bringBack(target, note.id) { done, total ->
                if (stop.get()) throw java.io.InterruptedIOException(this@MainActivity.getString(R.string.label_download_canceled))
                dialog.progress(done, total)
            }
        }) { outcome ->
            cloudBusy = false
            dialog.dismiss()
            away.forEach { pdf.forget(it.id) }
            outcome.exceptionOrNull()?.let { error ->
                toast(driveOnlyFailure(error, stop.get()))
                render()
                return@background
            }
            val now = storage.notebooks().associateBy { it.id }
            then(notes.mapNotNull { now[it.id] })
        }
    }

    private fun driveOnlyFailure(error: Throwable, cancelled: Boolean): String = when {
        cancelled -> this@MainActivity.getString(R.string.label_download_canceled_the_note_is_still_in_drive)
        error is CloudNotebooks.DriveOnlyElsewhere || error is CloudNotebooks.DriveOnlyErased -> error.shown(this@MainActivity).orEmpty()
        error is java.net.UnknownHostException || error is java.net.ConnectException || error is java.net.NoRouteToHostException -> getString(R.string.label_connect_to_the_internet_to_download_the_note)
        error is java.net.SocketTimeoutException -> this@MainActivity.getString(R.string.label_drive_timed_out_try_the_download_again)
        error is java.net.SocketException -> this@MainActivity.getString(R.string.label_the_connection_was_interrupted_before_the_download_finished)
        else -> error.shownKnown(this@MainActivity) ?: this@MainActivity.getString(R.string.label_could_not_download_the_note_from_drive_try)
    }

    private fun marked(on: Boolean, was: List<Notebook>) {
        render()
        if (on) {
            toast(getString(R.string.drive_mark_on))
            leaveIdleAfterSync()
            return
        }
        val marks = cloud.driveOnly.marks()
        val back = was.filter { it.id in awayIds && !marks.covers(it) }
        if (back.isNotEmpty()) withContent(back) { render() }
    }

    private fun driveOnlyCard(): DriveOnlyCard? {
        if (!driveConnected()) return null
        val notes = cloud.driveOnly
        val marks = notes.marks()
        val away = notes.ids()
        val books = storage.notebooks()
        val stay = books.count { it.id in away && marks.covers(it) }
        val folders = library.folders().toSet()
        return DriveOnlyCard(notes.enabled, notes.months, away.size, away.size - stay,
            marks.folders.count { it in folders }, books.count { it.id in marks.notes },
            turn = { on -> notes.enabled = on }, choose = { months -> notes.months = months }, bringAll = ::bringAllBack)
    }

    private fun bringAllBack(status: (String) -> Unit) {
        if (cloudBusy) return
        val target = cloudTarget() as? GoogleDriveTarget ?: return status(this@MainActivity.getString(R.string.label_check_your_google_drive_connection))
        if (!online()) return status(getString(R.string.label_connect_to_the_internet_to_download_the_note))
        val before = cloud.driveOnly.ids()
        cloudBusy = true
        @Suppress("DEPRECATION")
        val wait = ProgressPenDialog(this).apply { setMessage(this@MainActivity.getString(R.string.drive_receiving_note)); setCancelable(false); show() }
        background({
            cloud.bringAllBack(target) { done, count -> wait.setMessage(this@MainActivity.getString(R.string.drive_receiving_notes, done + 1, count)) }
        }) { outcome ->
            cloudBusy = false
            wait.dismiss()
            before.forEach(pdf::forget)
            val message = outcome.fold({ (brought, missed) ->
                if (missed == 0) this@MainActivity.getString(R.string.label_notes_downloaded_to_this_device, brought)
                else this@MainActivity.getString(R.string.label_downloaded_could_not_download_tap_a_note_to, brought, missed)
            }, { driveOnlyFailure(it, false) })
            if (settings) render()
            toast(message)
        }
    }

    private val sizesAsked = HashSet<String>()

    private fun pdfAspect(id: String, slot: Int): Float {
        val sizes = pdf.cachedSizes(id)
        if (sizes != null && slot * 2 + 1 < sizes.size && sizes[slot * 2] > 0 && sizes[slot * 2 + 1] > 0)
            return sizes[slot * 2].toFloat() / sizes[slot * 2 + 1]
        if (sizes == null && android.os.Looper.myLooper() == android.os.Looper.getMainLooper() && sizesAsked.add(id))
            pdf.loadSizes(id) { read ->
                sizesAsked.remove(id)
                if (read != null && !isDestroyed) active?.takeIf { it.editor.notebook.id == id }?.pageShapesChanged()
            }
        return 1f / 1.41421f
    }

    private fun pageImage(book: Notebook, slot: Int, width: Int, aspect: Float?, done: (Bitmap?) -> Unit) {
        thumbWorker.execute {
            val image = renderPage(book, slot, width, aspect, dark = kr.penlens.render.NoteColors.screen)
            runOnUiThread { if (!isDestroyed) done(image) }
        }
    }

    private fun pageShape(book: Notebook, slot: Int): Float = if (book.kind == Kind.PDF) {
        runCatching { pdf.sizes(book.id) }.getOrNull()
        pdfAspect(book.id, slot)
    } else runCatching { notePaper.size(book).aspect }.getOrDefault(PaperSize.LANDSCAPE.aspect)

    private fun renderPage(book: Notebook, slot: Int, width: Int, aspect: Float?, dark: Boolean = false): Bitmap? = runCatching {
        val pdfImage = if (book.kind == Kind.PDF) runCatching { pdf.page(book.id, slot, maxOf(width, 160), dark) }.getOrNull() else null
        val shape = aspect ?: pageShape(book, slot)
        val template = if (book.kind == Kind.NOTE) paperTemplate(book) else null
        val pics = pictures(book.id, slot, width)
        try {
            val page = PagePainter.Page(shape, template, pdfImage,
                runCatching { typed.page(book.id, slot) }.getOrDefault(emptyList()), storage.ink(book.id, slot),
                book.kind == Kind.PDF && pdfImage == null, pics, paperColor(book), dark, pdfDark = dark)
            PagePainter.image(page, Region(0f, 0f, 1f, 1f), width)
        } finally { pics.forEach { it.second.recycle() } }
    }.getOrNull()

    private fun pictures(id: String, slot: Int, pageWidth: Int): List<Pair<Region, Bitmap>> =
        pictures(id, pictureRows(id, slot), pageWidth)

    private fun pictureRows(id: String, slot: Int): List<kr.penlens.domain.PageImage> =
        runCatching { pageImages.page(id, slot) }.getOrDefault(emptyList())

    private fun pictures(id: String, rows: List<kr.penlens.domain.PageImage>, pageWidth: Int): List<Pair<Region, Bitmap>> =
        rows.mapNotNull { img ->
            val w = ((img.bounds.right - img.bounds.left) * pageWidth).toInt().coerceIn(32, 2048)
            runCatching { pageImages.decode(id, img, w) }.getOrNull()?.let { img.bounds to it }
        }

    private fun libraryThumbnail(note: Notebook, width: Int, height: Int, done: (Bitmap?) -> Unit) {
        thumbWorker.execute {
            if (note.id in awayIds) {
                val cover = cloud.driveOnly.cover(note.id)?.let { runCatching { android.graphics.BitmapFactory.decodeFile(it.path) }.getOrNull() }
                runOnUiThread { if (!isDestroyed) done(cover) }
                return@execute
            }
            val slot = synchronized(kr.penlens.storage.NotebookChanges.lock) {
                (runCatching { pageManagement.order(note).firstOrNull() }.getOrNull() ?: 0).also {
                    kr.penlens.storage.NotebookChanges.coverPage(filesDir, note.id, it)
                }
            }
            val shape = runCatching { pageShape(note, slot) }.getOrDefault(PaperSize.PORTRAIT.aspect)
            val w = maxOf(width, (height * shape).toInt()).coerceAtMost(width * 2)
            val image = renderPage(note, slot, w, shape, dark = kr.penlens.render.NoteColors.screen)
            runOnUiThread { if (!isDestroyed) done(image) }
        }
    }

    private fun openSettings() { settings = true; render() }
    private fun closeSettings() { settings = false; render() }

    private fun hasProvider(provider: Provider): Boolean = kr.penlens.tutor.TutorFake.on || when (provider) {
        Provider.CHATGPT -> oauthSession() != null
        Provider.COMPATIBLE -> kr.penlens.provider.OtherApis.all(credentials).isNotEmpty()
        else -> credentials.secret("api.${provider.name}") != null
    }

    private fun oauthSession(): ChatGptSession? =
        credentials.secret("chatgpt.session")?.let { runCatching { ChatGptSession.fromJson(it) }.getOrNull() }

    private fun auth(provider: Provider): String {
        if (provider == Provider.COMPATIBLE) return ""
        if (provider != Provider.CHATGPT) {
            val key = credentials.secret("api.${provider.name}").orEmpty()
            if (!validApiKey(key)) throw ApiProblem(this@MainActivity.getString(R.string.label_save_an_api_key_in_settings_first))
            return key
        }
        synchronized(sessionLock) {
            val session = oauthSession() ?: throw ApiProblem(this@MainActivity.getString(R.string.label_sign_in_to_chatgpt_in_settings_first))
            val now = System.currentTimeMillis()
            if (session.expiresAtMillis - now > 60000L) return session.accessToken
            return try {
                val refreshed = account.refresh(session)
                credentials.setSecret("chatgpt.session", refreshed.toJson())
                credentials.setValue("chatgpt.relogin", "")
                refreshed.accessToken
            } catch (e: ChatGptOAuthException) {
                if (session.expiresAtMillis > now) session.accessToken
                else { credentials.setValue("chatgpt.relogin", "true"); throw e }
            }
        }
    }

    private fun oauthInfo(): Pair<String, String?> {
        val session = oauthSession() ?: return "none" to null
        val stale = credentials.value("chatgpt.relogin") == "true" && session.expiresAtMillis <= System.currentTimeMillis()
        return (if (stale) "expired" else "ok") to session.email
    }

    private fun forgetKey(provider: Provider) {
        if (provider == Provider.CHATGPT || provider == Provider.COMPATIBLE) return
        credentials.forgetSecret("api.${provider.name}")
        modelCache.remove(provider)
        modelRequest[provider] = (modelRequest[provider] ?: 0) + 1
    }

    private val otherApis = object : OtherApiAccess {
        private fun changed() {
            modelCache.remove(Provider.COMPATIBLE)
            modelRequest[Provider.COMPATIBLE] = (modelRequest[Provider.COMPATIBLE] ?: 0) + 1
        }
        override fun list() = kr.penlens.provider.OtherApis.all(credentials)
        override fun hasKey(id: String) = kr.penlens.provider.OtherApis.key(credentials, id).isNotEmpty()
        override fun save(api: kr.penlens.provider.OtherApi, key: String) {
            kr.penlens.provider.OtherApis.save(credentials, api, key); changed()
            withLocalNetwork(api.local) {}
        }
        override fun remove(id: String) {
            kr.penlens.provider.OtherApis.remove(credentials, id)
            if (kr.penlens.provider.OtherApis.split(modelName(Provider.COMPATIBLE))?.first == id) saveModel(Provider.COMPATIBLE, "")
            changed()
        }
        override fun models(api: kr.penlens.provider.OtherApi, done: (CatalogView) -> Unit) = withLocalNetwork(api.local) {
            background({ ModelApi.listOther(api, kr.penlens.provider.OtherApis.key(credentials, api.id)) }) { result ->
                done(result.fold({ CatalogView(it, if (it.isEmpty()) getString(R.string.main2_no_models_on_connection) else getString(R.string.label_connected_models_available, it.size.toString())) },
                    { CatalogView(message = ErrorShown.stored(this@MainActivity, apiStatus(it))) }))
            }
        }
    }

    private val taskModels = object : TaskAccess {
        override fun get(task: kr.penlens.provider.TaskModels.Task) = kr.penlens.provider.TaskModels.get(credentials, task)
        override fun set(task: kr.penlens.provider.TaskModels.Task, choice: kr.penlens.provider.TaskModels.Choice?) {
            kr.penlens.provider.TaskModels.set(credentials, task, choice)
            if (task == kr.penlens.provider.TaskModels.Task.TRANSLATE && choice != null)
                getSharedPreferences("penlens-translate", MODE_PRIVATE).edit()
                    .putString("provider", choice.provider?.name ?: EditorScreen.DEVICE_TRANSLATE).apply()
        }
        override fun suggestOn() = kr.penlens.provider.TaskModels.suggestOn(credentials)
        override fun setSuggestOn(on: Boolean) = kr.penlens.provider.TaskModels.setSuggestOn(credentials, on)
        override fun nameOn() = kr.penlens.provider.TaskModels.nameOn(credentials)
        override fun setNameOn(on: Boolean) = kr.penlens.provider.TaskModels.setNameOn(credentials, on)
        override fun tutorOn() = kr.penlens.provider.TaskModels.tutorOn(credentials)
        override fun setTutorOn(on: Boolean) {
            kr.penlens.provider.TaskModels.setTutorOn(credentials, on)
            active?.tutorChanged()
        }
    }

    private val advancedSettings = object : AdvancedAccess {
        private fun caches() = listOf("ink-search", "ai-pdf", "exports", "lecture").map { java.io.File(cacheDir, it) } +
            cacheDir.listFiles { f -> f.name.startsWith("penlens-next-update-") || f.name.startsWith("pdf-export-") ||
                f.name.startsWith("artifact-export-") }.orEmpty()
        override fun cacheBytes() = caches().sumOf { f -> f.walkBottomUp().filter { it.isFile }.sumOf { it.length() } }
        override fun clearCache() { caches().forEach { it.deleteRecursively() } }
        override fun resetConsents() {
            listOf("penlens-ai-panel", "penlens-translate", "penlens-lecture").forEach { name ->
                val prefs = getSharedPreferences(name, MODE_PRIVATE)
                prefs.edit().apply { prefs.all.keys.filter { it == "consent" || it.startsWith("consent-") }.forEach(::remove) }.apply()
            }
        }
    }

    private fun oauthAction(action: String, done: (String) -> Unit) {
        when (action) {
            "cancel" -> {
                oauthSerial++
                oauthAttempt?.close()
                oauthAttempt = null
                done(this@MainActivity.getString(R.string.label_chatgpt_sign_in_canceled))
            }
            "signout" -> {
                oauthSerial++
                oauthAttempt?.close()
                oauthAttempt=null
                background({
                    synchronized(sessionLock) {
                        val saved=oauthSession()
                        try { if(saved != null) account.revoke(saved); true }
                        catch (_: Exception) { false }
                        finally { credentials.forgetSecret("chatgpt.session") }
                    }
                }) { result ->
                    modelCache.remove(Provider.CHATGPT)
                    modelRequest[Provider.CHATGPT] = (modelRequest[Provider.CHATGPT] ?: 0) + 1
                    done(result.fold({ revoked ->
                        if (revoked) this@MainActivity.getString(R.string.label_chatgpt_disconnected_on_this_device)
                        else this@MainActivity.getString(R.string.label_the_local_connection_was_removed_disconnection_from_the)
                    }, { this@MainActivity.getString(R.string.label_could_not_disconnect) }))
                }
            }
            "signin", "relogin", "switch" -> {
                if (oauthAttempt != null) { done(getString(R.string.label_finish_signing_in_with_your_browser)); return }
                val old = oauthSession()
                val plan = signInHost(old, action == "switch", credentials.value("chatgpt.host"))
                credentials.setValue("chatgpt.host", plan.hostId)
                val attempt = try { account.start(plan.hostId, plan.previous) }
                    catch (e: ChatGptOAuthException) { done(e.shown(this@MainActivity) ?: getString(R.string.label_could_not_start_sign_in)); return }
                oauthAttempt=attempt
                val version=++oauthSerial
                try { startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(attempt.authorizationUrl)).addCategory(Intent.CATEGORY_BROWSABLE)) }
                catch (_: android.content.ActivityNotFoundException) {
                    attempt.close(); oauthAttempt=null; done(this@MainActivity.getString(R.string.label_no_browser_available_for_sign_in)); return
                }
                waitAlone("penlens-oauth", { attempt.use { it.complete() } }) { result ->
                    if (version != oauthSerial) return@waitAlone
                    oauthAttempt=null
                    done(result.fold({ session ->
                        runCatching { synchronized(sessionLock) {
                            credentials.setSecret("chatgpt.session",session.toJson()); credentials.setValue("chatgpt.relogin", "")
                        } }.fold({
                            modelCache.remove(Provider.CHATGPT)
                            modelRequest[Provider.CHATGPT] = (modelRequest[Provider.CHATGPT] ?: 0) + 1
                            val changed = old != null && old.subject != session.subject
                            if (changed) background({ runCatching { account.revoke(old!!) } }) {}
                            when {
                                changed -> getString(R.string.main2_chatgpt_switched, session.email ?: getString(R.string.main2_new_account))
                                old != null -> getString(R.string.main2_chatgpt_signed_in_again)
                                else -> getString(R.string.label_chatgpt_account_connected)
                            }
                        }, {getString(R.string.label_could_not_save_the_connection_on_this_device)})
                    },{ e ->
                        val said = e.shown(this@MainActivity) ?: getString(R.string.label_could_not_sign_in_to_chatgpt)
                        if (action == "relogin" && ErrorText.of(e)?.code == ErrorCode.CHT_569) getString(R.string.main2_relogin_other_account, said) else said
                    }))
                    if (hasProvider(Provider.CHATGPT) && !settings) loadModels(Provider.CHATGPT,true) {}
                }
            }
        }
    }

    private fun modelName(provider: Provider): String =
        if (credentials.value("auto_model.${provider.name}", "true") == "false") credentials.value("model.${provider.name}") else ""

    private fun modelLabel(provider: Provider): String {
        val id = modelName(provider)
        val listed = modelCache[provider]?.data?.firstOrNull { it.id == id }?.label
        if (provider != Provider.COMPATIBLE || id.isBlank()) return listed ?: id
        val (connection, model) = kr.penlens.provider.OtherApis.split(id) ?: return id
        val name = kr.penlens.provider.OtherApis.find(credentials, connection)?.name ?: getString(R.string.main2_other_api)
        return "$name: " + (listed?.substringBefore("  (") ?: model)
    }

    private val modelChoice by lazy {
        NoteChatPanel.ModelChoice({ p -> modelName(p).ifEmpty { if (kr.penlens.tutor.TutorFake.on) "test" else "" } }, ::modelLabel, ::reasoning, ModelApi::efforts,
            ::loadModels, ::saveModel, ::saveReasoning)
    }

    private fun reasoning(provider: Provider): String {
        val model = modelName(provider)
        val key = "effort.${provider.name}.$model"
        return credentials.value(key, "auto").takeIf { it in ModelApi.efforts(provider, model) } ?: "auto"
    }

    private fun validModel(provider: Provider, model: String) =
        if (provider == Provider.COMPATIBLE) kr.penlens.provider.OtherApis.split(model) != null else model.matches(Regex("[A-Za-z0-9._:-]{1,150}"))

    private fun saveModel(provider: Provider, model: String) {
        require(model.isEmpty() || validModel(provider, model))
        credentials.setValue("model.${provider.name}", model)
        credentials.setValue("auto_model.${provider.name}", "false")
    }

    private fun keepOnOpenAi(): Boolean = credentials.value("chain.${Provider.OPENAI.name}") == "server"

    internal fun aiCache(): Boolean = credentials.value("ai.cache") != "off"
    internal fun setAiCache(on: Boolean) = credentials.setValue("ai.cache", if (on) "on" else "off")

    private fun saveReasoning(provider: Provider, choice: String) {
        val model = modelName(provider)
        if (choice == "auto" || choice in ModelApi.efforts(provider, model))
            credentials.setValue("effort.${provider.name}.$model", choice)
    }

    private fun validApiKey(value: String): Boolean =
        value.length in 8..600 && value.none { it.isWhitespace() || it.isISOControl() }

    private fun apiConfig(provider: Provider): ApiConfig {
        val model = modelName(provider)
        require(validModel(provider, model)) { this@MainActivity.getString(R.string.label_in_settings_load_the_available_models_and_choose) }
        return ApiConfig(provider, auth(provider), model, reasoning(provider))
    }

    private fun configFor(task: kr.penlens.provider.TaskModels.Task, provider: Provider): ApiConfig {
        val choice = kr.penlens.provider.TaskModels.get(credentials, task)
        if (choice?.provider == provider && choice.model.isNotBlank() && validModel(provider, choice.model))
            return ApiConfig(provider, auth(provider), choice.model, choice.effort.ifBlank { "auto" }, pinned = true)
        val chat = apiConfig(provider)
        return if (choice?.provider == provider && choice.effort.isNotBlank()) chat.copy(effort = choice.effort) else chat
    }

    private fun suggestQuestions(ask: NoteChatPanel.SuggestAsk, done: (Result<List<String>>) -> Unit): Boolean {
        val task = kr.penlens.provider.TaskModels.Task.SUGGEST
        if (!kr.penlens.provider.TaskModels.suggestOn(credentials)) { ask.picture?.recycle(); return false }
        val provider = kr.penlens.provider.TaskModels.get(credentials, task)?.provider?.takeIf(::hasProvider)
            ?: ask.provider?.takeIf(::hasProvider)
        if (provider == null) { ask.picture?.recycle(); return false }
        val chosen = kr.penlens.provider.TaskModels.get(credentials, task)?.takeIf { it.provider == provider }?.model.orEmpty()
        val local = provider == Provider.COMPATIBLE && onLocalNetwork(chosen.ifBlank { modelName(provider) })
        withLocalNetwork(local) {
            background({
                try {
                    ModelApi.suggestQuestions(configFor(task, provider), ask.picture, ask.text, ask.quote, ask.recent,
                        resources.configuration.locales[0].getDisplayLanguage(java.util.Locale.ENGLISH).ifBlank { "Korean" })
                } finally { ask.picture?.recycle() }
            }) { result -> done(result.fold({ Result.success(it) }, { Result.failure(ApiProblem(apiStatus(it))) })) }
        }
        return true
    }

    private fun nameAfterAnswer(scope: String, thread: String, completed: String, answered: ApiConfig?) {
        val chat = conversation.read(scope).conversations.firstOrNull { it.id == thread } ?: return
        val turn = kr.penlens.context.ConversationNames.firstAnswer(chat, completed,
            kr.penlens.provider.TaskModels.nameOn(credentials)) ?: return
        val language = resources.configuration.locales[0].getDisplayLanguage(java.util.Locale.ENGLISH).ifBlank { "Korean" }
        val choice = kr.penlens.provider.TaskModels.get(credentials, kr.penlens.provider.TaskModels.Task.NAME)
        calls.execute {
            val name = runCatching {
                if (kr.penlens.tutor.TutorFake.on) return@runCatching kr.penlens.tutor.TutorFake.name(turn.question,
                    resources.configuration.locales[0].language == "ko")
                val config = if (choice?.provider != null) {
                    val model = choice.model.ifBlank { modelName(choice.provider) }
                    ApiConfig(choice.provider, auth(choice.provider), model,
                        kr.penlens.provider.ConversationNaming.effort(choice.effort.ifBlank { "auto" }, emptyList()), pinned = true)
                } else answered?.copy(effort = kr.penlens.provider.ConversationNaming.effort(null,
                    ModelApi.efforts(answered.provider, answered.model)), pinned = true) ?: return@runCatching null
                ModelApi.nameConversation(config, turn.question, turn.answer, language)
            }.getOrNull() ?: return@execute
            runOnUiThread {
                runCatching {
                    conversation.renameStock(scope, thread, name)
                    windows.forEach { screen ->
                        screen.active?.reloadConversation()
                        screen.contextChats.filterValues { it == scope }.keys.toList().forEach { it.reload() }
                    }
                }
            }
        }
    }

    private val tutorLogs by lazy { kr.penlens.tutor.TutorLogStore(java.io.File(filesDir, "documents")) { id, keep ->
        if (keep) conversation.keepHeldTutorTurns(id) else conversation.dropHeldTutorTurns(id)
    } }
    private val lectureTexts by lazy { kr.penlens.tutor.LectureTextStore(java.io.File(filesDir, "documents")) }

    private fun pointProvider(): Provider? =
        kr.penlens.provider.TaskModels.get(credentials, kr.penlens.provider.TaskModels.Task.TUTOR_POINT)?.provider?.takeIf(::hasProvider)

    private fun tutorProvider(): Provider? {
        val panel = getSharedPreferences("penlens-ai-panel", MODE_PRIVATE).getString("provider", null)
        return kr.penlens.provider.TaskModels.get(credentials, kr.penlens.provider.TaskModels.Task.TUTOR)?.provider?.takeIf(::hasProvider)
            ?: Provider.values().firstOrNull { it.name == panel }?.takeIf(::hasProvider)
            ?: listOf(Provider.CHATGPT, Provider.OPENAI, Provider.CLAUDE, Provider.GEMINI, Provider.COMPATIBLE).firstOrNull(::hasProvider)
    }

    private fun tutorHost(book: () -> Notebook) = object : TutorHost {
        override fun on() = kr.penlens.provider.TaskModels.tutorOn(credentials)

        override fun sees(): Boolean? {
            if (kr.penlens.tutor.TutorFake.on) return true
            val provider = tutorProvider() ?: return null
            val model = runCatching { configFor(kr.penlens.provider.TaskModels.Task.TUTOR, provider).model }.getOrNull() ?: return true
            return ModelApi.seesPictures(provider, model)
        }

        override fun ask(ask: TutorAsk, raw: (String) -> Unit, done: (Result<String>) -> Unit) {
            val fake = kr.penlens.tutor.TutorFake.on
            val provider = if (fake) null else tutorProvider()
            fun fail(message: String) { ask.picture.recycle(); done(Result.failure(ApiProblem(message))) }
            if (!fake && provider == null) { fail(getString(R.string.tutor_no_ai)); return }
            val config = if (provider == null) null else runCatching { configFor(kr.penlens.provider.TaskModels.Task.TUTOR, provider) }
                .getOrElse { fail(apiStatus(it)); return }
            val trashed = storage.trashed()
            val ids = storage.notebooks().map { it.id }.filterNot { it in trashed }
            val memory = kr.penlens.tutor.TutorMemory.gather(conversation.noteMemos { it !in trashed }, ask.folder,
                memory = tutorLogs.memoryEverywhere(ids))
            val note = book()
            val selected = conversation.noteSession("note:${note.id}")
            val scope = conversation.noteOwner("note:${note.id}")
            val thread = selected.active
            val kept = tutorLogs.read(note.id).keep == true
            val main = android.os.Handler(android.os.Looper.getMainLooper())
            var whole = ""
            sendWithContext(scope, provider ?: Provider.CHATGPT, ask.question,
                ask.picture.takeIf { ask.sees }, ask.anchors.describe(picture = ask.sees), webSearch = false,
                chatId = thread, pdfOf = note.takeIf { provider != Provider.COMPATIBLE && getSharedPreferences("penlens-ai-panel", MODE_PRIVATE).getBoolean("share-pdf", true) },
                turnId = ask.sessionId, pageSlot = ask.slot, sourceNoteId = note.id, stop = ask.stop,
                tutorKind = ask.kind, tutorSessionId = ask.sessionId, holdTutorFor = note.id.takeUnless { kept },
                namingSource = config,
                byLabel = if (config == null) getString(R.string.tutor_fake_by) else if (provider == Provider.COMPATIBLE) config.model else "${NoteChatPanel.shortName(config.provider)}: ${config.model}",
                ask = { request ->
                    val log = tutorLogs.read(note.id)
                    val earlier = if (log.keep == true) kr.penlens.tutor.TutorLogStore.contextFor(log, ask.slot,
                        excludingSessionIds = request.history.mapNotNull { it.tutorSessionId }.toSet()) else ""
                    val tutorRequest = request.copy(tutorDirections = ModelApi.TUTOR_INSTRUCTION,
                        allowServerStore = kept && request.allowServerStore,
                        context = listOfNotNull(request.context, ask.extra.takeIf { it.isNotBlank() },
                            earlier.takeIf { it.isNotBlank() }?.let { "Earlier tutoring on this note:\n$it" }).joinToString("\n\n"),
                        memos = listOf(request.memos, memory).filter { it.isNotBlank() }.joinToString("\n\n"),
                        onPartial = { text ->
                            main.post { raw(text) }
                            request.onPartial?.invoke(kr.penlens.tutor.TutorScript.plain(text, finished = false))
                        })
                    val answer = if (config == null) fakeTutorAnswer(ask, tutorRequest) else
                        kr.penlens.provider.OpenAIChatThreads.converse(config, tutorRequest, credentials, conversation, scope, thread)
                    whole = answer.paragraphs.joinToString("\n\n")
                    answer.copy(paragraphs = listOf(kr.penlens.tutor.TutorScript.plain(whole)))
                }) { result ->
                ask.picture.recycle()
                done(result.fold({ Result.success(whole) }, { Result.failure(it) }))
            }
        }

        override fun by(): String {
            val provider = tutorProvider() ?: return getString(R.string.tutor_fake_by)
            val config = runCatching { configFor(kr.penlens.provider.TaskModels.Task.TUTOR, provider) }.getOrNull() ?: return ""
            return if (provider == Provider.COMPATIBLE) config.model else "${NoteChatPanel.shortName(provider)}: ${config.model}"
        }

        override fun locates(): Boolean = pointProvider() != null

        override fun locate(pictureJpeg: String, area: String, said: String, done: (String?) -> Unit) {
            val provider = pointProvider() ?: run { done(null); return }
            val config = runCatching { configFor(kr.penlens.provider.TaskModels.Task.TUTOR_POINT, provider) }.getOrNull() ?: run { done(null); return }
            val main = android.os.Handler(android.os.Looper.getMainLooper())
            calls.execute {
                val answer = runCatching { ModelApi.locate(config, pictureJpeg, area, said) }.getOrNull()
                main.post { done(answer) }
            }
        }

        override fun sealed(): Boolean? = kr.penlens.sync.SyncConnection(this@MainActivity).driveSealed()
        override fun logs() = tutorLogs
        override fun lectures() = lectureTexts
    }

    private fun fakeTutorAnswer(ask: TutorAsk, request: ChatRequest): ChatAnswer {
        val script = kr.penlens.tutor.TutorFake.script(ask.anchors, resources.configuration.locales[0].language == "ko")
        runCatching { java.io.File(cacheDir, "tutor-fake-picture.png").outputStream().use { ask.picture.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        for (piece in kr.penlens.tutor.TutorFake.pieces(script)) {
            if (request.stop?.isDone == true) throw java.util.concurrent.CancellationException()
            Thread.sleep(110)
            request.onPartial?.invoke(piece)
        }
        return ChatAnswer(listOf(script), null)
    }

    private fun readWithAi(picture: Bitmap, done: (Result<String>) -> Unit): Boolean {
        val provider = kr.penlens.provider.TaskModels.get(credentials, kr.penlens.provider.TaskModels.Task.OCR)?.provider
        if (provider == null || !hasProvider(provider)) return false
        val chosen = kr.penlens.provider.TaskModels.get(credentials, kr.penlens.provider.TaskModels.Task.OCR)?.model.orEmpty()
        val local = provider == Provider.COMPATIBLE && onLocalNetwork(chosen.ifBlank { modelName(provider) })
        withLocalNetwork(local) {
            background({
                try { ModelApi.readText(configFor(kr.penlens.provider.TaskModels.Task.OCR, provider), picture) } finally { picture.recycle() }
            }) { result -> done(result.fold({ Result.success(it) }, { Result.failure(ApiProblem(apiStatus(it))) })) }
        }
        return true
    }

    private fun saveKey(provider: Provider, typed: String) {
        val key = typed.trim()
        require(validApiKey(key)) { this@MainActivity.getString(R.string.ui_enter_a_valid_api_key) }
        val previous = credentials.secret("api.${provider.name}")
        credentials.setSecret("api.${provider.name}", key)
        if (previous != key) {
            modelCache.remove(provider)
            modelRequest[provider] = (modelRequest[provider] ?: 0) + 1
        }
    }

    private fun loadModels(provider: Provider, force: Boolean, done: (CatalogView) -> Unit) {
        if (!hasProvider(provider)) { done(CatalogView(message = this@MainActivity.getString(R.string.label_save_an_api_key_or_sign_in_with))); return }
        val cached = modelCache[provider]
        if (!force && cached != null && android.os.SystemClock.elapsedRealtime() - cached.at < 300000L) {
            done(CatalogView(cached.data, this@MainActivity.getString(R.string.label_recently_retrieved_models, cached.data.size)))
            return
        }
        val request = (modelRequest[provider] ?: 0) + 1
        modelRequest[provider] = request
        val local = provider == Provider.COMPATIBLE && kr.penlens.provider.OtherApis.all(credentials).any { it.local }
        withLocalNetwork(local) { listModels(provider, request, cached, done) }
    }

    private fun listModels(provider: Provider, request: Int, cached: ModelCache?, done: (CatalogView) -> Unit) {
        background({
            if (provider != Provider.COMPATIBLE) ModelApi.listModels(provider, auth(provider))
            else {
                val apis = kr.penlens.provider.OtherApis.all(credentials)
                val lists = apis.map { api -> runCatching { ModelApi.listOther(api, kr.penlens.provider.OtherApis.key(credentials, api.id)) } }
                if (lists.isNotEmpty() && lists.all { it.isFailure }) throw lists.first().exceptionOrNull()!!
                lists.flatMap { it.getOrDefault(emptyList()) }
            }
        }) { result ->
            if (modelRequest[provider] != request) {
                done(CatalogView(modelCache[provider]?.data.orEmpty(), this@MainActivity.getString(R.string.label_refresh_the_model_list_and_try_again)))
                return@background
            }
            result.fold({ models ->
                modelCache[provider] = ModelCache(models, android.os.SystemClock.elapsedRealtime())
                done(CatalogView(models, if (models.isEmpty()) this@MainActivity.getString(R.string.label_no_models_found_for_this_key) else this@MainActivity.getString(R.string.label_connected_models_available, models.size)))
            }, { cause ->
                val data = cached?.data.orEmpty()
                done(CatalogView(data, ErrorShown.stored(this@MainActivity, apiStatus(cause)) + if (data.isNotEmpty()) this@MainActivity.getString(R.string.label_showing_the_previous_list) else ""))
            })
        }
    }

    internal fun sendWithContext(scope: String, provider: Provider, prompt: String, snapshot: Bitmap?,
                                recognized: String?, webSearch: Boolean, includeReferences: Boolean = true,
                                chatId: String? = null, pdfOf: Notebook? = null, again: Int? = null,
                                turnId: String = java.util.UUID.randomUUID().toString(),
                                pageSlot: Int? = null, replyTo: String? = null, revisionOf: String? = null, sourceNoteId: String? = null,
                                stop: java.util.concurrent.CompletableFuture<Unit>? = null,
                                attachments: List<ChatAttachment> = emptyList(),
                                ask: ((ChatRequest) -> ChatAnswer)? = null,
                                byLabel: String? = null,
                                tutorKind: String? = null, tutorSessionId: String? = null, holdTutorFor: String? = null,
                                namingSource: ApiConfig? = null,
                                done: (Result<List<String>>) -> Unit) {
        if (prompt.length > ConversationStore.QUESTION_LIMIT) {
            done(Result.failure(ApiProblem(this@MainActivity.getString(R.string.label_questions_can_contain_up_to_5_000_characters), code = "question_too_long")))
            return
        }
        if (provider == Provider.COMPATIBLE && !askedLocalNetwork && !localNetworkAllowed() && onLocalNetwork(modelName(provider))) {
            withLocalNetwork(true) {
                sendWithContext(scope, provider, prompt, snapshot, recognized, webSearch, includeReferences, chatId, pdfOf, again,
                    turnId, pageSlot, replyTo, revisionOf, sourceNoteId, stop, attachments, ask, byLabel, tutorKind, tutorSessionId, holdTutorFor, namingSource, done)
            }
            return
        }
        val space = conversation.read(scope)
        val thread = chatId ?: space.active
        val chat = space.conversations.firstOrNull { it.id == thread }
        if (chat == null) {
            done(Result.failure(ApiProblem(this@MainActivity.getString(R.string.label_this_conversation_was_deleted_choose_another_conversation))))
            return
        }
        val original = revisionOf?.let { id -> chat.turns.firstOrNull { it.id == id } } ?: again?.let(chat.turns::getOrNull)
        val history = when {
            !includeReferences -> emptyList()
            original != null && original.status != null && original.replyTo == null -> emptyList()
            else -> space.history(thread, original?.let(chat.turns::indexOf), original?.replyTo ?: replyTo,
                window = ModelApi.contextWindow(provider, modelName(provider)))
        }
        val by = byLabel ?: modelLabel(provider).takeIf(String::isNotBlank)?.let {
            if (provider == Provider.COMPATIBLE) it else "${NoteChatPanel.shortName(provider)}: $it"
        }
            ?: NoteChatPanel.shortName(provider)
        val memos = if (includeReferences) space.memos() else ""
        val context = recognized?.take(ConversationStore.CONTEXT_LIMIT)
        val keep = provider == Provider.OPENAI && keepOnOpenAi()
        val cache = aiCache()
        val attachedNote = attachments.takeIf { it.isNotEmpty() }?.let { list ->
            val pictures = list.count { it.kind == ChatAttachment.Kind.PICTURE }
            val names = listOfNotNull(pictures.takeIf { it > 0 }?.let { "$it picture(s)" }) +
                list.filter { it.kind != ChatAttachment.Kind.PICTURE }.map { "\"${it.name}\"" }
            "[Attached to this question: ${names.joinToString(", ")}. Only this question carries them; later questions see this line instead.]"
        }
        val keptContext = listOfNotNull(attachedNote, context).joinToString("\n\n").take(ConversationStore.CONTEXT_LIMIT)
        try {
            conversation.begin(scope, thread, Turn(prompt, "", if (tutorKind == null) keptContext else "", by = by, id = turnId,
                pageSlot = pageSlot ?: original?.pageSlot, sourceNoteId = sourceNoteId ?: original?.sourceNoteId, replyTo = replyTo ?: history.lastOrNull()?.id, revisionOf = original?.id, tutorKind = tutorKind, tutorSessionId = tutorSessionId), holdFor = holdTutorFor)
        } catch (e: IllegalStateException) {
            done(Result.failure(e))
            return
        }
        calls.execute {
            var answeredConfig = namingSource
            var receivedPartial = false
            val result = runCatching {
                val image = snapshot?.let(ModelApi::jpeg)
                val pdf = pdfOf?.let { notePdf(it, provider, ModelApi.cacheKey(scope, thread, it.id), cache, history.isNotEmpty(), pageSlot ?: original?.pageSlot, pictured = image != null) }
                val attached = ChatAttachments.prepare(attachments)
                if (attachments.isNotEmpty()) runCatching {
                    var picture = 0
                    conversation.keepFiles(scope, thread, turnId, attachments.mapNotNull { item ->
                        when (item.kind) {
                            ChatAttachment.Kind.PICTURE -> attached.pictures.getOrNull(picture++)?.let {
                                kr.penlens.context.KeepItem("picture", item.original, bytes = android.util.Base64.decode(it, android.util.Base64.DEFAULT))
                            }
                            ChatAttachment.Kind.PDF -> kr.penlens.context.KeepItem("pdf", item.original, source = item.file)
                            ChatAttachment.Kind.TEXT -> kr.penlens.context.KeepItem("text", item.original, source = item.file)
                        }
                    })
                }
                if (stop?.isDone == true) throw java.util.concurrent.CancellationException()
                val last = history.lastOrNull()
                val previous = last?.chain?.takeIf { keep && chat.includePriorTurns && it.isNotEmpty() && last.pdf == pdf?.chat?.digest.orEmpty() }
                val send = ask ?: if (kr.penlens.tutor.TutorFake.on) kr.penlens.tutor.TutorFake::chat else { request: ChatRequest ->
                    val config = apiConfig(provider)
                    answeredConfig = config
                    kr.penlens.provider.OpenAIChatThreads.converse(config, request, credentials, conversation, scope, thread)
                }
                val answer = send(ChatRequest(
                    question = prompt, context = keptContext.ifEmpty { null }, memos = memos,
                    imageJpeg = image,
                    history = history.map { ChatTurn(it.question, it.context, it.answer, it.tutorSessionId) },
                    pdf = pdf?.chat, pictures = attached.pictures, files = attached.files, texts = attached.texts,
                    webSearch = webSearch, cacheKey = ModelApi.cacheKey(scope, thread), promptCache = cache,
                    keepOnServer = keep, previous = previous, stop = stop,
                    allowServerStore = holdTutorFor == null && !conversation.hasHeldTutorTurns(scope, thread), onPartial = { partial ->
                        receivedPartial = true
                        conversation.answer(scope, thread, turnId, partial, "", "", status = "pending")
                    }))
                answer to pdf
            }
            runOnUiThread {
                val failureMessage = result.exceptionOrNull()?.let { if (stop?.isDone == true) this@MainActivity.getString(R.string.label_reply_stopped) else apiStatus(it) }
                fun saveResult() {
                    result.fold({ (answer, pdf) ->
                        conversation.answer(scope, thread, turnId, answer.paragraphs.joinToString("\n\n"),
                            answer.responseId.orEmpty(), answer.materialDigest ?: if (answer.responseId != null) pdf?.chat?.digest.orEmpty() else "",
                            status = if (answer.truncated) "interrupted" else "complete", usage = answer.usage)
                        val named = answeredConfig?.let { it.copy(model = answer.model ?: it.model) }
                        if (named != null || kr.penlens.tutor.TutorFake.on) runCatching { nameAfterAnswer(scope, thread, turnId, named) }
                    }, { cause ->
                        val interrupted = stop?.isDone == true ||
                            if (cause is ApiProblem) cause.code in setOf("stream_interrupted", "response.incomplete")
                            else receivedPartial && cause is IOException
                        conversation.answer(scope, thread, turnId, null, "", "", status = if (interrupted) "interrupted" else "failed",
                            error = failureMessage)
                    })
                }
                val saved = runCatching { saveResult() }
                if (saved.isFailure && (isFinishing || isDestroyed)) toast(this@MainActivity.getString(R.string.ui_could_not_save_the_ai_record_on_this_device))
                else if (saved.isFailure) {
                    PenDialog.Builder(this).setTitle(this@MainActivity.getString(R.string.ui_could_not_save_the_ai_record_on_this_device))
                        .setMessage(result.getOrNull()?.first?.paragraphs?.joinToString("\n\n") ?: saved.exceptionOrNull()?.shown(this@MainActivity))
                        .setPositiveButton(this@MainActivity.getString(R.string.ui_retry_save)) { _, _ ->
                            runCatching { saveResult() }.onFailure { toast(it.shown(this@MainActivity) ?: this@MainActivity.getString(R.string.ui_could_not_save_the_record)) }
                        }.setNegativeButton(this@MainActivity.getString(R.string.c_close), null).show()
                }
                conversation.finished(turnId)
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.getOrNull()?.second?.skipped?.let(::toast)
                val saveFailure = saved.exceptionOrNull()
                if (saveFailure != null) done(Result.failure(saveFailure))
                else done(result.fold({ Result.success(it.first.paragraphs) }, { Result.failure(ApiProblem(failureMessage.orEmpty())) }))
            }
        }
    }

    internal fun compactConversation(scope: String, provider: Provider, thread: String, done: (Result<String>) -> Unit) {
        val chat = conversation.read(scope).conversations.firstOrNull { it.id == thread }
        val turns = chat?.turns.orEmpty().filter { it.answer.isNotEmpty() && (it.status == null || it.status == "complete") }
            .let { kr.penlens.context.ConversationHistory.select(it, ModelApi.contextWindow(provider, modelName(provider))) }
        if (chat == null || turns.isEmpty()) { done(Result.failure(ApiProblem(getString(R.string.ai_compact_nothing)))); return }
        val by = modelLabel(provider).takeIf(String::isNotBlank)?.let {
            if (provider == Provider.COMPATIBLE) it else "${NoteChatPanel.shortName(provider)}: $it"
        } ?: NoteChatPanel.shortName(provider)
        val question = getString(R.string.ai_compact_question)
        calls.execute {
            val result = runCatching {
                ModelApi.converse(apiConfig(provider), ChatRequest(
                    question = ModelApi.COMPACT_INSTRUCTION,
                    history = turns.map { ChatTurn(it.question.take(ConversationStore.QUESTION_LIMIT),
                        it.context.take(ConversationStore.CONTEXT_LIMIT), it.answer.take(11000)) },
                    cacheKey = ModelApi.cacheKey(scope, thread), promptCache = aiCache()))
            }
            runOnUiThread {
                done(result.fold({ answer ->
                    runCatching {
                        val summary = answer.paragraphs.joinToString("\n\n").trim()
                        if (summary.isEmpty()) throw ApiProblem(getString(R.string.label_no_reply_received))
                        val id = conversation.addThread(scope, getString(R.string.ai_compact_thread_name, chat.uiTitle(this)).take(80))
                        val now = System.currentTimeMillis()
                        conversation.log(scope, id, Turn(question, summary, by = by, id = java.util.UUID.randomUUID().toString(),
                            order = now, createdAt = now, status = "complete", usage = answer.usage))
                        id
                    }
                }, { Result.failure(ApiProblem(apiStatus(it))) }))
            }
        }
    }

    private fun forgetKept(ids: List<String>) {
        val key = credentials.secret("api.${Provider.OPENAI.name}") ?: return
        calls.execute { ModelApi.forgetKept(key, ids) }
    }

    internal class NotePdf(val chat: ChatPdf?, val skipped: String?, val coverage: kr.penlens.provider.NotePdfCoverage)

    internal fun notePdf(book: Notebook, provider: Provider, conversation: String, cache: Boolean, continuing: Boolean = false,
                         pageSlot: Int? = null, pictured: Boolean = true, byteLimit: Long = ModelApi.pdfLimit(provider),
                         pageLimit: Int = ModelApi.pdfPageLimit(provider, ModelApi.contextWindow(provider, modelName(provider)))): NotePdf {
        if (provider == Provider.COMPATIBLE) return NotePdf(null, null,
            kr.penlens.provider.NotePdfCoverage("none", 0, 0, pageManagement.order(book).size, "unsupported"))
        val dir = java.io.File(cacheDir, "ai-pdf").apply { mkdirs() }
        dir.listFiles().orEmpty().filter { System.currentTimeMillis() - it.lastModified() > 7 * 86_400_000L }.forEach { it.delete() }
        val file = java.io.File(dir, if (cache) "chat-$conversation.pdf" else "fresh-$conversation.pdf")
        storage.flush()
        val result = kr.penlens.provider.NotePdfWindow.prepare(pageManagement.order(book), pageSlot, byteLimit, pageLimit,
            file, continuing, cache, parts = { slots ->
                val sources = if (book.kind == Kind.PDF)
                    kr.penlens.storage.PdfPageSources.read(kr.penlens.storage.PdfPageSources.fileFor(storage.pdf(book.id))) else emptyMap()
                val picturesBySlot = runCatching { pageImages.all(book.id) }.getOrDefault(emptyList()).groupBy { it.page }
                kr.penlens.provider.NotePdfParts(slots.map { slot ->
                    kr.penlens.provider.NotePdfParts.page(slot, if (book.kind == Kind.PDF) sources[slot] ?: slot else null,
                        storage.ink(book.id, slot), picturesBySlot[slot].orEmpty(), typed.page(book.id, slot))
                })
            }, pictured = pictured) { order, target ->
            val sources = if (book.kind == Kind.PDF)
                kr.penlens.storage.PdfPageSources.read(kr.penlens.storage.PdfPageSources.fileFor(storage.pdf(book.id))) else emptyMap()
            val drawnStrokes = HashMap<Int, List<Long>>()
            val drawnPictures = HashMap<Int, List<String>>()
            val drawnTexts = HashMap<Int, Map<String, String>>()
            val drawingStore = object : kr.penlens.domain.NotebookStore by storage {
                override fun ink(id: String, page: Int) = storage.ink(id, page)
                    .also { strokes -> if (id == book.id) drawnStrokes[page] = strokes.map(kr.penlens.provider.NotePdfParts::mark) }
            }
            target.outputStream().use { out ->
                PdfExport.annotated(book, storage.pdf(book.id), drawingStore, out, order, notePaper.read(book), notePaper.size(book),
                    paperColor(book), { slot, width ->
                        val rows = pictureRows(book.id, slot)
                        drawnPictures[slot] = rows.map { it.id }
                        pictures(book.id, rows, width)
                    }, sources) { page -> typed.page(book.id, page).also { blocks -> drawnTexts[page] = blocks.associate { it.id to it.text } } }
            }
            if (order.all { it in drawnStrokes && it in drawnPictures && it in drawnTexts }) kr.penlens.provider.NotePdfParts(order.map { slot ->
                kr.penlens.provider.NotePdfParts.Page(slot, if (book.kind == Kind.PDF) sources[slot] ?: slot else null,
                    drawnStrokes.getValue(slot), drawnPictures.getValue(slot), drawnTexts.getValue(slot))
            }) else null
        }
        return NotePdf(result.file?.let { ChatPdf(it, sha256(it), result.coverage) },
            if (result.file == null) this@MainActivity.getString(R.string.label_sent_without_the_pdf_because_it_exceeds_mb, byteLimit / (1024 * 1024)) else null,
            result.coverage)
    }

    private fun sha256(file: java.io.File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun artifactChat(item: Artifact, capture: () -> Bitmap?, close: () -> Unit): android.view.View =
        contextChat("artifact:${item.id}", close, capture).make()

    private val contextChats = java.util.WeakHashMap<NoteChatPanel, String>()

    private fun contextChat(scope: String, close: () -> Unit, capture: (() -> Bitmap?)? = null): NoteChatPanel =
        NoteChatPanel(ui, ::hasProvider, { ModelApi.supportsWebSearch(it, modelName(it)) },
            { conversation.read(scope) }, { getString(R.string.chat_visible_screen) }, { false },
            { mode -> if (mode == NoteChatPanel.Scope.PAGE) capture?.invoke()?.let { NoteChatPanel.Snapshot("아티팩트 현재 화면", it, displayLabel = getString(R.string.chat_context_label)) } else null },
            { req, done ->
                val chat = conversation.read(scope).conversations.firstOrNull { it.id == req.conversationId }
                val reference = req.replyTo?.let { id -> chat?.turns?.firstOrNull { it.id == id } }
                val context = listOfNotNull(req.context?.let { "[첨부 이미지] ${it.label}" },
                    req.again?.let { chat?.turns?.getOrNull(it)?.context?.takeIf(String::isNotBlank) }
                        ?.let { "이전 질문에 사용한 글 문맥입니다.\n$it" },
                    reference?.takeIf { it.status != null && it.status != "complete" }?.let { "${it.question}\n${it.answer}" })
                    .joinToString("\n\n").ifBlank { null }
                sendWithContext(scope, req.provider, req.query, req.context?.image, context, req.web, req.includeReferences,
                    req.conversationId, again = req.again, turnId = req.id, pageSlot = reference?.pageSlot,
                    replyTo = req.replyTo, sourceNoteId = reference?.sourceNoteId, stop = req.stop, attachments = req.attachments, done = done)
            }, close, { close(); openSettings() }, { selected -> showSessions(scope, selected) }, { scope },
            { newSession(scope) }, allowRegion = false,
            offerScreen = capture != null, openOrigin = ::openChatOrigin, models = modelChoice, threads = chatThreads { scope },
            ai = chatTools { scope }).also { contextChats[it] = scope }

    internal fun chatTools(scope: () -> String) = NoteChatPanel.Tools(
        attach = ::pickAttachments,
        compact = { provider, thread, done -> compactConversation(scope(), provider, thread, done) },
        contextWindow = { provider -> ModelApi.contextWindow(provider, modelName(provider)) },
        suggest = ::suggestQuestions,
        suggestOn = { kr.penlens.provider.TaskModels.suggestOn(credentials) },
        setSuggestOn = { kr.penlens.provider.TaskModels.setSuggestOn(credentials, it) },
        fileOf = { conversation.fileOf(scope(), it) },
        openFile = ::openTurnFile)

    private fun openTurnFile(file: kr.penlens.context.TurnFile, local: java.io.File) {
        when (file.kind) {
            "picture" -> background({ local.readBytes() }) { read ->
                val bytes = read.getOrNull()
                if (bytes == null || isFinishing) { toast(getString(R.string.ai_turn_file_missing)); return@background }
                enlargePicture(this, "data:image/jpeg;base64," + android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP),
                    file.name, getString(R.string.ai_turn_open_elsewhere)) { openAttachment(local, "image/jpeg") }
            }
            "text" -> background({ local.bufferedReader().use { reader ->
                val buffer = CharArray(TURN_TEXT_SHOWN); var read = 0
                while (read < buffer.size) { val n = reader.read(buffer, read, buffer.size - read); if (n < 0) break; read += n }
                String(buffer, 0, read)
            } }) { read ->
                val words = read.getOrNull()
                if (words == null || isFinishing) { toast(getString(R.string.ai_turn_file_missing)); return@background }
                val body = ui.text(words, 14, Palette.ink).apply {
                    setTextIsSelectable(true); gravity = android.view.Gravity.TOP or android.view.Gravity.START
                    setLineSpacing(ui.dp(3).toFloat(), 1f); ui.pad(this, 4, 4)
                }
                val scroll = android.widget.ScrollView(this).apply { addView(body) }
                val frame = android.widget.FrameLayout(this).apply {
                    addView(scroll, android.view.ViewGroup.LayoutParams.MATCH_PARENT, (resources.displayMetrics.heightPixels * .6f).toInt())
                }
                PenDialog.Builder(this).setTitle(file.name).setWidth(PenDialog.ROOMY).setView(frame)
                    .setPositiveButton(getString(R.string.ai_turn_open_elsewhere)) { _, _ -> openAttachment(local) }
                    .setNegativeButton(getString(R.string.c_close), null).show()
            }
            else -> openAttachment(local)
        }
    }

    private fun chatThreads(scope: () -> String) = NoteChatPanel.Threads(
        add = { name -> conversation.addThread(scope(), name).also { id -> scope().let { if (it.startsWith("note:")) conversation.selectNote(it, id) } } },
        setHistory = { on -> conversation.setIncludePriorTurns(scope(), on) },
        setMemo = { memo, on -> conversation.setMemory(scope(), memo, on) },
        select = { id -> scope().let { if (it.startsWith("note:")) conversation.selectNote(it, id) else conversation.select(it, id) } },
        remove = { id -> conversation.removeThread(scope(), id) },
        rename = { id, name -> conversation.rename(scope(), name, id) },
        addMemo = { text -> conversation.remember(scope(), text) },
        editMemo = { id, text -> conversation.editMemory(scope(), id, text) },
        removeMemo = { id -> conversation.removeMemory(scope(), id) })

    private fun openChatDialog(scope: String, turn: String? = null, seed: String = "", snapshot: NoteChatPanel.Snapshot? = null,
                               parent: AiRecord? = null, regenerate: Boolean = false) {
        val dialog = android.app.Dialog(this)
        val panel = contextChat(scope, dialog::dismiss)
        panel.showSession(turn)
        if (seed.isNotEmpty() || parent != null) panel.seed(seed, parent?.turn?.id?.takeUnless { regenerate })
        snapshot?.let(panel::selectVisual)
        dialog.setContentView(panel.make())
        dialog.setOnDismissListener { panel.dispose() }
        dialog.show()
        val config = resources.configuration
        dialog.window?.setLayout(ui.dp(config.screenWidthDp.coerceAtMost(760)), ui.dp((config.screenHeightDp * .86f).toInt()))
        if (regenerate && parent != null) panel.regenerate(parent.turn)
    }

    private fun askArtifact(item: Artifact, image: Bitmap) = askInContext("artifact:${item.id}", "아티팩트 범위 질문", image, displayTitle = getString(R.string.chat_ref_artifact_range))

    private fun askInContext(scope: String, title: String, image: Bitmap?, seed: String = "", displayTitle: String = title) {
        if (image == null) { openChatDialog(scope, seed = seed); return }
        val crop = AssistantCrop(this, image)
        val body = ui.stack()
        ui.add(body, ui.text(this@MainActivity.getString(R.string.crop_instruction), 13, Palette.muted), FILL, WRAP)
        ui.add(body, crop, FILL, 215)
        PenDialog.Builder(this).setTitle(displayTitle).setView(body).setNegativeButton(this@MainActivity.getString(R.string.c_cancel), null)
            .setPositiveButton(this@MainActivity.getString(R.string.ui_write_a_question)) { _, _ -> openChatDialog(scope, seed = seed, snapshot = NoteChatPanel.Snapshot(title, crop.crop(), displayLabel = displayTitle)) }.show()
    }

    private fun showSessions(scope: String? = null, selected: ((String?) -> Unit)? = null) {
        val books by lazy {
            val trashed = storage.trashed()
            storage.notebooks().filterNot { it.id in trashed }.associateBy { "note:${it.id}" }
        }
        fun book(key: String) = active?.editor?.notebook?.takeIf { key == "note:${it.id}" } ?: books[key]
        val artifactTitles = mutableMapOf<String, String>()
        val numbers = mutableMapOf<String, Map<Int, Int>>()
        fun sourceName(key: String): String =
            when (key.substringBefore(':')) {
                "note" -> book(key)?.name ?: this@MainActivity.getString(R.string.chat_export_note)
                "artifact" -> artifactTitles.getOrPut(key) { artifactStore.find(key.substringAfter(':'))?.title ?: this@MainActivity.getString(R.string.library_artifacts) }
                "video" -> "YouTube · ${key.substringAfter(':')}"
                "local-video" -> this@MainActivity.getString(R.string.label_my_video)
                else -> this@MainActivity.getString(R.string.label_general_conversations)
            }
        fun owner(key: String, then: () -> Unit) {
            val note = if (key.startsWith("note:")) book(key) else null
            if (note == null || !cloud.driveOnly.has(note.id)) then() else withContent(listOf(note)) { then() }
        }
        fun open(key: String, thread: String, turn: String?) = owner(key) {
            if (key.startsWith("note:")) conversation.selectNote(key, thread) else conversation.select(key, thread)
            val ownerNote = if (key.startsWith("note:") && !conversation.shareNoteSession) book(key) else null
            if (ownerNote != null && active?.editor?.notebook?.id != ownerNote.id) {
                openWindow(ownerNote, adjacent = false, openChat = true, chatTurn = turn)
                return@owner
            }
            if (selected != null && (key == scope || scope?.startsWith("note:") == true && key.startsWith("note:") && active != null)) selected(turn)
            else if (active != null && key.startsWith("note:")) active?.openSession(turn)
            else openChatDialog(key, turn)
        }
        ConversationUi.sessions(ui, conversation, scope, ::sourceName, ::open, search = {
            val searchScope = if (scope?.startsWith("note:") == true) conversation.noteOwner(scope) else scope
            ConversationUi.records(ui, conversation, searchScope, ::sourceName, pageNumber = { record ->
                val slot = record.turn.pageSlot
                val origin = record.turn.sourceNoteId?.let { "note:$it" } ?: record.scope
                val note = if (slot != null && origin.startsWith("note:")) book(origin) else null
                if (note == null) null else numbers.getOrPut(note.id) {
                    pageManagement.order(note).withIndex().associate { it.value to it.index + 1 }
                }[slot]
            }, openPage = { record ->
                openChatOrigin(record.scope, record.turn)
            }, open = { open(it.scope, it.thread, it.turn.id) }, ask = { record, regenerate ->
                owner(record.scope) {
                    conversation.select(record.scope, record.thread)
                    openChatDialog(record.scope, record.turn.id, parent = record, regenerate = regenerate)
                }
            }, owner = ::owner)
        }, export = ::exportConversation, owner = ::owner)
    }

    private fun openChatOrigin(scope: String, turn: Turn) {
        val id = turn.sourceNoteId ?: scope.removePrefix("note:")
        val slot = turn.pageSlot ?: return
        if (active?.editor?.notebook?.id == id) { active?.showRecordPage(slot); return }
        val note = storage.notebooks().firstOrNull { it.id == id }?.takeUnless { it.id in storage.trashed() }
        if (note == null) toast(this@MainActivity.getString(R.string.ui_could_not_find_the_note_for_this_question)) else openWindow(note, adjacent = false, pageSlot = slot)
    }

    private fun newSession(scope: String) {
        val id = conversation.addThread(scope)
        if (scope.startsWith("note:")) conversation.selectNote(scope, id)
    }

    private fun exportConversation(chat: Conversation) {
        val formats = ConversationExport.entries
        PenDialog.Builder(this).setTitle(this@MainActivity.getString(R.string.chat_export)).setItems(formats.map { if (it == kr.penlens.context.ConversationExport.TEXT) getString(R.string.export_plain_text) else it.label }.toTypedArray()) { _, which ->
            val format = formats[which]
            PenDialog.Builder(this).setTitle(if (format == kr.penlens.context.ConversationExport.TEXT) getString(R.string.export_plain_text) else format.label).setItems(arrayOf(this@MainActivity.getString(R.string.ui_save_to_file), this@MainActivity.getString(R.string.library_sel_share))) { _, action ->
                val name = exportName(chat.title) + "." + format.ext
                background({
                    val dir = java.io.File(cacheDir, "exports").apply { mkdirs() }
                    dir.listFiles().orEmpty().filter { it.name.startsWith("session-") && it.isDirectory &&
                        System.currentTimeMillis() - it.lastModified() > 86_400_000L }.forEach { it.deleteRecursively() }
                    val folder = java.nio.file.Files.createTempDirectory(dir.toPath(), "session-").toFile()
                    java.io.File(folder, name).also { it.writeBytes(format.encode(chat)) }
                }) { result ->
                    result.onFailure { toast(this@MainActivity.getString(R.string.ui_could_not_create_the_conversation_file)) }.onSuccess { file ->
                        if (action == 0) {
                            chatExportFile = file.relativeTo(java.io.File(cacheDir, "exports")).path
                            createDocument(EXPORT_CHAT, format.mime, name)
                        } else {
                            val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.note-files", file, name)
                            val send = Intent(Intent.ACTION_SEND).setType(format.mime).putExtra(Intent.EXTRA_STREAM, uri)
                                .putExtra(Intent.EXTRA_SUBJECT, chat.title).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            startActivity(Intent.createChooser(send, this@MainActivity.getString(R.string.ui_share_conversation)))
                        }
                    }
                }
            }.show()
        }.show()
    }

    private fun apiStatus(error: Throwable): String = also {
        if (error !is ApiProblem && error !is IllegalArgumentException) ErrorLog.swallowed(error, "MainActivity.apiStatus")
    }.let { when {
        kr.penlens.sync.SyncRetry.localNetworkRefused(error) && !localNetworkAllowed() ->
            getString(R.string.label_local_network_permission_needed)
        else -> when (error) {
        is ApiProblem, is IllegalArgumentException, is ChatGptOAuthException -> error.message ?: getString(R.string.label_could_not_connect)
        is java.net.SocketTimeoutException -> getString(R.string.label_the_request_timed_out_try_again_in_a)
        is java.net.ConnectException, is java.net.UnknownHostException, is java.net.NoRouteToHostException ->
            getString(R.string.label_could_not_connect_to_the_provider_check_your)
        is java.io.IOException -> getString(R.string.label_connection_dropped_try_again)
        else -> { ErrorLog.swallowed(error, "MainActivity.apiStatus.other"); getString(R.string.label_could_not_handle_the_answer, error.javaClass.simpleName) }
    } } }

    private fun saveCloud(rawUrl: String, rawUser: String, password: String) {
        val url = rawUrl.trim()
        val parsed = runCatching { java.net.URI(url) }.getOrNull()
        require(url.length in 12..2000 && parsed?.scheme.equals("https", true) && parsed?.host != null &&
            parsed.userInfo == null && parsed.query == null && parsed.fragment == null) { getString(R.string.sync_enter_https) }
        val user = rawUser.trim()
        require(user.length in 1..200 && user.none { it.isISOControl() || it == ':' }) { getString(R.string.sync_webdav_user) }
        val value = password.ifEmpty { credentials.secret("webdav.password").orEmpty() }
        require(value.length in 1..600 && value.none { it.isISOControl() }) { getString(R.string.sync_webdav_password) }
        if (password.isNotEmpty()) credentials.setSecret("webdav.password", password)
        credentials.setValue("webdav.url", url)
        credentials.setValue("webdav.user", user)
    }

    @Suppress("DEPRECATION")
    private fun cloudAction(action: String, quiet: Boolean = false, onStatus: (String) -> Unit) {
        if (action == "sync") { requestSync(onStatus); return }
        if (cloudBusy) return
        var left = emptyList<String>()
        val config = cloudTarget() ?: run { if (!quiet) onStatus(getString(R.string.sync_no_account)); return }
        val drive = config is GoogleDriveTarget
        val keep = if (drive && action == "sync" && cloud.driveOnly.active) keptHere() else null
        cloudBusy = true
        if (!quiet) cloudDialog = ProgressPenDialog(this).apply {
            setMessage(if (action != "test") getString(R.string.sync_notes_in_progress) else if (drive) getString(R.string.sync_check_google) else getString(R.string.sync_check_webdav))
            setCancelable(false)
            show()
        }
        background({
            if (action == "test") { cloud.test(config); (if (drive) getString(R.string.sync_checked_google) else getString(R.string.sync_checked_webdav)) to null }
            else {
                storage.flush()
                pageManagement.recover()
                val it = cloud.sync(config)
                credentials.setValue(if (drive) "drive.last" else "webdav.last", System.currentTimeMillis().toString())
                if (keep != null) left = leaveIdle(config, keep)
                val parts = buildList {
                    if (it.uploaded > 0) add(getString(R.string.sync_uploaded_total, it.uploaded))
                    if (it.added > 0) add(getString(R.string.sync_new_total, it.added))
                    if (it.updated > 0) add(getString(R.string.sync_changed_total, it.updated))
                    if (it.removed > 0) add(getString(R.string.sync_deleted_total, it.removed))
                    if (it.conflicts > 0) add(getString(R.string.sync_conflicts_total, it.conflicts))
                    if (left.isNotEmpty()) add(getString(R.string.sync_offload_total, left.size))
                }
                (if (parts.isEmpty()) getString(R.string.sync_no_changes) else getString(R.string.sync_summary, parts.joinToString(", "))) to it
            }
        }) { outcome ->
            cloudBusy = false
            cloudDialog?.dismiss(); cloudDialog = null
            left.forEach(pdf::forget)
            openAfterSync?.let { id ->
                openAfterSync = null
                if (active == null && !settings) storage.notebooks().firstOrNull { it.id == id && it.id !in storage.trashed() }?.let(::open)
            }
            outcome.getOrNull()?.second?.let { changed ->
                if (changed.updated > 0 || changed.removed > 0 || changed.added > 0) reopenAfterSync()
            }
            val result = outcome.map { it.first }
            var redraw = false
            if (drive) {
                val error = outcome.exceptionOrNull()
                val state = when {
                    error is DriveLocked -> "locked"
                    error is DriveUnsealed -> "unsealed"
                    error == null -> if ((config as GoogleDriveTarget).seal != null) "sealed" else "plain"
                    else -> null
                }
                if (state != null && state != credentials.value("drive.crypto")) {
                    credentials.setValue("drive.crypto", state)
                    redraw = settings
                }
            }
            if (quiet) {
                outcome.exceptionOrNull()?.let { e ->
                    e.shownKnown(this@MainActivity)?.takeIf { (ErrorText.of(e)?.code in ErrorShown.reconnect || e is DriveLocked || e is DriveUnsealed) && !reconnectShown }
                }?.let {
                    reconnectShown = true
                    onStatus(it)
                }
                if (redraw) render()
                val got = outcome.getOrNull()?.second
                if (got != null && (got.added > 0 || got.updated > 0 || got.removed > 0 || got.conflicts > 0 || left.isNotEmpty()))
                    onStatus(result.getOrDefault(""))
                return@background
            }
            val message = result.getOrElse { error ->
                if (error is java.net.SocketTimeoutException) getString(R.string.sync_timed_out)
                else error.shownKnown(this@MainActivity)
                    ?: if (drive) getString(R.string.sync_google_failed) else getString(R.string.sync_webdav_failed)
            }
            if (redraw) { render(); toast(message) } else onStatus(message)
        }
    }

    private val syncRequests = mutableListOf<java.io.Closeable>()

    private fun lastSync(): Long = maxOf((kr.penlens.sync.AutoSync.state as? kr.penlens.sync.AutoSync.State.Idle)?.lastSuccess ?: 0L,
        credentials.value(if (driveConnected()) "drive.last" else "webdav.last").toLongOrNull() ?: 0L)

    private fun requestSync(onStatus: (String) -> Unit) {
        if (cloudTarget() == null) { onStatus(getString(R.string.sync_no_account)); return }
        syncRequests.forEach { it.close() }; syncRequests.clear()
        val before = lastSync()
        var started = false
        var delivered = 0
        var watch: java.io.Closeable? = null
        watch = kr.penlens.sync.AutoSync.observe { state ->
            delivered++
            val answer = when (state) {
                kr.penlens.sync.AutoSync.State.WaitingForWifi -> {
                    onStatus(getString(R.string.sync_wait_wifi_hint))
                    null
                }
                is kr.penlens.sync.AutoSync.State.Running, is kr.penlens.sync.AutoSync.State.Pending -> { started = true; null }
                is kr.penlens.sync.AutoSync.State.Idle -> if ((state.lastSuccess ?: 0L) > before) if (state.waitingForClose > 0) resources.getQuantityString(R.plurals.sync_after_close, state.waitingForClose, state.waitingForClose) else getString(R.string.panel_sync_done) else null
                is kr.penlens.sync.AutoSync.State.Failed -> if (!started) null
                    else if (state.needsReconnect) getString(R.string.sync_failed_reconnect) else ErrorShown.stored(this@MainActivity, state.message)
                kr.penlens.sync.AutoSync.State.Off -> if (delivered > 1) getString(R.string.sync_start_failed) else null
                else -> null
            }
            if (answer != null) {
                watch?.let { it.close(); syncRequests.remove(it) }
                onStatus(answer)
            }
        }
        syncRequests += watch
        kr.penlens.sync.AutoSync.syncNow("manual")
    }

    private var leaving = false

    private fun leaveIdleAfterSync() {
        if (leaving || !cloud.driveOnly.active) return
        val target = cloudTarget() as? GoogleDriveTarget ?: return
        val keep = keptHere()
        leaving = true
        background({ leaveIdle(target, keep) }) { result ->
            leaving = false
            val left = result.getOrDefault(emptyList())
            left.forEach(pdf::forget)
            if (left.isNotEmpty() && active == null && !settings && !artifacts) render()
        }
    }

    private fun reopenAfterSync() {
        val screen = active ?: return
        val id = screen.editor.notebook.id
        val fresh = library.all().find { it.id == id }
        if (fresh == null || id in storage.trashed()) {
            toast(getString(R.string.sync_deleted_elsewhere))
            closeEditor()
            return
        }
        pdf.forget(id)
        if (fresh.kind == Kind.PDF) pdf.loadSizes(id) { if (active === screen) screen.reloadNote(fresh) }
        else screen.reloadNote(fresh)
    }

    private fun <T> waitAlone(name: String, work: () -> T, done: (Result<T>) -> Unit) {
        Thread({
            val result = runCatching(work)
            runOnUiThread { if (!isDestroyed && !isFinishing) done(result) }
        }, name).apply { isDaemon = true }.start()
    }

    private fun <T> typedEdit(id: String, work: () -> T, done: (Result<T>) -> Unit) {
        val edit = kr.penlens.storage.DocumentTextRevisions.beginEdit(id)
        calls.execute {
            val result = runCatching(work)
            edit.resolve(result.isSuccess)
            runOnUiThread { if (!isDestroyed && !isFinishing) done(result) }
        }
    }

    private fun <T> background(work: () -> T, done: (Result<T>) -> Unit) {
        calls.execute {
            val result = runCatching(work)
            runOnUiThread { if (!isDestroyed && !isFinishing) done(result) }
        }
    }

    private fun closeArtifact() { artifact = null; runArtifact = false; render() }

    private fun leaveArtifacts() { artifacts = false; closeArtifact() }

    private fun toggleArtifactScript() {
        val item = artifact ?: return
        if (runArtifact) {
            artifactStore.setScriptsAllowed(item, false)
            runArtifact = false; render()
            return
        }
        PenDialog.Builder(this).setTitle(this@MainActivity.getString(R.string.label_run_script))
            .setMessage(this@MainActivity.getString(R.string.label_run_only_code_from_a_source_you_trust))
            .setNegativeButton(this@MainActivity.getString(R.string.c_cancel), null)
            .setPositiveButton(this@MainActivity.getString(R.string.label_run)) { _, _ ->
                artifactStore.setScriptsAllowed(item, true)
                runArtifact = true
                render()
            }.show()
    }

    private fun launchArtifactExport(item: Artifact) {
        artifactUi.persistNow()
        exportArtifactId = item.id
        createDocument(EXPORT_ARTIFACT, "application/zip", artifactStore.exportName(item))
    }

    @Suppress("DEPRECATION")
    private fun writeArtifactExport(uri: Uri, id: String) {
        val item = artifactStore.list().find { it.id == id } ?: return
        val wait = ProgressPenDialog(this).apply { setMessage(this@MainActivity.getString(R.string.label_exporting_artifact_zip)); setCancelable(false); show() }
        background({
            val temp = java.io.File.createTempFile("artifact-export-", ".zip", cacheDir)
            try {
                temp.outputStream().use { artifactStore.export(item, it) }
                (contentResolver.openOutputStream(uri, "wt") ?: throw IOException()).use { out ->
                    temp.inputStream().use { it.copyTo(out) }
                }
            } finally { temp.delete() }
        }) { result ->
            wait.dismiss()
            toast(if (result.isSuccess) this@MainActivity.getString(R.string.label_artifact_zip_exported) else this@MainActivity.getString(R.string.label_could_not_export_the_artifact_zip))
        }
    }

    private fun importArtifact(uri: Uri, noteId: String? = null, fromShare: Boolean = false) {
        if (artifactImporting) { toast(this@MainActivity.getString(R.string.ui_importing_the_file)); return }
        artifactImporting = true
        toast(this@MainActivity.getString(R.string.label_saving_an_artifact_copy))
        importWorker.execute {
            val result = runCatching {
                val name = filename(uri)
                val title = if ('.' in name) name else {
                    val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(contentResolver.getType(uri))
                    if (ext.isNullOrEmpty()) name else "$name.$ext"
                }
                (contentResolver.openInputStream(uri) ?: throw IOException()).use { artifactStore.import(title, it) }
            }
            runOnUiThread {
                artifactImporting = false
                if (!isDestroyed && !isFinishing) {
                    val saved = result.getOrNull()
                    if (saved != null) {
                        if (noteId != null || artifacts || fromShare) openImported(saved, noteId)
                        else toast(this@MainActivity.getString(R.string.label_artifact_copy_saved_to_this_device))
                    } else {
                        val cause = result.exceptionOrNull()
                        val detail = if (cause is IOException) cause.shownKnown(this@MainActivity) else null
                        toast(detail ?: this@MainActivity.getString(R.string.label_could_not_import_the_file_check_the_format))
                    }
                }
            }
        }
    }

    private fun openImported(saved: Artifact, noteId: String?) {
        if (noteId == null) {
            settings = false; artifacts = true; artifact = saved; runArtifact = false; render()
        } else {
            val linked = NoteArtifactLinks(this).toggle(noteId, saved.id)
            if (active?.editor?.notebook?.id == noteId) showNoteArtifacts(noteId, saved)
            toast(if (linked) this@MainActivity.getString(R.string.label_file_imported_and_linked_to_this_note) else this@MainActivity.getString(R.string.label_file_saved_but_could_not_link_it_to))
        }
    }

    private fun pasteArtifact(shared: String? = null) {
        val noteId = active?.editor?.notebook?.id
        val clip = if (shared == null) getSystemService(android.content.ClipboardManager::class.java).primaryClip else null
        val item = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)
        val imageUri = item?.uri
        if (imageUri?.scheme == "content" && clip.description.hasMimeType("image/*")) {
            importArtifact(imageUri, noteId)
            return
        }
        val initial = shared ?: item?.text?.toString().orEmpty()

        val box = ui.stack().apply { ui.pad(this, 20, 2, 20, 3) }
        val title = EditText(this).apply { hint = this@MainActivity.getString(R.string.label_name_optional); isSingleLine = true }
        val code = EditText(this).apply {
            hint = this@MainActivity.getString(R.string.label_pasted_html_svg_or_source_code)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = 3; maxLines = 8
            setText(initial)
        }
        val html = android.widget.CheckBox(this).apply {
            text = this@MainActivity.getString(R.string.label_save_as_html_or_svg_preview)
            isChecked = initial.trimStart().startsWith("<")
        }
        box.addView(title); box.addView(code); box.addView(html)
        val dialog = PenDialog.Builder(this).setTitle(this@MainActivity.getString(R.string.label_paste_code)).setView(box).setNegativeButton(this@MainActivity.getString(R.string.c_cancel), null)
            .setPositiveButton(this@MainActivity.getString(R.string.label_create_a_copy), null).create()
        dialog.setOnShowListener {
            dialog.getButton(PenDialog.BUTTON_POSITIVE).setOnClickListener {
                val source = code.text.toString()
                if (source.isBlank()) { code.error = this@MainActivity.getString(R.string.label_paste_some_code_first); return@setOnClickListener }
                try {
                    val saved = artifactStore.paste(title.text.toString(), source, html.isChecked)
                    dialog.dismiss(); openImported(saved, noteId)
                } catch (_: IOException) { code.error = this@MainActivity.getString(R.string.label_could_not_save_the_file_you_can_paste) }
            }
        }
        dialog.show()
    }

    private fun linkArtifact(shared: String = "") {
        val noteId = active?.editor?.notebook?.id
        val url = EditText(this).apply {
            hint = this@MainActivity.getString(R.string.label_chatgpt_or_claude_share_link)
            setText(shared)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
        }
        val dialog = PenDialog.Builder(this).setTitle(this@MainActivity.getString(R.string.label_save_share_link)).setView(url)
            .setMessage(this@MainActivity.getString(R.string.label_the_link_is_saved_as_a_bookmark_for))
            .setNegativeButton(this@MainActivity.getString(R.string.c_cancel), null).setPositiveButton(this@MainActivity.getString(R.string.c_save), null).create()
        dialog.setOnShowListener {
            dialog.getButton(PenDialog.BUTTON_POSITIVE).setOnClickListener {
                try {
                    val saved = artifactStore.addLink(url.text.toString())
                    dialog.dismiss(); openImported(saved, noteId)
                } catch (error: IOException) { url.error = error.shown(this@MainActivity) }
            }
        }
        dialog.show()
    }

    override fun onDestroy() {
        val closing = windowNote
        closing?.let { conversation.dropHeldTutorTurns(it) }
        if (recordingOn) finishRecording()
        afterMicrophone = null
        if (RecordingService.onStopRequest === stopFromNotification) RecordingService.onStopRequest = null
        if (RecordingService.onStartFailed === recordingServiceFailed) RecordingService.onStartFailed = null
        if (RecordingService.onProtectionChanged === recordingProtection) RecordingService.onProtectionChanged = null
        macTranscription.onImported = null
        syncWatch?.close(); syncWatch = null
        syncRequests.forEach { it.close() }; syncRequests.clear()
        recordingsUi.dispose()
        windows.remove(this)
        if (windows.isEmpty()) kr.penlens.sync.AutoSync.onNotesChanged = null
        deviceTranslation?.close(); deviceTranslation = null
        nextUpdater?.close()
        noteArtifacts?.close()
        noteArtifacts = null
        artifactUi.dispose()
        active?.dispose()
        releaseAudio()
        videoView?.destroy()
        videoView = null
        ocr.close()
        oauthSerial++
        oauthAttempt?.close()
        oauthAttempt=null
        cloudDialog?.dismiss()
        libraryUi?.dispose()
        thumbWorker.shutdownNow()
        if (pdfPages.isInitialized()) pdf.dispose()
        runCatching { storage.flush(3_000) }
        closing?.let { kr.penlens.sync.AutoSync.editorClosed(it) }
        if (windows.isEmpty() && isFinishing && !isChangingConfigurations) kr.penlens.sync.AutoSync.appExit()
        calls.shutdown()
        importWorker.shutdown()
        super.onDestroy()
    }

    private fun openWindow(note: Notebook, adjacent: Boolean = true, pageSlot: Int? = null, openChat: Boolean = false, chatTurn: String? = null) {
        val owner = windows.firstOrNull { !it.isFinishing && it.windowNote == note.id }
        val tasks = getSystemService(android.app.ActivityManager::class.java).appTasks
        val existing = tasks.firstOrNull { task -> owner != null && task.taskInfo.taskId == owner.taskId }
        if (existing != null) {
            if (openChat) {
                if (owner?.active != null) owner.active?.openSession(chatTurn) else owner?.openChatAt = note.id to chatTurn
            }
            if (pageSlot != null) {
                if (owner?.active != null) owner.active?.showRecordPage(pageSlot) else owner?.recordPage = note.id to pageSlot
            }
            existing.moveToFront(); return
        }
        if (cloud.driveOnly.has(note.id)) {
            withContent(listOf(note)) { (local) -> openWindow(local, adjacent, pageSlot, openChat, chatTurn) }
            return
        }
        val uri = Uri.Builder().scheme("penlens").authority("note").appendPath(note.id).build()
        startActivity(Intent(this, NoteWindowActivity::class.java).setData(uri)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_NEW_TASK)
            .apply { if (adjacent) addFlags(Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT); if (pageSlot != null) putExtra("recordPage", pageSlot)
                if (openChat) { putExtra("openChat", true); putExtra("chatTurn", chatTurn) }
            })
    }

    private fun open(notebook: Notebook) {
        if (windowNote == notebook.id) return
        if (windows.any { it !== this && !it.isFinishing && it.windowNote == notebook.id }) {
            openWindow(notebook)
            if (documentWindow) finishAndRemoveTask()
            return
        }
        if (cloud.driveOnly.has(notebook.id)) {
            withContent(listOf(notebook)) { (fresh) -> if (!cloud.driveOnly.has(fresh.id)) open(fresh) }
            return
        }
        openingNote?.let { kr.penlens.sync.AutoSync.editorClosed(it) }
        openingNote = notebook.id
        kr.penlens.sync.AutoSync.editorOpened(notebook.id)
        val current = library.all().find { it.id == notebook.id }?.takeIf { it.id !in storage.trashed() }
        if (current == null || cloud.driveOnly.has(notebook.id)) {
            openingNote = null
            kr.penlens.sync.AutoSync.editorClosed(notebook.id)
            if (current == null) { toast(getString(R.string.sync_deleted_elsewhere)); render() }
            else withContent(listOf(current)) { (fresh) -> if (!cloud.driveOnly.has(fresh.id)) open(fresh) }
            return
        }
        kr.penlens.render.Perf.begin("open")
        if (current.kind == Kind.PDF && pdf.cachedSizes(current.id) == null) {
            pdf.loadSizes(current.id) { sizes ->
                if (isDestroyed || isFinishing || openingNote != current.id) return@loadSizes
                if (sizes == null) toast(getString(R.string.pdf_failed_ink_retained))
                openEditor(current)
            }
            return
        }
        openEditor(current)
    }

    private fun openEditor(notebook: Notebook) {
        active?.editor?.notebook?.id?.takeIf { it != notebook.id }?.let { conversation.dropHeldTutorTurns(it) }
        openingNote = null
        if (documentWindow) setTaskDescription(android.app.ActivityManager.TaskDescription.Builder().setLabel(notebook.name).build())
        val session = library.open(notebook)
        val book = { session.notebook }
        var noteShape = if (notebook.kind == Kind.NOTE) runCatching { notePaper.size(notebook) }.getOrDefault(PaperSize.LANDSCAPE)
            else PaperSize.LANDSCAPE
        val aspectOf: (Int) -> Float = { slot ->
            if (book().kind == Kind.PDF) pdfAspect(book().id, slot) else noteShape.aspect
        }
        active = EditorScreen(ui, session, pdf, aspectOf,
            { slot, width, done -> pageImage(book(), slot, width, aspectOf(slot), done) },
            ::render, ::closeEditor, ::toggleRecorder, { picker(ATTACH, "*/*") },
            { recorder.since }, { showNoteMedia(book().id) }, ::openSettings, ::hasProvider,
            { provider -> modelName(provider).takeIf(String::isNotEmpty)?.let { model ->
                getString(R.string.provider_and_effort, model, ConnectionScreen.effortName(this, reasoning(provider), ModelApi.metadata(provider, model)))
            } }, { launchNotebookExport(book()) },
            { newSession("note:${book().id}") },
            { conversation.noteOwner("note:${book().id}") }, ::openChatOrigin,
            { conversation.noteSession("note:${book().id}") },
            { onDismiss -> showSessions("note:${book().id}", onDismiss) },
            { request, done ->
                val about = listOfNotNull(
                    request.context?.let {
                        if (it.region) "[첨부 이미지] ${it.label}. 사용자가 노트에서 펜으로 고른 범위예요. 질문은 이 범위에 대한 것이니 이미지 안의 내용을 근거로 답하세요."
                        else "[첨부 이미지] ${it.label}. 사용자가 지금 보고 있는 화면이에요. 이미지에서 읽을 수 있는 내용을 근거로 답하세요."
                    },
                    request.lecture?.let { "[수업 녹음 전사]\n$it" },
                    request.notes?.let { "[지금 열린 노트]\n$it" })
                    .joinToString("\n\n").ifBlank { null }
                sendWithContext(request.ownerScope, request.provider, request.query, request.context?.image,
                    about, request.web, request.includeReferences, request.conversationId,
                    if (request.pdf) book() else null, request.again, request.id, pageSlot = request.pageSlot, sourceNoteId = book().id, replyTo = request.replyTo, stop = request.stop,
                    attachments = request.attachments, done = done)
            },
            { showNoteArtifacts(book().id) },
            { provider -> ModelApi.supportsWebSearch(provider, modelName(provider)) },
            { body -> runCatching { conversation.remember("note:${book().id}", body) }
                .onSuccess { toast(getString(R.string.note_memo_saved)) }
                .onFailure { toast(it.shown(this@MainActivity) ?: this@MainActivity.getString(R.string.label_could_not_save_the_memo)) } }, ocr,
            { page, point ->
                recordingTimeline?.mark(page, point?.x, point?.y, android.os.SystemClock.elapsedRealtime())
            },
            { page -> runCatching { typed.page(book().id, page) } },
            { page -> storage.ink(book().id, page) },
            { note ->
                runCatching { pageManagement.order(note) }.getOrElse {
                    toast(this@MainActivity.getString(R.string.page_order_failed))
                    (0 until note.pages).toList()
                }
            },
            { operation, destination, done ->
                if (recorder.since != null && operation != PageOperation.INSERT) done(Result.failure(CodedIOException(ErrorCode.SYS_001, this@MainActivity.getString(R.string.label_finish_the_recording_and_try_again))))
                else {
                    if (recorder.since == null) releaseAudio()
                    val before = book()
                    background({ storage.flush(); pageManagement.apply(before, operation, destination) }) { result ->
                        if (result.isSuccess && before.kind == Kind.PDF) pdf.loadSizes(before.id) { done(result) }
                        else done(result)
                    }
                }
            },
            { page, area, text, rich, role, done ->
                val id = book().id
                typedEdit(id, { typed.append(id, page, area, text, rich, role) }, done)
            },
            { before, area, text, rich, done ->
                val id = book().id
                typedEdit(id, { typed.edit(id, before, area, text, rich) }, done)
            },
            { block, done ->
                val id = book().id
                typedEdit(id, { typed.remove(id, block) }, done)
            },
            { paperTemplate(book()) },
            { template, done ->
                val target = book()
                background({ notePaper.save(target, template) }, done)
            },
            { noteShape },
            { size, done ->
                val target = book()
                background({ notePaper.saveSize(target, size) }) { result ->
                    if (result.isSuccess) noteShape = size
                    done(result)
                }
            },
            { name -> session.rename(name) },
            { page, done ->
                val target = book()
                thumbWorker.execute {
                    val result = runCatching {
                        val img = if (target.kind == Kind.PDF) requireNotNull(runCatching { pdf.page(target.id, page, 1450) }.getOrNull()) {
                            this@MainActivity.getString(R.string.label_could_not_read_pdf_page, page + 1)
                        } else null
                        val pics = pictures(target.id, page, 1450)
                        try {
                            PagePainter.image(PagePainter.Page(aspectOf(page), if (target.kind == Kind.NOTE) paperTemplate(target) else null,
                                img, runCatching { typed.page(target.id, page) }.getOrDefault(emptyList()), storage.ink(target.id, page),
                                images = pics, background = paperColor(target)), Region(0f, 0f, 1f, 1f), 1450)
                        } finally { pics.forEach { it.second.recycle() } }
                    }
                    runOnUiThread { if (!isDestroyed) done(result) }
                }
            },
            { provider, request, done ->
                background({ NoteAssist.run(configFor(kr.penlens.provider.TaskModels.Task.SUMMARY, provider), request) }) { result ->
                    done(result.fold({ Result.success(it) }, { Result.failure(ApiProblem(apiStatus(it))) }))
                }
            },
            { provider, target, from, blocks, done ->
                background({
                    val source = PdfOverlay.source(target, blocks, from)
                    val result = ModelApi.transformText(configFor(kr.penlens.provider.TaskModels.Task.TRANSLATE, provider),
                        PdfOverlay.prompt, source).joinToString("\n\n")
                    PdfOverlay.attach(result, blocks)
                }) { result ->
                    done(result.fold({ Result.success(it) }, { Result.failure(ApiProblem(apiStatus(it))) }))
                }
            }, pageImages, { pick ->
                when (pick) {
                    ImagePick.CAMERA -> takePhoto()
                    ImagePick.GALLERY -> picker(PICK_IMAGE, "image/*")
                    ImagePick.PAGE_IMAGES -> picker(PICK_PAGE_IMAGES, "image/*", multiple = true)
                    ImagePick.PAGE_PDF -> picker(PICK_PAGE_PDF, "application/pdf")
                }
            },
            { slot, restoreAt, done ->
                if (recorder.since != null) done(Result.failure(CodedIOException(ErrorCode.SYS_001, this@MainActivity.getString(R.string.label_finish_the_recording_and_try_again))))
                else {
                    val before = book()
                    background({ storage.flush(); pageManagement.hide(before, slot, restoreAt) }, done)
                }
            }, ::artifactPicture, { printNote(book()) }, { shareNote(book()) }, modelChoice, lecture.button { active },
            listening, ::withMicrophone, ::deviceTranslator,
            recordingClock = { recordingClock(book().id) }, replayTap = { at -> replayTap(at) },
            moveText = { before, page, area, done ->
                val id = book().id
                typedEdit(id, { typed.move(id, before, page, area) }, done)
            }, aiReader = ::readWithAi, chatThreads = chatThreads { conversation.noteOwner("note:${book().id}") },
            chatTools = chatTools { conversation.noteOwner("note:${book().id}") }, tutor = tutorHost(book), noteColors = ::noteDark to ::setNoteDark,
            wordMeaning = { provider, source, done ->
                background({
                    kr.penlens.assist.WordLookup.parse(ModelApi.transformText(configFor(kr.penlens.provider.TaskModels.Task.TRANSLATE, provider),
                        kr.penlens.assist.WordLookup.prompt, source).joinToString("\n"))
                }) { result -> done(result.fold({ Result.success(it) }, { Result.failure(ApiProblem(apiStatus(it))) })) }
            })
        render()
        openChatAt?.takeIf { it.first == notebook.id }?.let { (_, turn) -> openChatAt = null; active?.openSession(turn) }
        recordPage?.takeIf { it.first == notebook.id }?.let { (_, slot) -> active?.showRecordPage(slot); recordPage = null }
    }

    private var photoFile: java.io.File? = null

    private fun artifactPicture(done: (Bitmap) -> Unit) {
        val items = runCatching { artifactStore.list() }.getOrDefault(emptyList()).filter { it.type == "web" }
        if (items.isEmpty()) { toast(this@MainActivity.getString(R.string.label_import_an_artifact_in_the_library_before_inserting)); return }
        PenDialog.Builder(this).setTitle(this@MainActivity.getString(R.string.label_choose_an_artifact_to_insert))
            .setItems(items.map { it.title }.toTypedArray()) { _, i -> renderArtifact(items[i], done) }
            .setNegativeButton(this@MainActivity.getString(R.string.c_cancel), null).show()
    }

    private fun renderArtifact(item: kr.penlens.artifact.Artifact, done: (Bitmap) -> Unit) {
        val root = window.decorView as? android.view.ViewGroup ?: return
        val width = 1400
        val holder = android.widget.FrameLayout(this).apply { translationX = -40_000f; importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS }
        var finished = false
        lateinit var web: android.webkit.WebView
        fun finish(picture: Bitmap?) {
            if (finished) return
            finished = true
            root.removeView(holder); web.destroy()
            if (picture == null) toast(this@MainActivity.getString(R.string.label_could_not_create_an_image_of_the_artifact)) else done(picture)
        }
        toast(this@MainActivity.getString(R.string.label_preparing_an_image_of_the_artifact_for_the))
        web = kr.penlens.artifact.ArtifactPreview.make(this, item, artifactStore.file(item), artifactStore.scriptsAllowed(item),
            onPageReady = { view ->
                view.postDelayed({
                    if (finished) return@postDelayed
                    val height = (view.contentHeight * resources.displayMetrics.density).toInt().coerceIn(400, 2400)
                    holder.layoutParams = android.widget.FrameLayout.LayoutParams(width, height)
                    view.layoutParams = android.widget.FrameLayout.LayoutParams(width, height)
                    view.postDelayed({
                        if (finished || view.width <= 0 || view.height <= 0) return@postDelayed finish(null)
                        val picture = runCatching {
                            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also {
                                it.eraseColor(android.graphics.Color.WHITE); view.draw(android.graphics.Canvas(it))
                            }
                        }.getOrNull()
                        finish(picture)
                    }, 500)
                }, 700)
            })
        holder.addView(web, android.widget.FrameLayout.LayoutParams(width, 1800))
        root.addView(holder, android.widget.FrameLayout.LayoutParams(width, 1800))
        root.postDelayed({ finish(null) }, 12_000)
    }

    @Suppress("DEPRECATION")
    private fun takePhoto() {
        val dir = java.io.File(filesDir, "documents/.camera").apply { mkdirs() }
        dir.listFiles().orEmpty().forEach { it.delete() }
        val file = java.io.File(dir, "photo-${System.currentTimeMillis()}.jpg")
        photoFile = file
        val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.note-files", file)
        val intent = Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE)
            .putExtra(android.provider.MediaStore.EXTRA_OUTPUT, uri)
            .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try { startActivityForResult(intent, TAKE_PHOTO) }
        catch (_: android.content.ActivityNotFoundException) { photoFile = null; toast(this@MainActivity.getString(R.string.camera_unavailable)) }
    }

    private fun paperTemplate(book: Notebook): kr.penlens.render.PaperTemplate =
        runCatching { notePaper.read(book) }.getOrDefault(kr.penlens.render.PaperTemplate.DEFAULT)

    private fun paperColor(book: Notebook): Int = runCatching { notePaper.color(book) }.getOrDefault(NotePaper.WHITE)

    private fun showNoteArtifacts(noteId: String, initial: Artifact? = null) {
        noteArtifacts?.close()
        noteArtifacts = NoteArtifactsPanel.show(this,artifactStore,noteId,
            export = ::launchArtifactExport,
            importFile = { picker(IMPORT_NOTE_ARTIFACT, "*/*") }, initial = initial,
            selectForNote = { item, image -> active?.attachVisual(item.title, image) },
            context = { item -> showSessions("artifact:${item.id}") },
            ask = { item, image -> askArtifact(item,image) },
            chat = ::artifactChat)
    }

    private fun closeEditor() {
        val closing = windowNote
        closing?.let { conversation.dropHeldTutorTurns(it) }
        openingNote = null
        afterMicrophone = null
        noteArtifacts?.close()
        noteArtifacts = null
        if (recordingOn) finishRecording()
        window.decorView.windowInsetsController?.hide(WindowInsets.Type.ime())
        active?.dispose()
        releaseAudio()
        active = null
        val fresh = freshNote?.takeIf { it.first == closing }
        freshNote = null
        if (fresh != null && !kr.penlens.storage.DocumentTextRevisions.current(fresh.first).pending && untouched(fresh.first, fresh.second)) discardEmpty(fresh.first)
        closing?.let { kr.penlens.sync.AutoSync.editorClosed(it) }
        if (documentWindow) {
            windows.filter { !it.documentWindow }.forEach { it.libraryChanged() }
            startActivity(Intent(this, MainActivity::class.java))
            finishAndRemoveTask()
        } else render()
    }

    private fun videoInput() {
        val input = EditText(this).apply {
            hint = this@MainActivity.getString(R.string.video_link_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
        }
        val dialog = PenDialog.Builder(this).setTitle(this@MainActivity.getString(R.string.library_video)).setView(input)
            .setNegativeButton(this@MainActivity.getString(R.string.c_cancel),null).setNeutralButton(this@MainActivity.getString(R.string.video_local_file)) { _,_ -> picker(LOCAL_VIDEO,"video/*") }
            .setPositiveButton(this@MainActivity.getString(R.string.c_open),null).create()
        dialog.show()
        dialog.getButton(PenDialog.BUTTON_POSITIVE).setOnClickListener {
            val clip = YouTubeClip.parse(input.text.toString())
            if (clip == null) input.error = this@MainActivity.getString(R.string.video_invalid_link)
            else { dialog.dismiss(); videoStudy(clip) }
        }
    }

    private fun localVideoStudy(uri: Uri) {
        val body=ui.stack().apply { ui.pad(this,10,8,10,6) }
        val player=android.widget.VideoView(this)
        val controller=android.widget.MediaController(this).apply { setAnchorView(player) }
        player.setMediaController(controller)
        player.setVideoURI(uri)
        player.setOnErrorListener { _,_,_ -> toast(this@MainActivity.getString(R.string.video_unplayable)); true }
        val scope="local-video:" + java.util.UUID.nameUUIDFromBytes(uri.toString().toByteArray()).toString()
        val dialog=PenDialog.Builder(this).setTitle(this@MainActivity.getString(R.string.video_local_study)).setWidth(880).setView(body).setNegativeButton(this@MainActivity.getString(R.string.c_close),null).create()
        ui.add(body,player,FILL,(resources.configuration.screenHeightDp*.43f).toInt().coerceAtLeast(190))
        ui.add(body,ui.button(this@MainActivity.getString(R.string.video_play_pause),style="outline") { if(player.isPlaying) player.pause() else player.start() },FILL,42)
        ui.add(body,ui.button(this@MainActivity.getString(R.string.video_ask_frame),AiMark.icon,"primary") {
            val ms=player.currentPosition
            player.pause()
            background({
                val retriever=android.media.MediaMetadataRetriever()
                try {
                    retriever.setDataSource(this,uri)
                    val w=retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()?.coerceAtLeast(1) ?: 1280
                    val h=retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()?.coerceAtLeast(1) ?: 720
                    val scale=minOf(1f,1440f/maxOf(w,h))
                    retriever.getScaledFrameAtTime(ms*1000L,android.media.MediaMetadataRetriever.OPTION_CLOSEST,
                        (w*scale).toInt().coerceAtLeast(1),(h*scale).toInt().coerceAtLeast(1))
                        ?: throw CodedIOException(ErrorCode.SYS_001, this@MainActivity.getString(R.string.video_frame_failed))
                } finally { retriever.release() }
            }) { result ->
                if (dialog.isShowing) result.fold({ askInContext(scope,"내 영상 장면 질문",it,
                    "이 영상의 ${(ms/60000)}분 ${(ms/1000)%60}초 장면에 대해 ", getString(R.string.video_frame_question)) },
                    { toast(it.shown(this@MainActivity) ?: this@MainActivity.getString(R.string.video_unreadable)) })
            }
        },FILL,45,top=4)
        ui.add(body,ui.button(getString(R.string.library_chats),style="outline") { showSessions(scope) },FILL,43,top=4)
        dialog.setOnDismissListener { controller.hide(); player.stopPlayback() }
        dialog.show()
    }

    private fun videoStudy(clip: YouTubeClip) {
        val body=ui.stack().apply { ui.pad(this,10,8,10,6) }
        val player=createYouTubePlayer(this,clip)
        videoView=player
        val playerHeight=(resources.configuration.screenHeightDp*.44f).toInt().coerceAtLeast(205)
        ui.add(body,player,FILL,playerHeight)
        val hint=ui.text(this@MainActivity.getString(R.string.video_no_image),13,Palette.muted)
        ui.add(body,hint,FILL,WRAP,top=6,bottom=6)
        val scope="video:${clip.id}"
        val bar=ui.row()
        fun atTime(run:(String)->Unit) {
            player.evaluateJavascript("typeof penlensTime==='function' ? penlensTime() : -1") { result ->
                if(isDestroyed || videoView !== player) return@evaluateJavascript
                val time=result.toIntOrNull()?.takeIf { it in 0..86400 } ?: clip.offset
                run("동영상 링크: ${clip.copy(offset=time).url}\n재생 위치: ${time/60}분 ${time%60}초\n질문: ")
            }
        }
        ui.add(bar,ui.button(this@MainActivity.getString(R.string.video_ask_at_time),style="primary") {
            atTime { askInContext(scope,"영상 시각 질문",null,it) }
        },0,42,1f,right=5)
        ui.add(bar,ui.button(this@MainActivity.getString(R.string.video_ask_image),style="outline") {
            atTime { seed -> framePrompt=scope to seed; picker(VIDEO_IMAGE,"image/*") }
        },0,42,1f)
        ui.add(body,bar,FILL,45)
        val dialog=PenDialog.Builder(this).setTitle(this@MainActivity.getString(R.string.video_youtube_study)).setWidth(880).setView(
            ScrollView(this).apply { addView(body) }
        ).setPositiveButton(this@MainActivity.getString(R.string.c_close),null).setNeutralButton(this@MainActivity.getString(R.string.library_chats)) { _,_ -> showSessions(scope) }
            .setNegativeButton(this@MainActivity.getString(R.string.video_open_youtube)) { _,_ ->
                try { startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(clip.url))) }
                catch (_: android.content.ActivityNotFoundException) { toast(this@MainActivity.getString(R.string.video_no_youtube)) }
            }.create()
        dialog.setOnDismissListener {
            if (videoView === player) {
                videoView=null
                player.stopLoading()
                (player.parent as? android.view.ViewGroup)?.removeView(player)
                player.destroy()
            }
        }
        dialog.show()
    }

    private fun launchNotebookExport(notebook: Notebook) {
        val actions = if (notebook.kind == Kind.PDF) arrayOf(this@MainActivity.getString(R.string.ui_saved_pdf_text), this@MainActivity.getString(R.string.ui_saved_pdf_plain)) else arrayOf(this@MainActivity.getString(R.string.ui_saved_pdf_ink))
        PenDialog.Builder(this).setTitle(this@MainActivity.getString(R.string.ui_export_pdf)).setItems(actions) { _, which ->
            exportNotebookId = notebook.id
            exportPdfAnnotated = which == 0
            createDocument(EXPORT_PDF, "application/pdf", exportName(notebook.name) + if (which == 0) "-필기.pdf" else "-원본.pdf")
        }.setNegativeButton(this@MainActivity.getString(R.string.c_cancel), null).show()
    }

    @Suppress("DEPRECATION")
    private fun createDocument(code: Int, mime: String, name: String) {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            type = mime
            addCategory(Intent.CATEGORY_OPENABLE)
            putExtra(Intent.EXTRA_TITLE, name)
        }
        try { startActivityForResult(intent, code) }
        catch (_: android.content.ActivityNotFoundException) { toast(this@MainActivity.getString(R.string.ui_could_not_open_the_file_picker)) }
    }

    private fun exportName(s: String): String =
        s.map { c -> if (c.isLetterOrDigit() || c in " _().-") c else '_' }.joinToString("")
            .trim().take(90).ifBlank { "Penbrim" }

    private fun exportToCache(book: Notebook, done: (Result<java.io.File>) -> Unit) {
        background({
            storage.flush()
            val dir = java.io.File(cacheDir, "exports").apply { mkdirs() }
            dir.listFiles().orEmpty().filter { System.currentTimeMillis() - it.lastModified() > 86_400_000L }.forEach { it.delete() }
            val file = java.io.File(dir, exportName(book.name) + ".pdf")
            val temp = java.io.File.createTempFile("pdf-", ".tmp", dir)
            try {
                temp.outputStream().use { out ->
                    PdfExport.annotated(book, storage.pdf(book.id), storage, out, pageManagement.order(book), notePaper.read(book),
                        notePaper.size(book), paperColor(book), { slot, width -> pictures(book.id, slot, width) }) { page -> typed.page(book.id, page) }
                }
                if (!temp.renameTo(file)) { temp.copyTo(file, overwrite = true) }
            } finally { temp.delete() }
            file
        }, done)
    }

    private fun printNote(book: Notebook) {
        exportToCache(book) { result ->
            result.onFailure { toast(it.shownKnown(this@MainActivity) ?: this@MainActivity.getString(R.string.ui_could_not_create_a_pdf_for_printing)) }
            result.onSuccess { file ->
                val manager = getSystemService(android.print.PrintManager::class.java) ?: return@onSuccess
                manager.print(book.name, object : android.print.PrintDocumentAdapter() {
                    override fun onLayout(old: android.print.PrintAttributes?, new: android.print.PrintAttributes?,
                                          cancel: android.os.CancellationSignal?, callback: LayoutResultCallback, extras: Bundle?) {
                        if (cancel?.isCanceled == true) { callback.onLayoutCancelled(); return }
                        callback.onLayoutFinished(android.print.PrintDocumentInfo.Builder(file.name)
                            .setContentType(android.print.PrintDocumentInfo.CONTENT_TYPE_DOCUMENT).build(), true)
                    }
                    override fun onWrite(pages: Array<out android.print.PageRange>?, destination: android.os.ParcelFileDescriptor,
                                         cancel: android.os.CancellationSignal?, callback: WriteResultCallback) {
                        try {
                            file.inputStream().use { input ->
                                java.io.FileOutputStream(destination.fileDescriptor).use { input.copyTo(it) }
                            }
                            callback.onWriteFinished(arrayOf(android.print.PageRange.ALL_PAGES))
                        } catch (e: Exception) { callback.onWriteFailed(e.shown(this@MainActivity)) }
                    }
                }, null)
            }
        }
    }

    private fun shareNote(book: Notebook) {
        exportToCache(book) { result ->
            result.onFailure { toast(it.shownKnown(this@MainActivity) ?: this@MainActivity.getString(R.string.ui_could_not_create_a_pdf_for_sharing)) }
            result.onSuccess { file ->
                val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.note-files", file)
                val send = Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM, uri)
                    .putExtra(Intent.EXTRA_SUBJECT, book.name).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                try { startActivity(Intent.createChooser(send, this@MainActivity.getString(R.string.label_share_pdf))) }
                catch (_: android.content.ActivityNotFoundException) { toast(this@MainActivity.getString(R.string.ui_no_app_is_available_for_sharing)) }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun writeNotebookExport(uri: Uri, id: String, annotation: Boolean) {
        val book = library.all().find { it.id == id } ?: return
        val wait = ProgressPenDialog(this).apply { setMessage(this@MainActivity.getString(R.string.export_in_progress)); setCancelable(false); show() }
        background({
            val temp = java.io.File.createTempFile("pdf-export-", ".pdf", cacheDir)
            try {
                temp.outputStream().use { out ->
                    if (annotation) PdfExport.annotated(book, storage.pdf(id), storage, out, pageManagement.order(book), notePaper.read(book),
                        notePaper.size(book), paperColor(book), { slot, width -> pictures(id, slot, width) }) { page -> typed.page(id, page) }
                    else storage.pdf(id).inputStream().use { it.copyTo(out) }
                }
                (contentResolver.openOutputStream(uri, "wt") ?: throw IOException()).use { out ->
                    temp.inputStream().use { it.copyTo(out) }
                }
            } finally { temp.delete() }
        }) { result ->
            wait.dismiss()
            toast(result.fold({ this@MainActivity.getString(R.string.ui_pdf_exported) }, { it.shownKnown(this@MainActivity) ?: this@MainActivity.getString(R.string.ui_could_not_export_the_pdf) }))
        }
    }

    private fun showNoteMedia(id: String) {
        background({
            val items = noteRecordings.list(id)
            Triple(items, noteRecordings.nextNumber(id), recordingsUi.linkedAttachments(items))
        }) { loaded ->
            val (items, next, linked) = loaded.getOrElse { Triple(emptyList(), 1, emptySet()) }
            val attachments = java.io.File(filesDir, "documents/$id-attachments").listFiles().orEmpty()
                .filter { it.name !in linked && isUserAttachment(it) }
                .sortedByDescending { it.lastModified() }
            val rows = recordingsUi.rows(id, items, next) + attachments.map { file ->
                (this@MainActivity.getString(R.string.label_attachment) + file.name.replaceFirst(Regex("^[0-9]{10,}-"), "")) to { openAttachment(file) }
            }
            if (rows.isEmpty()) { toast(this@MainActivity.getString(R.string.ui_no_saved_recordings_or_attachments)); return@background }
            PenDialog.Builder(this).setTitle(this@MainActivity.getString(R.string.ui_recordings_and_attachments)).setItems(rows.map { it.first }.toTypedArray()) { _, choice ->
                rows[choice].second()
            }.setNegativeButton(this@MainActivity.getString(R.string.c_close), null).show()
        }
    }

    private fun openAttachment(file: java.io.File, type: String? = null) {
        val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.note-files", file)
        val original = file.extension.equals("sdocx", ignoreCase = true)
        val mime = type ?: if (original) "application/sdoc" else
            android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "application/octet-stream"
        try {
            val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (original) startActivity(Intent.createChooser(view, this@MainActivity.getString(R.string.label_open_original_note)).putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS,
                arrayOf(android.content.ComponentName(this, MainActivity::class.java))))
            else startActivity(view)
        } catch (_: android.content.ActivityNotFoundException) { toast(this@MainActivity.getString(R.string.ui_no_app_is_available_to_open_this_file)) }
    }

    private val noteRecordings by lazy { kr.penlens.storage.NoteRecordings(this) }
    private val fileTranscriber by lazy { kr.penlens.assist.DeviceFileTranscriber(this) }
    private val macTranscription get() = cloud.macTranscription
    private var exportRecording: kr.penlens.storage.NoteRecordings.Item? = null

    private val recordingsUi by lazy {
        RecordingsUi(this, noteRecordings, fileTranscriber, macTranscription, object : RecordingsUi.Host {
            override fun recordingIn(noteId: String): Long? =
                (recorder.currentStream ?: recorder.currentFile)?.takeIf { it.parentFile?.name == noteId }?.nameWithoutExtension?.toLongOrNull()
            override fun stopRecording() { if (recordingOn) this@MainActivity.stopRecording() }
            override fun play(file: java.io.File) = playAudio(file)
            override fun release(file: java.io.File) { if (audioPlayback != null) releaseAudio() }
            override fun saveAs(item: kr.penlens.storage.NoteRecordings.Item) {
                exportRecording = item
                createDocument(EXPORT_RECORDING, "audio/mp4", noteRecordings.exportFileName(item))
            }
            override fun openAi(noteId: String, item: kr.penlens.storage.NoteRecordings.Item) {
                AudioTranscriptDialog.show(this@MainActivity, item.file, { credentials.secret("api.OPENAI") }) { _, text ->
                    background({ noteRecordings.saveTranscript(noteId, item, text, "openai") }) { saved ->
                        toast(if (saved.isSuccess) this@MainActivity.getString(R.string.ui_transcript_saved_to_the_note_find_it_in_the_recordings_list) else this@MainActivity.getString(R.string.ui_could_not_save_the_transcript))
                    }
                }
            }
            override fun lectureTranscript(file: java.io.File): Boolean { lecture.show(file); return true }
            override fun attachment(noteId: String, name: String) = java.io.File(storage.attachments(noteId), name)
            override fun <T> work(job: () -> T, done: (Result<T>) -> Unit) = background(job, done)
            override fun changed(noteId: String, now: Boolean) {
                if (now) kr.penlens.sync.AutoSync.syncNow("recordings") else kr.penlens.sync.AutoSync.changed(noteId)
            }
        })
    }

    private fun writeRecordingExport(uri: android.net.Uri, item: kr.penlens.storage.NoteRecordings.Item) {
        background({
            (contentResolver.openOutputStream(uri, "wt") ?: throw IOException()).use { out ->
                item.file.inputStream().use { it.copyTo(out) }
            }
        }) { result -> toast(if (result.isSuccess) this@MainActivity.getString(R.string.ui_recording_exported) else this@MainActivity.getString(R.string.ui_could_not_export_the_recording)) }
    }

    private fun playAudio(file: java.io.File) {
        if (recorder.since != null) { toast(this@MainActivity.getString(R.string.ui_finish_the_current_recording_first)); return }
        releaseAudio()
        val screen = active
        val own = screen?.takeIf { file.parentFile?.name == it.editor.notebook.id }
        var handle: TimedPlaybackDialog.Handle? = null
        handle = TimedPlaybackDialog.show(this, file, { slot -> screen?.displayNumber(slot) ?: slot + 1 },
            onPosition = { position, length ->
                if (active === own) {
                    val moment = kr.penlens.render.InkReplay.of(file.name, length)?.at(position)
                    replaying = moment
                    own?.replay(moment)
                }
            },
            onClosed = {
                if (audioPlayback === handle) audioPlayback = null
                replaying = null
                if (active === screen) screen?.clearRecordingAnchor()
            }) { anchor ->
            if (active === screen) screen?.followRecording(anchor)
        }
        audioPlayback = handle
    }

    private var replaying: kr.penlens.render.InkReplay? = null

    private fun replayTap(at: Long) {
        val moment = replaying ?: return
        audioPlayback?.seek(moment.positionFor(at))
    }

    private fun recordingClock(noteId: String): Long {
        val since = recorder.since ?: return 0L
        if (!recordingStarted) return 0L
        val start = (recorder.currentStream ?: recorder.currentFile)?.takeIf { it.parentFile?.name == noteId }
            ?.nameWithoutExtension?.toLongOrNull() ?: return 0L
        return start + (android.os.SystemClock.elapsedRealtime() - since).coerceAtLeast(0L)
    }

    private fun releaseAudio() {
        runCatching { audioPlayback?.close() }
        audioPlayback = null
        replaying = null
        active?.clearRecordingAnchor()
    }

    private var microphoneWatch: java.io.Closeable? = null
    private var microphoneSilenced = false

    private fun watchMicrophone() {
        microphoneWatch?.close()
        microphoneWatch = kr.penlens.audio.MicCapture.get(this).addSilenceListener { silenced ->
            if (microphoneWatch == null || microphoneSilenced == silenced) return@addSilenceListener
            microphoneSilenced = silenced
            if (silenced && visible) toast(this@MainActivity.getString(R.string.ui_no_audio_is_being_recorded_check_microphone_access_and_whether_an))
            active?.microphoneSilenced(silenced)
        }
    }

    private fun unwatchMicrophone() {
        microphoneWatch?.close()
        microphoneWatch = null
        if (microphoneSilenced) { microphoneSilenced = false; active?.microphoneSilenced(false) }
    }

    private var recording: kr.penlens.storage.LocalRecorder.StartRequest? = null
    private var recordingStarted = false
    private val recordingOn get() = recording != null || recorder.since != null

    private fun finishRecording(announce: Boolean = false): Boolean {
        val token = recording
        val started = recordingStarted || token == null
        recording = null; recordingStarted = false
        val timeline = recordingTimeline
        recordingTimeline = null
        unwatchMicrophone()
        val transcript = lecture.detach()
        if (token != null) RecordingService.stopSession(this, token.sessionId) else RecordingService.stop(this)
        val finished: (kr.penlens.storage.LocalRecorder.SessionResult) -> Unit = { result ->
            timeline?.finishDetailed(result.durationMillis, result.file != null)
            val saved = result.file?.let { file ->
                file.parentFile?.name?.let { note -> runCatching { noteRecordings.register(note, file) }.getOrNull() }
            }
            if (announce && started) runOnUiThread { if (!isDestroyed) toast(savedMessage(result, saved)) }
            transcript?.let { live -> runCatching { live.finish { live.close() }.get(60, java.util.concurrent.TimeUnit.SECONDS) } }
        }
        return token?.stopDetailed(finished) ?: recorder.stopDetailed(finished)
    }

    private fun savedMessage(result: kr.penlens.storage.LocalRecorder.SessionResult,
                             saved: kr.penlens.storage.NoteRecordings.Item?): String = when (result.outcome) {
        kr.penlens.storage.LocalRecorder.Outcome.COMPLETE ->
            this@MainActivity.getString(R.string.label_recording_saved_on_this_device) + (saved?.let { " (${it.name})." } ?: ".")
        kr.penlens.storage.LocalRecorder.Outcome.PARTIAL ->
            if (result.file != null) this@MainActivity.getString(R.string.label_could_not_finish_the_last_part_the_earlier) + (saved?.let { " (${it.name})." } ?: ".")
            else result.error?.shown(this@MainActivity) ?: this@MainActivity.getString(R.string.label_the_recording_is_taking_longer_to_finish_the)
        kr.penlens.storage.LocalRecorder.Outcome.FAILED -> this@MainActivity.getString(R.string.label_could_not_save_the_recording)
    }

    private fun toggleRecorder() {
        if (recordingOn) {
            stopRecording()
            return
        }
        if (windows.any { it !== this && it.recordingOn }) { toast(this@MainActivity.getString(R.string.ui_another_window_is_recording)); return }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(listOfNotNull(Manifest.permission.RECORD_AUDIO,
                Manifest.permission.POST_NOTIFICATIONS.takeIf { !notificationsAllowed() }).toTypedArray(), RECORD)
            return
        }
        val document = active?.editor?.notebook ?: return
        releaseAudio()
        var request: kr.penlens.storage.LocalRecorder.StartRequest? = null
        request = try {
            recorder.startAsync(document.id, onStarted = started@{ token ->
                if (recording !== token || isDestroyed) return@started
                recordingStarted = true
                if (freshNote?.first == document.id) freshNote = null
                val since = recorder.since
                val file = recorder.currentFile
                if (since != null && file != null) {
                    recordingTimeline = RecordingTimeline.begin(file, since).also {
                        it.mark(document.page, elapsedMillis = since)
                    }
                    recorder.currentStream?.let { lecture.started(it, file, since, recordingTimeline) }
                    val wallClockStart = System.currentTimeMillis() - (android.os.SystemClock.elapsedRealtime() - since)
                    RecordingService.onStopRequest = stopFromNotification
                    RecordingService.onStartFailed = recordingServiceFailed
                    RecordingService.onProtectionChanged = recordingProtection
                    RecordingService.startSession(this, document.name, wallClockStart, token.sessionId)
                    watchMicrophone()
                    askNotificationsOnce()
                }
                render()
            }, onFailure = failed@{ error ->
                val token = request
                if (token == null || recording !== token) return@failed
                if (recordingStarted) {
                    toast(this@MainActivity.getString(R.string.ui_recording_stopped_due_to_a_problem))
                    finishRecording(announce = true)
                } else {
                    recording = null
                    toast(error.shown(this@MainActivity) ?: this@MainActivity.getString(R.string.ui_could_not_start_recording))
                }
                render()
            })
        } catch (error: IllegalStateException) {
            toast(this@MainActivity.getString(R.string.ui_finishing_the_previous_recording_try_again_in_a_moment))
            return
        }
        recording = request
        recordingStarted = false
        render()
    }

    private fun stopRecording() {
        finishRecording(announce = true)
        render()
    }

    private val recordingServiceFailed: () -> Unit = {
        if (!visible && recordingOn) { finishRecording(); render() }
    }

    private val stopFromNotification: () -> Unit = { runOnUiThread { if (recordingOn) stopRecording() else RecordingService.stop(this) } }

    private val recordingProtection: (Boolean) -> Unit = { held ->
        runOnUiThread { if (!isDestroyed) listening.updateEligibility(visible, held) }
    }

    private fun notificationsAllowed() =
        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun askNotificationsOnce() {
        if (notificationsAllowed()) return
        val prefs = getSharedPreferences("penlens-recording", MODE_PRIVATE)
        if (prefs.getBoolean("asked-notifications", false)) return
        prefs.edit().putBoolean("asked-notifications", true).apply()
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFY)
    }

    private var pendingAttach: ((List<ChatAttachment>) -> Unit)? = null

    @Suppress("DEPRECATION")
    private fun pickAttachments(pictures: Boolean, deliver: (List<ChatAttachment>) -> Unit) {
        pendingAttach = deliver
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            if (pictures) type = "image/*"
            else {
                type = "*/*"
                putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/pdf", "text/*", "application/json"))
            }
        }, if (pictures) AI_PICTURES else AI_FILES)
    }

    @Suppress("DEPRECATION")
    private fun picker(code: Int, mime: String, multiple: Boolean = false) {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            type = mime
            addCategory(Intent.CATEGORY_OPENABLE)
            if (multiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }, code)
    }

    private fun folderFor(default: String) = selected.takeIf { it in library.folders() } ?: default

    private fun filename(uri: Uri): String = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "문서"
    } catch (_: SecurityException) { "문서" }

    private fun nameDialog(title: String, hint: String, initial: String = "", action: String = this@MainActivity.getString(R.string.label_add), submit: (String) -> Unit) {
        val input = EditText(this).apply {
            this.hint = hint; inputType = InputType.TYPE_CLASS_TEXT; isSingleLine = true
            setText(initial); selectAll()
        }
        val box = ui.stack().apply { ui.pad(this, 20, 6) }
        ui.add(box, input, FILL, WRAP)
        PenDialog.Builder(this).setTitle(title).setView(box)
            .setNegativeButton(this@MainActivity.getString(R.string.c_cancel), null)
            .setPositiveButton(action) { _, _ -> input.text.toString().trim().take(120).takeIf(String::isNotEmpty)?.let(submit) }
            .show()
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    companion object {
        private val windows = mutableSetOf<MainActivity>()
        private const val TURN_TEXT_SHOWN = 100_000
        private const val IMPORT = 11
        private const val ATTACH = 12
        private const val RECORD = 13
        private const val NOTIFY = 14
        private const val IMPORT_ARTIFACT = 14
        private const val EXPORT_PDF = 15
        private const val EXPORT_ARTIFACT = 16
        private const val VIDEO_IMAGE = 17
        private const val LOCAL_VIDEO = 18
        private const val PICK_IMAGE = 19
        private const val LOCAL_NET = 20
        private const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
        private const val ACTION_NEW_NOTE = "kr.penlens.action.NEW_NOTE"
        private const val TAKE_PHOTO = 20
        private const val DRIVE_AUTH = 21
        private const val DICTATE = 22
        private const val EXPORT_RECORDING = 23
        private const val PICK_PAGE_IMAGES = 24
        private const val PICK_PAGE_PDF = 25
        private const val IMPORT_NOTE_ARTIFACT = 27
        private const val EXPORT_CHAT = 28
        private const val IMPORT_FOLDER = 29
        private const val AI_PICTURES = 30
        private const val AI_FILES = 31
        private const val PICK_ONE = 32
        private val ARTIFACT_TYPES = setOf("text/html", "image/svg+xml", "application/zip", "application/x-zip-compressed")
        private const val IMPORT_SAMSUNG = 26
        private val SAMSUNG_TYPES = setOf("application/sdoc", "application/sdocx", "application/vnd.samsung.sdocx")
        private const val SCREEN_MODE = "mode"
        private const val NOTE_DARK = "note-dark"
        private const val AI_MARK_TOOLBAR = "ai-mark-toolbar"
        private const val COVER_WIDTH = 480
        private const val COVER_HEIGHT = 680
        @Volatile internal var testDrive: GoogleDriveTarget? = null
    }
}
