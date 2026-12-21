package kr.penlens.ui

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import kr.penlens.R
import kr.penlens.assist.LiveSpeech
import kr.penlens.error.ErrorLine

internal interface SpeechEngines {
    fun device(): LiveSpeech
    fun mac(): LiveSpeech? = null
    fun openAi(): LiveSpeech?
    fun availability(language: String, done: (LiveSpeech.Availability) -> Unit)
    fun download(language: String, done: (Boolean, String?) -> Unit)
}

internal class LiveListening(private val activity: Activity, private val engines: () -> SpeechEngines) {
    class Turn(val text: String, val start: Long, val end: Long)

    enum class Use { DICTATION, PLACE }

    private val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val uses = mutableSetOf<Use>()
    private var engine: LiveSpeech? = null
    private var session: Any? = null
    private data class Consumers(val draft: Long?, val recording: Any?)
    private data class Drain(val engine: LiveSpeech, val owners: List<Pair<Long, Consumers>>, var pending: String,
                             val settled: (() -> Unit)?)
    private val draining = mutableMapOf<Any, Drain>()
    private val requests = mutableMapOf<Use, Any>()
    private var choice = Any()
    private var choiceRequest = Any()
    private var disposed = false
    private var visible = true
    private var protectedRecording = false
    private var draft = 0L
    private var recordingId: Any = Any()
    private var consumers = Consumers(null, null)
    private var ownership = mutableListOf<Pair<Long, Consumers>>()
    private val closingDrafts = mutableSetOf<Long>()
    private val archives = mutableMapOf<Long, (List<Turn>) -> Unit>()
    private var archive: ((List<Turn>) -> Unit)? = null
    var held = false
        private set
    var onDraftDrained: ((Long) -> Unit)? = null
    private val completedDrafts = mutableMapOf<Long, MutableList<Turn>>()
    val draftId get() = draft
    val archiving get() = archives.isNotEmpty()
    var onDraftFinal: ((Long, Turn) -> Unit)? = null
    fun draftTurns(id: Long): List<Turn> = if (id == draft) turns.toList() else completedDrafts[id].orEmpty().toList()
    fun releaseDraft(id: Long) { if (id != draft) completedDrafts.remove(id) }
    fun recordingLifetime(id: Any = Any()) { requests.remove(Use.PLACE); recordingId = id }
    private fun eligible() = !disposed && !activity.isFinishing && !activity.isDestroyed && !paused && (visible || protectedRecording)
    private fun request(use: Use): () -> Boolean {
        val token = Any(); requests[use] = token
        val config = choice; val lang = language; val mode = paid; val mac = viaMac
        return { requests[use] === token && choice === config && language == lang && paid == mode && viaMac == mac && eligible() }
    }
    fun updateEligibility(activityVisible: Boolean, recordingProtected: Boolean) {
        visible = activityVisible; protectedRecording = recordingProtected
        if (!visible && !protectedRecording) pause() else resume()
    }
    fun dispose() { disposed = true; requests.clear(); choice = Any(); choiceRequest = Any(); uses.clear(); close() }
    fun compactKept() { val n = kept.coerceIn(0, turns.size); turns.subList(0, n).clear(); kept = 0 }

    private fun draftDrained(id: Long, force: Boolean = false) {
        if (id !in closingDrafts) return
        if (!force && ((engine != null && ownership.any { it.second.draft == id }) ||
            draining.values.any { it.owners.any { owner -> owner.second.draft == id } })) return
        closingDrafts.remove(id)
        fun prune(owners: List<Pair<Long, Consumers>>) = owners.map { (at, who) ->
            at to if (who.draft == id) who.copy(draft = null) else who
        }
        ownership = prune(ownership).toMutableList()
        draining.entries.toList().forEach { (token, drain) -> draining[token] = drain.copy(owners = prune(drain.owners)) }
        archives.remove(id)?.invoke(draftTurns(id))
        onDraftDrained?.invoke(id)
    }
    private var waitingFor: LiveSpeech? = null
    private var giveUp: Runnable? = null
    private var paused = false

