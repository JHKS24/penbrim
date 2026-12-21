package kr.penlens.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.graphics.text.LineBreakConfig
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.SystemClock
import android.view.View
import android.widget.CheckBox
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import kr.penlens.R
import kr.penlens.assist.AdtsIndex
import kr.penlens.assist.SpeechTargets
import kr.penlens.assist.TranscriptionRequest
import kr.penlens.assist.TranscriptionTarget
import kr.penlens.assist.CatchUp
import kr.penlens.assist.LecturePlace
import kr.penlens.assist.LiveTranscript
import kr.penlens.assist.Piece
import kr.penlens.assist.RecordingTimeline
import kr.penlens.assist.TranscriptFile
import kr.penlens.storage.AacMuxer

internal class LectureButton(val ask: () -> Unit, val menu: (View) -> Unit, val live: () -> Boolean,
                             val place: () -> LecturePlace.Guess? = { null }, val follow: () -> Unit = {},
                             val listening: () -> Boolean = { false },
                             val api: () -> Boolean = { false }, val toggleApi: () -> Unit = {}, val destination: () -> String = { "OpenAI" })

internal class LectureCatchUp(
    private val activity: Activity,
    private val ui: Ui,
    private val targets: SpeechTargets,
    private val refresh: () -> Unit,
    private val listening: LiveListening? = null,
) : kr.penlens.memory.DerivedMemoryOwner {
    private val prefs = activity.getSharedPreferences("penlens-lecture", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val cuts = File(activity.cacheDir, "lecture")
    private var transcript: LiveTranscript? = null
    private var stream: File? = null
    private var recording: File? = null
    private var timeline: RecordingTimeline.Session? = null
    private var startedAt = 0L
    private var preparing = false
    private var screenOf: () -> EditorScreen? = { null }

    var place: LecturePlace.Guess? = null
        private set
    var onPlace: ((LecturePlace.Guess?) -> Unit)? = null
    private val pageLoader = kr.penlens.storage.DocumentPageLoader(activity)
    private var pageWatch: java.io.Closeable? = null
    private var watchedDocument: String? = null
    private var placing = false
    private var placeAgain: List<Piece>? = null
    private val placer = java.util.concurrent.Executors.newSingleThreadExecutor {
        Thread(it, "penlens-lecture-locate").apply { isDaemon = true }
    }
    private val heardLive = mutableListOf<Piece>()

    init {
        listening?.onTurn = { turn -> heard(turn) }
        listening?.onPlaceEnded = { why ->
            if (stream != null) {
                why?.let { tell(activity.getString(R.string.lecture_page_stopped, it)) }
                refresh()
            }
        }
    }

    val placeLive get() = listening?.running(LiveListening.Use.PLACE) == true

    private fun heard(turn: LiveListening.Turn) {
        if (stream == null) return
        val start = (turn.start - startedAt).coerceAtLeast(0L)
        heardLive += Piece(start, (turn.end - startedAt).coerceAtLeast(start), turn.text)
        val keepFrom = heardLive.last().endMillis - LIVE_KEEP_MILLIS
        heardLive.removeAll { it.endMillis < keepFrom }
        locate(heardLive.toList())
    }

    private val ticker = object : Runnable {
        override fun run() {
            val live = transcript ?: return
            live.tick()
            main.postDelayed(this, TICK_MILLIS)
        }
    }

    private var recordingTarget: TranscriptionTarget? = null
    private val target get() = targets.load()

    fun destinationChanged() {
        if (transcript == null || recordingTarget?.consentId == target?.consentId) return
        transcript?.setLive(false)
        apiOn = false
        sentSeconds = 0.0
        tell(activity.getString(R.string.speech_expired))
    }
    private val consented get() = target?.let {
        val approved = prefs.getString("approved-target", null)
        prefs.getBoolean(CONSENT, false) && (approved == it.consentId || approved == null && it.engine == "openai")
    } == true
    private var apiOn = false
    var autoStart: Boolean
        get() = prefs.getBoolean(AUTO_START, false)
        set(on) { prefs.edit().putBoolean(AUTO_START, on).apply() }
    private var sentSeconds = 0.0
    private val cutSeconds = java.util.concurrent.ConcurrentHashMap<String, Double>()

    val apiTranscribing get() = apiOn && stream != null

    val isLive get() = transcript?.isLive == true

    fun button(screen: () -> EditorScreen?): LectureButton {
        screenOf = screen
        return LectureButton({ screen()?.let(::ask) }, ::menu, { isLive }, { place }, ::follow, { placeLive },
            { apiTranscribing }, ::toggleApi, { target?.name ?: activity.getString(R.string.speech_none) })
    }

    fun started(stream: File, recording: File, since: Long, timeline: RecordingTimeline.Session?) {
        detach()?.close()
        listening?.recordingLifetime(Any())
        this.stream = stream; this.recording = recording; this.startedAt = since; this.timeline = timeline
        Thread({
            cuts.listFiles().orEmpty().filter { System.currentTimeMillis() - it.lastModified() > 86_400_000L }.forEach { it.delete() }
        }, "penlens-lecture-clean").apply { isDaemon = true }.start()
        sentSeconds = 0.0; cutSeconds.clear()
        apiOn = consented && autoStart && keyOk()
        if (apiOn) open()?.setLive(true)
        listening?.startPlace { on, askable ->
            if (this.stream !== stream) return@startPlace
            if (on) refresh()
            else if (askable) main.postDelayed({ if (this.stream === stream && !placeLive) screenOf()?.offerLecturePlace { follow() } }, 700)
        }
    }

    fun detach(): LiveTranscript? {
        main.removeCallbacks(ticker)
        val live = transcript
        recordingTarget = null
        transcript = null; stream = null; recording = null; timeline = null; preparing = false; apiOn = false
        place = null; onPlace?.invoke(null); pageWatch?.close(); pageWatch = null; watchedDocument = null
        placing = false; placeAgain = null
        listening?.stop(LiveListening.Use.PLACE); heardLive.clear()
        return live
    }

    private fun locate(pieces: List<Piece>) {
        val token = stream ?: return
        if (placing) { placeAgain = pieces; return }
        val end = pieces.lastOrNull()?.endMillis ?: return
        val heard = LecturePlace.recent(LiveTranscript.Snapshot(pieces, null, end, emptyList()))
        if (heard.isBlank()) return
        val screen = screenOf() ?: return
        placing = true
        val book = screen.editor.notebook
        if (watchedDocument != book.id) {
            pageWatch?.close(); watchedDocument = book.id
            pageWatch = kr.penlens.storage.DocumentTextRevisions.watch(book.id) {
                main.post {
                    if (stream !== token) return@post
                    place = null; onPlace?.invoke(null)
                    if (!placing) locate(if (heardLive.isNotEmpty()) heardLive.toList() else pieces)
                    else placeAgain = if (heardLive.isNotEmpty()) heardLive.toList() else pieces
                }
            }
        }
        pageLoader.load(book, token) { result ->
            if (stream !== token) return@load
            val snapshot = result.getOrNull()
            if (snapshot == null) {
                placing = false
                if (result.exceptionOrNull() !is kr.penlens.storage.DocumentTextSnapshots.Obsolete)
                    tell(result.exceptionOrNull()?.shown(activity) ?: activity.getString(R.string.lecture_page_text_error))
                placeAgain?.let { placeAgain = null; if (!kr.penlens.storage.DocumentTextRevisions.current(book.id).pending) locate(it) }
                return@load
            }
            placer.execute {
                val all = snapshot.pages.map { LecturePlace.Page(it.slot, it.number, it.text) }
                val ranked = runCatching { LecturePlace.rank(all, heard) }.getOrDefault(emptyList())
                val top = ranked.firstOrNull()
                val next = ranked.getOrNull(1)?.score ?: 0.0
                val guess = top?.takeIf { it.score >= PLACE_SCORE && it.score >= next * PLACE_LEAD }
                main.post {
                    if (stream !== token) return@post
                    placing = false
                    if (!pageLoader.current(snapshot, token) || screenOf()?.editor?.notebook?.id != snapshot.revision.document) {
                        place = null; onPlace?.invoke(null)
                        if (!kr.penlens.storage.DocumentTextRevisions.current(book.id).pending) locate(placeAgain ?: pieces)
                        placeAgain = null
                        return@post
                    }
                    val old = place
                    place = guess
                    if (guess?.page?.number != old?.page?.number || guess == null) onPlace?.invoke(guess)
                    placeAgain?.let { placeAgain = null; locate(it) }
                }
            }
        }
    }


    fun ask(screen: EditorScreen) {
        if (stream == null) { tell(activity.getString(R.string.lecture_while_recording)); return }
        if (!keyOk()) { tell(activity.getString(R.string.speech_reconnect)); return }
        if (!consented) { consent(screen) { ask(screen) }; return }
        if (preparing) { tell(activity.getString(R.string.lecture_preparing)); return }
        val requestRecording = stream ?: return
        val live = open() ?: return
        if (apiOn && !live.isLive) { live.setLive(true, fromNow = true); refresh() }
        val stroke = timeline?.lastStroke()
        val ink = stroke?.let { CatchUp.Ink(it.atMillis, "${screen.displayNumber(it.page)}쪽") }
        val inView = screen.slotInView()
        val from = CatchUp.from(ink, SystemClock.elapsedRealtime() - startedAt)
        screen.askAboutLecture(activity.getString(R.string.rec_missed)) { progress, ready ->
            preparing = true
            var pages: List<LecturePlace.Page>? = null
            var heard: Result<LiveTranscript.Snapshot>? = null
            var pageSnapshot: kr.penlens.storage.DocumentTextSnapshots.Snapshot? = null
            fun both() {
                val all = pages ?: return
                val result = heard ?: return
                Thread({
                    val prepared = result.map { snap ->
                        val ranked = LecturePlace.rank(all, LecturePlace.recent(snap))
                        val inkPage = stroke?.let { s -> all.firstOrNull { it.slot == s.page } }
                        val visible = all.firstOrNull { it.slot == inView }
                        NoteChatPanel.Prepared(CatchUp.question(ink, snap.endMillis), CatchUp.lecture(snap, ink),
                            if (all.none { it.text.isNotBlank() }) "" else LecturePlace.section(ranked, all.size, inkPage, visible),
                            LecturePlace.section(ranked, all.size, inkPage, visible, withText = false))
                    }
                    main.post {
                        ready(if (stream === requestRecording && pageSnapshot?.let { pageLoader.current(it, requestRecording) && screenOf()?.editor?.notebook?.id == it.revision.document } == true)
                            prepared else Result.failure(kr.penlens.storage.DocumentTextSnapshots.Obsolete()))
                    }
                }, "penlens-lecture-place").apply { isDaemon = true }.start()
            }
            pageLoader.load(screen.editor.notebook, requestRecording) { result ->
                val snapshot = result.getOrNull()
                if (snapshot == null) { preparing = false; ready(Result.failure(result.exceptionOrNull()!!)); return@load }
                pageSnapshot = snapshot
                pages = snapshot.pages.map { LecturePlace.Page(it.slot, it.number, it.text) }; both()
            }
            live.catchUp(from, { done, total ->
                main.post {
                    progress(if (total == 0) activity.getString(R.string.lecture_checking_audio)
                        else activity.resources.getQuantityString(R.plurals.lecture_transcribing_segments, total, done, total))
                }
            }) { result ->
                main.post {
                    if (transcript === live || transcript == null) preparing = false
                    result.getOrNull()?.takeIf { it.gaps.isNotEmpty() }?.let { tell(activity.getString(R.string.lecture_gaps) + (it.problem?.let { p -> " " + ErrorShown.stored(activity, p) } ?: "")) }
                    heard = result; both()
                }
            }
        }
    }

    fun follow() {
        if (stream == null) { tell(activity.getString(R.string.lecture_while_recording)); return }
        val live = listening
        if (live != null && !placeLive) {
            val token = stream
            live.askPlace { on ->
                if (stream !== token) return@askPlace
                if (on) {
                    tell(activity.getString(when { live.viaMac -> R.string.speech_mic_mac; live.paid -> R.string.lecture_find_paid; else -> R.string.lecture_find_free }))
                    refresh()
                } else if (!live.viaMac) followPaid()
            }
            return
        }
        followPaid()
    }

    private fun followPaid() {
        if (stream == null) return
        if (!keyOk()) { tell(activity.getString(R.string.speech_reconnect)); return }
        if (!consented) { consent(keep = true) { if (apiOn && stream != null) setApi(true) }; return }
        if (apiOn) { refresh(); return }
        val token = stream
        PenDialog.Builder(activity).setTitle(activity.getString(R.string.lec2_api_on_title))
            .setMessage(activity.getString(R.string.speech_ask_place, target?.destination))
            .setNegativeButton(activity.getString(R.string.c_cancel), null)
            .setPositiveButton(activity.getString(R.string.lec2_turn_on)) { _, _ -> if (stream === token) setApi(true) }
            .show()
    }

    fun menu(anchor: View) {
        ui.menuCard(anchor, listOf(listOf(
            MenuEntry(activity.getString(R.string.lecture_auto_page), R.drawable.ic_locate_fixed, checked = listening?.autoPlace == true,
                enabled = listening != null) { toggleAutoPlace() },
            MenuEntry(activity.getString(R.string.speech_destination, target?.destination ?: activity.getString(R.string.speech_none)), enabled = false) {},
            MenuEntry(activity.getString(R.string.lec2_api_this_recording), R.drawable.ic_mic, checked = apiTranscribing, enabled = stream != null) { toggleApi() },
            MenuEntry(activity.getString(R.string.lec2_api_autostart), checked = autoStart) {
                autoStart = !autoStart
                tell(activity.getString(if (autoStart) R.string.speech_auto_next else R.string.lec2_api_autostart_off))
            },
            MenuEntry(activity.getString(R.string.lec2_api_usage, minutes(sentSeconds), cost(sentSeconds)), enabled = false) {},
            MenuEntry(activity.getString(R.string.lec2_show_transcript), R.drawable.ic_file_text, enabled = recording != null) {
                recording?.let { show(it, activity.getString(R.string.lec2_transcript_so_far)) }
            },
        )))
    }

    fun show(recording: File, title: String = activity.getString(R.string.lecture_transcript)) {
        Thread({
            val pieces = TranscriptFile.read(TranscriptFile.of(recording))
            main.post { if (!activity.isFinishing && !activity.isDestroyed) show(title, pieces) }
        }, "penlens-lecture-read").apply { isDaemon = true }.start()
    }

    private fun toggleAutoPlace() {
        val live = listening ?: return
        live.autoPlace = !live.autoPlace
        if (!live.autoPlace) { live.stop(LiveListening.Use.PLACE); tell(activity.getString(R.string.lecture_manual_page)); refresh(); return }
        if (stream != null && !placeLive) live.askPlace { on -> if (on) refresh() }
        tell(activity.getString(R.string.lecture_auto_page_on))
    }

    fun toggleApi() {
        if (stream == null) { tell(activity.getString(R.string.lec2_api_only_while_recording)); return }
        if (apiOn) { setApi(false); return }
        if (!keyOk()) { tell(activity.getString(R.string.speech_reconnect)); return }
        if (!consented) { consent(keep = true) { if (apiOn && stream != null) setApi(true) }; return }
        setApi(true)
    }

    private fun setApi(on: Boolean) {
        if (stream == null) return
        apiOn = on
        if (on) open()?.setLive(true, fromNow = true) else transcript?.setLive(false)
        tell(if (on) activity.getString(R.string.speech_enabled, target?.destination) else activity.getString(R.string.speech_auto_off))
        refresh()
    }

    private fun minutes(seconds: Double) = if (seconds < 60) activity.getString(R.string.lec2_seconds, seconds.toInt()) else activity.getString(R.string.lec2_minutes, (seconds / 60).toInt())
    private fun cost(seconds: Double): String {
        val route = target ?: return activity.getString(R.string.speech_none)
        if (route.peer != null) return activity.getString(R.string.speech_no_charge)
        if (route.engine != "openai") return activity.getString(R.string.speech_provider_charge)
        return kr.penlens.provider.ApiPrices.audio(route.model, seconds)
            ?.let { activity.getString(R.string.lec2_about_cost, kr.penlens.provider.ApiPrices.dollars(it)) } ?: activity.getString(R.string.lec2_price_unknown)
    }

    private fun keyOk() = target?.ready == true

    private fun open(): LiveTranscript? {
        val source = stream ?: return null
        val target = recording ?: return null
        val route = this.target ?: return null
        if (recordingTarget?.consentId == route.consentId) transcript?.let { return it }
        recordingTarget = route
        val send: (File) -> String = { file ->
            val current = targets.load()
            if (current == null || !current.ready || current.consentId != route.consentId)
                throw kr.penlens.assist.AudioTranscription.Failure(activity.getString(R.string.speech_expired), 403)
            val seconds = cutSeconds[file.path] ?: 0.0
            TranscriptionRequest(current).transcribe(file, file.length(), allowSilence = true).also {
                cutSeconds.remove(file.path)
                main.post { if (stream === source && recordingTarget?.consentId == route.consentId) sentSeconds += seconds }
            }
        }
        val parallel = if (route.local) 1 else 3
        transcript?.let { it.changeDestination(parallel, send); return it }
        val made = LiveTranscript(AdtsIndex(source), TranscriptFile.of(target),
            parallel = parallel,
            onProblem = { why -> main.post {
                if (stream === source) {
                    if (apiOn && transcript?.isLive == false) { apiOn = false; refresh() }
                    tell(ErrorShown.stored(activity, why))
                }
            } },
            heard = { pieces -> main.post { if (stream === source && !placeLive) locate(pieces) } },
            cut = { index, from, to ->
                cuts.mkdirs()
                File.createTempFile("cut-", ".m4a", cuts).also {
                    AacMuxer.write(index, from, to, it)
                    if (index.sampleRate > 0) cutSeconds[it.path] = (to - from) * 1024.0 / index.sampleRate
                }
            },
            send = send)
        transcript = made
        main.removeCallbacks(ticker)
        main.postDelayed(ticker, TICK_MILLIS)
        return made
    }

    private fun consent(screen: EditorScreen? = null, keep: Boolean = false, agreed: () -> Unit) {
        val consentRecording = stream
        val chat = screen?.lectureConsent()
        val box = ui.stack().apply { ui.pad(this, 20, 4) }
        val route = target ?: return
        val summary = if (route.engine == "openai") activity.getString(R.string.lecture_consent_summary, route.model)
            else activity.getString(R.string.speech_lecture_consent, route.destination)
        ui.add(box, ui.text(summary, 14).apply { setLineSpacing(ui.dp(3).toFloat(), 1f); phrases() }, FILL, WRAP, bottom = 10)
        ui.add(box, ui.text(listOfNotNull(
            activity.getString(when (route.engine) {
                "openai" -> R.string.lecture_charges
                "mac" -> R.string.speech_mac_price
                else -> R.string.speech_remote_price
            }),
            if (route.engine == "openai") activity.getString(R.string.lecture_key_required) else null,
            if (route.address.startsWith("http:")) activity.getString(R.string.speech_local_http) else null,
            activity.getString(R.string.lecture_local_transcript),
        ).joinToString("\n") { "• $it" }, 14).apply { setLineSpacing(ui.dp(3).toFloat(), 1f); phrases() }, FILL, WRAP, bottom = 8)
        val keepBox = CheckBox(activity).apply { text = activity.getString(R.string.lec2_keep_transcribing); isChecked = keep }
        ui.add(box, keepBox, FILL, 44)
        ui.add(box, ui.text(activity.getString(R.string.lec2_keep_off_note), 12, Palette.muted)
            .apply { setLineSpacing(ui.dp(2).toFloat(), 1f); phrases() }, FILL, WRAP)
        if (chat != null) {
            val (label, parts) = chat
            ui.add(box, ui.text(activity.getString(R.string.lecture_shared_with, label), 14, Palette.ink, true), FILL, WRAP, top = 14, bottom = 4)
            ui.add(box, ui.text(parts.joinToString("\n") { "• $it" }, 14).apply { setLineSpacing(ui.dp(3).toFloat(), 1f); phrases() },
                FILL, WRAP, bottom = 4)
            ui.add(box, ui.text(activity.getString(R.string.lecture_ai_controls), 12, Palette.muted), FILL, WRAP)
        }
        PenDialog.Builder(activity).setTitle(activity.getString(R.string.lecture_catch_up)).setWidth(PenDialog.ROOMY)
            .setView(ScrollView(activity).apply { addView(box) })
            .setNegativeButton(activity.getString(R.string.c_cancel), null)
            .setPositiveButton(activity.getString(R.string.learning_agree_start)) { _, _ ->
                if (consentRecording == null || stream !== consentRecording) return@setPositiveButton
                prefs.edit().putBoolean(CONSENT, true).putString("approved-target", route.consentId).apply()
                apiOn = keepBox.isChecked
                if (chat != null) screen?.agreeLectureConsent()
                agreed()
            }.show()
    }

    private fun show(title: String, pieces: List<Piece>) {
        val text = TranscriptFile.text(pieces)
        if (text.isBlank()) { tell(activity.getString(R.string.lecture_empty)); return }
        val inset = ui.dp(20)
        val body = TextView(activity).apply {
            this.text = text; textSize = 15f; setTextColor(Palette.ink)
            setLineSpacing(ui.dp(3).toFloat(), 1f)
            setTextIsSelectable(true)
            phrases()
            setPadding(inset, ui.dp(4), inset, inset)
        }
        val dialog = PenDialog.Builder(activity).setTitle(title).setWidth(PenDialog.ROOMY)
            .setView(ScrollView(activity).apply { addView(body) })
            .setNegativeButton(activity.getString(R.string.c_close), null).setPositiveButton(activity.getString(R.string.tool_copy), null).create()
        dialog.show()
        dialog.getButton(PenDialog.BUTTON_POSITIVE).setOnClickListener {
            val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val clip = ClipData.newPlainText(activity.getString(R.string.lecture_clip_label), text).apply {
                description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
            }
            tell(if (clipboard != null && runCatching { clipboard.setPrimaryClip(clip) }.isSuccess) activity.getString(R.string.ui_transcript_copied)
                else activity.getString(R.string.lecture_copy_error))
        }
    }

    private fun TextView.phrases() { lineBreakWordStyle = LineBreakConfig.LINE_BREAK_WORD_STYLE_PHRASE }

    override fun trimDerived(level: Int, pins: kr.penlens.memory.MemoryPins) = pageLoader.trimDerived(level, pins)
    override fun resumeDerived() = pageLoader.resumeDerived()
    fun dispose() { detach()?.close(); pageLoader.close(); placer.shutdownNow() }

    private fun tell(message: String) = Toast.makeText(activity, message, Toast.LENGTH_LONG).show()

    companion object {
        private const val CONSENT = "consent"
        private const val AUTO_START = "api-auto-start"
        private const val TICK_MILLIS = 5_000L
        private const val LIVE_KEEP_MILLIS = 10 * 60_000L
        private const val PLACE_SCORE = .08
        private const val PLACE_LEAD = 1.2
    }
}