    val language: String get() = prefs.getString(LANGUAGE, null) ?: KO

    val paid: Boolean get() = prefs.getBoolean(PAID, false)
    val viaMac: Boolean get() = prefs.getBoolean("mac", false)
    val paired: Boolean get() = engines().mac() != null

    fun choose(paid: Boolean, language: String = this.language, mac: Boolean = false, changed: () -> Unit = {}) {
        choiceRequest = Any()
        if (paid == this.paid && mac == viaMac && (paid || language == this.language)) {
            if (mac && engine != null) restart()
            return
        }
        choice = Any(); requests.clear()
        val config = choiceRequest
        val valid = { choiceRequest === config && eligible() }
        fun apply() {
            if (!valid()) return
            prefs.edit().putBoolean(PAID, paid).putBoolean("mac", mac).putString(LANGUAGE, language).apply()
            restart()
            changed()
        }
        if (mac) { apply(); return }
        if (paid) {
            if (engines().openAi() == null) { tell(activity.getString(R.string.speech_add_key)); return }
            if (!prefs.getBoolean(PAID_OK, false)) agreePaid(::apply, valid) else apply()
            return
        }
        if (uses.isEmpty()) { apply(); return }
        engines().availability(language) { available ->
            if (!valid()) return@availability
            when (available) {
                LiveSpeech.Availability.ON_DEVICE -> apply()
                LiveSpeech.Availability.DOWNLOADABLE -> offerDownload(language, ::apply, valid)
                LiveSpeech.Availability.ONLINE -> if (prefs.getBoolean(ONLINE_OK, false)) apply() else agreeOnline(::apply, valid)
                LiveSpeech.Availability.NONE -> tell(activity.getString(R.string.speech_unavailable))
            }
        }
    }

    var autoPlace: Boolean
        get() = prefs.getBoolean(AUTO_PLACE, true)
        set(value) { prefs.edit().putBoolean(AUTO_PLACE, value).apply() }

    val turns = mutableListOf<Turn>()
    var kept = 0
    var partial = ""
        private set
    var state = LiveSpeech.State.STOPPED
        private set
    var detail: String? = null
        private set

    var onChange: (() -> Unit)? = null
    var onTurn: ((Turn) -> Unit)? = null
    var onPlaceEnded: ((String?) -> Unit)? = null
    var hints: () -> List<String> = { emptyList() }

    fun running(use: Use) = use in uses
    val listening get() = engine?.running == true && state == LiveSpeech.State.LISTENING

    fun startDictation(save: ((List<Turn>) -> Unit)? = null) {
        if (Use.DICTATION in uses) return
        if (!eligible()) return
        val valid = request(Use.DICTATION)
        if (turns.isNotEmpty() && draft in closingDrafts) completedDrafts[draft] = turns.toMutableList()
        archive = save
        held = false
        draft++
        turns.clear(); kept = 0; partial = ""
        if (viaMac) { begin(Use.DICTATION); return }
        if (paid) {
            if (engines().openAi() != null) {
                if (!prefs.getBoolean(PAID_OK, false)) { agreePaid({ if (valid()) startDictation(save) }, valid); return }
                begin(Use.DICTATION); return
            }
            prefs.edit().putBoolean(PAID, false).apply()
            tell(activity.getString(R.string.speech_fallback))
        }
        val canBegin = if (paid) valid else request(Use.DICTATION)
        engines().availability(language) { available ->
            if (!canBegin()) return@availability
            when (available) {
                LiveSpeech.Availability.ON_DEVICE -> begin(Use.DICTATION)
                LiveSpeech.Availability.DOWNLOADABLE -> offerDownload(language, { if (canBegin()) begin(Use.DICTATION) }, canBegin)
                LiveSpeech.Availability.ONLINE ->
                    if (prefs.getBoolean(ONLINE_OK, false)) begin(Use.DICTATION) else agreeOnline({ if (canBegin()) begin(Use.DICTATION) }, canBegin)
                LiveSpeech.Availability.NONE -> tell(activity.getString(R.string.speech_unavailable_switch))
            }
        }
    }

    fun startPlace(started: (on: Boolean, askable: Boolean) -> Unit) {
        val valid = request(Use.PLACE)
        if (!valid()) { started(false, false); return }
        if (!autoPlace) { started(false, false); return }
        if (Use.PLACE in uses) { started(true, false); return }
        if (viaMac) {
            val active = running(Use.DICTATION)
            if (active) begin(Use.PLACE)
            started(active, !active)
            return
        }
        if (paid) { started(false, engines().openAi() != null); return }
        engines().availability(language) { available ->
            if (!valid()) return@availability
            val online = available == LiveSpeech.Availability.ONLINE
            val ok = available == LiveSpeech.Availability.ON_DEVICE || (online && prefs.getBoolean(ONLINE_OK, false))
            if (ok) begin(Use.PLACE)
            started(ok, !ok && (online || available == LiveSpeech.Availability.DOWNLOADABLE))
        }
    }

    fun askPlace(started: (Boolean) -> Unit) {
        val valid = request(Use.PLACE)
        if (!valid()) { started(false); return }
        if (viaMac) { begin(Use.PLACE); started(running(Use.PLACE)); return }
        if (paid) {
            if (engines().openAi() == null) { started(false); return }
            if (!prefs.getBoolean(PAID_OK, false)) { agreePaid({ if (valid()) { begin(Use.PLACE); started(true) } }, valid); return }
            begin(Use.PLACE); started(true); return
        }
        engines().availability(language) { available ->
            if (!valid()) return@availability
            when (available) {
                LiveSpeech.Availability.ON_DEVICE -> { begin(Use.PLACE); started(true) }
                LiveSpeech.Availability.DOWNLOADABLE -> offerDownload(language, { if (valid()) { begin(Use.PLACE); started(true) } }, valid)
                LiveSpeech.Availability.ONLINE ->
                    if (prefs.getBoolean(ONLINE_OK, false)) { begin(Use.PLACE); started(true) }
                    else agreeOnline({ if (valid()) { begin(Use.PLACE); started(true) } }, valid)
                LiveSpeech.Availability.NONE -> started(false)
            }
        }
    }

    fun toggleHold() {
        if (Use.DICTATION !in uses) return
        held = !held && state != LiveSpeech.State.FAILED
        if (Use.PLACE in uses && engine != null) {
            consumers = Consumers(if (held) null else draft, recordingId)
            ownership += android.os.SystemClock.elapsedRealtime() to consumers
            if (held) partial = ""
        } else if (held) {
            close()
            state = LiveSpeech.State.STOPPED
        } else open()
        onChange?.invoke()
    }

    fun stop(use: Use, discard: Boolean = false) {
        if (use == Use.DICTATION && (use in uses || use in requests)) {
            val ending = draft
            if (!discard) archive?.let { archives[ending] = it }
            archive = null
            held = false
            closingDrafts.add(ending)
            main.postDelayed({ draftDrained(ending, force = true) }, DRAIN_LIMIT)
        }
        requests.remove(use)
        choiceRequest = Any()
        if (use == Use.PLACE) recordingId = Any()
        if (!uses.remove(use)) return
        if (uses.isNotEmpty() && engine != null) {
            consumers = Consumers(if (!held && Use.DICTATION in uses) draft else null, if (Use.PLACE in uses) recordingId else null)
            ownership += android.os.SystemClock.elapsedRealtime() to consumers
        }
        if (uses.isEmpty()) { close(); paused = false; state = LiveSpeech.State.STOPPED; detail = null }
        if (use == Use.DICTATION) { partial = ""; draftDrained(draft) }
        onChange?.invoke()
    }

    fun pause() {
        requests.clear(); choice = Any(); choiceRequest = Any()
        if (paused) return
        paused = true
        close()
        partial = ""; state = LiveSpeech.State.STOPPED; detail = null
        onChange?.invoke()
    }

    fun resume() {
        if (!paused || disposed || (!visible && !protectedRecording)) return
        paused = false
        if (uses.isNotEmpty() && engine == null && waitingFor == null) open()
        onChange?.invoke()
    }

    fun unkept(): String {
        val fresh = turns.drop(kept).filter { it.text.isNotBlank() }
        if (fresh.isEmpty()) return ""
        val out = StringBuilder(fresh.first().text.trim())
        fresh.zipWithNext().forEach { (a, b) -> out.append(if (b.start - a.end > PARAGRAPH_GAP) "\n" else " ").append(b.text.trim()) }
        return out.toString()
    }

    fun span(): Pair<Long, Long>? {
        val fresh = turns.drop(kept).filter { it.text.isNotBlank() }
        return if (fresh.isEmpty()) null else fresh.first().start to fresh.last().end
    }

    private fun begin(use: Use) {
        if (!eligible()) return
        if (use == Use.DICTATION && engine != null && use !in uses) close()
        uses += use
        consumers = Consumers(if (!held && Use.DICTATION in uses) draft else null, if (Use.PLACE in uses) recordingId else null)
        if (engine != null) ownership += android.os.SystemClock.elapsedRealtime() to consumers
        if (engine == null && waitingFor == null) open()
        onChange?.invoke()
    }

    private fun restart() {
        if (uses.isEmpty()) return
        close()
        open()
    }

    fun finishSentence(insert: () -> Unit) {
        if (turns.size > kept || partial.isEmpty() || engine == null) { insert(); return }
        val id = draft
        close { if (id == draft && running(Use.DICTATION)) insert() }
        partial = ""
        open()
    }

    private fun close(settled: (() -> Unit)? = null) {
        giveUp?.let(main::removeCallbacks); giveUp = null; waitingFor = null
        val old = engine ?: return
        val token = session
        engine = null; session = null
        if (old.running && token != null) {
            draining[token] = Drain(old, ownership.toList(), partial, settled)
            main.postDelayed({ finishDrain(token) }, DRAIN_LIMIT)
        } else settled?.invoke()
        old.stop()
    }

    private fun finishDrain(token: Any): Drain? {
        val drain = draining.remove(token) ?: return null
        val id = drain.owners.lastOrNull()?.second?.draft
        if (id != null && drain.pending.isNotBlank()) {
            val now = android.os.SystemClock.elapsedRealtime()
            val fallback = Turn(activity.getString(R.string.speech_unconfirmed, drain.pending), now, now)
            if (id == draft) {
                turns += fallback
                if (held) partial = ""
                onChange?.invoke()
            } else completedDrafts.getOrPut(id) { mutableListOf() }.add(fallback)
        }
        drain.owners.mapNotNull { it.second.draft }.distinct().forEach { draftDrained(it) }
        drain.settled?.invoke()
        return drain
    }

    private fun listenerFor(owner: LiveSpeech, token: Any) = object : LiveSpeech.Listener {
        override fun partial(text: String) {
            if (token !== session || held || Use.DICTATION !in uses) return
            partial = text; onChange?.invoke()
        }

        override fun final(text: String, startMillis: Long, endMillis: Long, language: String?) {
            val owners = if (token === session) ownership else draining[token]?.owners ?: return
            val original = owners.lastOrNull { it.first <= startMillis }?.second ?: return
            val turn = Turn(text.trim(), startMillis, endMillis)
            if (token === session || held && original.draft == draft) partial = ""
            if (turn.text.isEmpty()) { onChange?.invoke(); return }
            original.draft?.let { id ->
                draining[token]?.pending = ""
                if (id == draft) { turns += turn; turns.sortBy { it.start } }
                else completedDrafts.getOrPut(id) { mutableListOf() }.apply { add(turn); sortBy { it.start } }
                onDraftFinal?.invoke(id, turn)
            }
            if (original.recording === recordingId && Use.PLACE in uses) onTurn?.invoke(turn)
            onChange?.invoke()
        }

        override fun state(state: LiveSpeech.State, detail: ErrorLine?) {
            val ended = state == LiveSpeech.State.STOPPED || state == LiveSpeech.State.UNAVAILABLE || state == LiveSpeech.State.FAILED
            if (token !== session) {
                val endedDrain = if (ended) finishDrain(token) else null
                if (endedDrain != null && waitingFor === owner) {
                    giveUp?.let(main::removeCallbacks); giveUp = null; waitingFor = null
                    main.post { if (uses.isNotEmpty() && engine == null && waitingFor == null && !paused) open() }
                }
                return
            }
            this@LiveListening.state = state
            val said = detail?.let { ErrorShown.line(activity, it) }
            this@LiveListening.detail = if (state == LiveSpeech.State.RECONNECTING) listOfNotNull(said, activity.getString(R.string.speech_reconnecting)).joinToString(" ") else said
            if (state == LiveSpeech.State.UNAVAILABLE || state == LiveSpeech.State.FAILED) {
                val wasDictating = Use.DICTATION in uses
                val wasPlacing = Use.PLACE in uses
                uses.clear(); engine = null; session = null
                if (wasDictating) {
                    if (partial.isNotBlank()) {
                        val now = android.os.SystemClock.elapsedRealtime()
                        turns += Turn(activity.getString(R.string.speech_unconfirmed, partial), now, now)
                        partial = ""
                    }
                    if (turns.isNotEmpty() || viaMac) uses += Use.DICTATION
                }
                if (wasDictating) tell(said ?: activity.getString(R.string.speech_stopped))
                if (wasPlacing) onPlaceEnded?.invoke(if (wasDictating) null else said)
            }
            onChange?.invoke()
        }
    }

    private fun open() {
        if (!eligible() || held && Use.PLACE !in uses) return
        val chosen = when { viaMac -> engines().mac(); paid -> engines().openAi(); else -> engines().device() }
        if (chosen == null) {
            uses.clear()
            tell(activity.getString(if (viaMac) R.string.speech_mac_unlink else R.string.speech_no_key))
            onChange?.invoke()
            return
        }
        if (paid && !prefs.getBoolean(PAID_OK, false)) { uses.clear(); tell(activity.getString(R.string.speech_consent_needed)); onChange?.invoke(); return }
        state = LiveSpeech.State.STARTING; detail = null
        if (draining.values.any { it.engine === chosen }) {
            waitingFor = chosen
            giveUp = Runnable {
                giveUp = null; waitingFor = null
                if (uses.isEmpty() || engine != null || paused) return@Runnable
                if (chosen.running) {
                    val wasPlacing = Use.PLACE in uses
                    uses.clear(); state = LiveSpeech.State.FAILED
                    tell(activity.getString(R.string.speech_restart_failed))
                    if (wasPlacing) onPlaceEnded?.invoke(null)
                    onChange?.invoke()
                } else { draining.entries.removeAll { it.value.engine === chosen }; open() }
            }.also { main.postDelayed(it, DRAIN_LIMIT) }
            onChange?.invoke()
            return
        }
        val token = Any()
        engine = chosen; session = token
        consumers = Consumers(if (!held && Use.DICTATION in uses) draft else null, if (Use.PLACE in uses) recordingId else null)
        ownership = mutableListOf(Long.MIN_VALUE to consumers)
        val languages = if (paid) listOf(language, if (language == KO) EN else KO) else listOf(language)
        runCatching { chosen.start(languages, listenerFor(chosen, token), hints()) }.onFailure {
            uses.clear(); engine = null; session = null
            tell(it.shown(activity) ?: activity.getString(R.string.speech_start_failed))
        }
    }

    fun pageChanged() { if (engine?.running == true) runCatching { engine?.hint(hints()) } }

    private fun offerDownload(language: String, then: () -> Unit, valid: () -> Boolean = { true }) {
        if (!valid()) return
        val name = activity.getString(if (language == KO) R.string.set_lang_ko else R.string.set_lang_en)
        confirm(activity.getString(R.string.speech_download_title, name),
            activity.getString(R.string.speech_download_details, name),
            activity.getString(R.string.ui_download), activity.getString(R.string.speech_online_instead), onCancel = { if (valid()) { if (prefs.getBoolean(ONLINE_OK, false)) then() else agreeOnline(then, valid) } }, valid = valid) {
            engines().download(language) { ok, why ->
                main.post {
                    if (!valid()) return@post
                    if (!ok) { tell(why ?: activity.getString(R.string.ui_could_not_download_the_model)); return@post }
                    engines().availability(language) { now ->
                        if (!valid()) return@availability
                        when {
                            now == LiveSpeech.Availability.ON_DEVICE -> then()
                            prefs.getBoolean(ONLINE_OK, false) -> {
                                tell(activity.getString(R.string.speech_downloading, name)); then()
                            }
                            else -> agreeOnline(then, valid)
                        }
                    }
                }
            }
        }
    }

    private fun agreeOnline(then: () -> Unit, valid: () -> Boolean = { true }) {
        confirm(activity.getString(R.string.speech_online),
            activity.getString(R.string.speech_online_details),
            activity.getString(R.string.speech_enable), activity.getString(R.string.c_cancel), valid = valid) {
            prefs.edit().putBoolean(ONLINE_OK, true).apply(); then()
        }
    }

    private fun agreePaid(then: () -> Unit, valid: () -> Boolean = { true }) {
        confirm(activity.getString(R.string.speech_openai_dictation),
            activity.getString(R.string.speech_openai_details),
            activity.getString(R.string.learning_agree_start), activity.getString(R.string.c_cancel), valid = valid) {
            prefs.edit().putBoolean(PAID_OK, true).apply(); then()
        }
    }

    private fun confirm(title: String, message: String, yes: String, no: String, onCancel: (() -> Unit)? = null, valid: () -> Boolean = { true }, onYes: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed || !valid()) return
        PenDialog.Builder(activity).setTitle(title).setMessage(message)
            .setNegativeButton(no) { _, _ -> if (valid()) onCancel?.invoke() }
            .setPositiveButton(yes) { _, _ -> if (valid()) onYes() }
            .create().show()
    }

    private fun tell(message: String) = Toast.makeText(activity, message, Toast.LENGTH_LONG).show()

    companion object {
        const val KO = "ko-KR"
        const val EN = "en-US"
        internal const val PREFS = "penlens-live-speech"
        private const val LANGUAGE = "language"
        private const val PAID = "paid"
        private const val AUTO_PLACE = "auto-place"
        internal const val ONLINE_OK = "online-ok"
        private const val PAID_OK = "paid-ok"
        private const val DRAIN_LIMIT = 13_000L
        private const val PARAGRAPH_GAP = 4_000L

        fun words(text: String, limit: Int = 50): List<String> {
            val counts = LinkedHashMap<String, Int>()
            Regex("[\\p{L}\\p{N}][\\p{L}\\p{N}\\-]+").findAll(text).forEach { m ->
                val w = m.value.trim('-')
                if (w.length >= 2 && w.any(Char::isLetter)) counts[w] = (counts[w] ?: 0) + 1
            }
            return counts.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.key.length.coerceAtMost(12) * 2 + it.value }
                .thenBy { it.key }).take(limit).map { it.key }
        }

    }
}
