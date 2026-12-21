package kr.penlens.assist

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.Locale
import java.util.TreeMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import kr.penlens.error.ErrorCode
import kr.penlens.error.checkCoded
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorText
import kr.penlens.error.line

internal data class Piece(val startMillis: Long, val endMillis: Long, val text: String)

internal object TranscriptFile {
    private const val MAX_BYTES = 4_000_000L
    private const val MAX_PIECES = 20_000
    private const val MAX_TEXT = 20_000
    private const val SHARD_BYTES = 192 * 1024
    internal data class Ref(val start: Long, val end: Long, val name: String, val tail: Boolean = false)
    fun of(recording: File) = File(recording.absoluteFile.parentFile, recording.name + ".transcript.json")
    private fun shards(file: File) = File(file.parentFile, file.name + ".pieces")
    private fun valid(p: Piece) = p.startMillis >= 0 && p.endMillis > p.startMillis && p.text.length <= MAX_TEXT
    private fun bounded(file: File, cap: Int): String {
        check(file.isFile && file.length() in 1..cap.toLong())
        val bytes = file.inputStream().use { it.readNBytes(cap + 1) }
        check(bytes.size <= cap)
        return bytes.toString(Charsets.UTF_8)
    }
    private fun decode(a: JSONArray) = Piece(a.getLong(0), a.getLong(1), a.getString(2)).also { check(valid(it)) }
    private fun encoded(p: Piece) = JSONArray().put(p.startMillis).put(p.endMillis).put(p.text).toString().toByteArray(Charsets.UTF_8)
    private fun v1(json: JSONObject): List<Piece> {
        check(json.getInt("version") == 1)
        val values = json.getJSONArray("pieces"); check(values.length() <= MAX_PIECES)
        return List(values.length()) { decode(values.getJSONArray(it)) }.sortedBy { it.startMillis }
    }
    @Synchronized fun read(file: File): List<Piece> = runCatching {
        if (!file.exists()) return emptyList()
        val json = JSONObject(bounded(file, MAX_BYTES.toInt()))
        if (json.getInt("version") == 1) v1(json) else refs(file).map { load(file, it) }
    }.getOrDefault(emptyList())

    @Synchronized fun refs(file: File): List<Ref> = metadata(file, true)
    private fun metadata(file: File, validate: Boolean): List<Ref> {
        if (!file.exists()) return emptyList()
        val json = JSONObject(bounded(file, MAX_BYTES.toInt()))
        if (json.getInt("version") == 1) {
            write(file, v1(json))
            return refs(file)
        }
        check(json.getInt("version") == 2)
        val values = json.getJSONArray("pieces"); check(values.length() <= MAX_PIECES)
        val result = List(values.length()) {
            val a = values.getJSONArray(it)
            Ref(a.getLong(0), a.getLong(1), a.getString(2), a.optBoolean(3, false)).also { r ->
                check(r.start >= 0 && r.end > r.start && r.name.matches(Regex("[a-f0-9-]{36}[.]json")))
            }
        }
        check(result.map { it.start }.distinct().size == result.size)
        if (validate) result.forEach { load(file, it) }
        return result.sortedBy { it.start }
    }
    fun load(file: File, ref: Ref): Piece = decode(JSONArray(bounded(File(shards(file), ref.name), SHARD_BYTES))).also {
        check(it.startMillis == ref.start && it.endMillis == ref.end)
    }
    private fun shard(file: File, piece: Piece, tail: Boolean, publish: (File, ByteArray) -> Unit = ::atomic): Ref {
        checkCoded(valid(piece), ErrorCode.TRN_505)
        val bytes = encoded(piece); check(bytes.size <= SHARD_BYTES)
        val folder = shards(file); check(folder.isDirectory || folder.mkdirs())
        val ref = Ref(piece.startMillis, piece.endMillis, java.util.UUID.randomUUID().toString() + ".json", tail)
        publish(File(folder, ref.name), bytes)
        check(load(file, ref) == piece)
        return ref
    }
    private fun manifest(file: File, refs: List<Ref>, publish: (File, ByteArray) -> Unit = ::atomic) {
        check(refs.size <= MAX_PIECES && refs.map { it.start }.distinct().size == refs.size)
        val bytes = JSONObject().put("version", 2).put("pieces", JSONArray().apply {
            refs.sortedBy { it.start }.forEach { put(JSONArray().put(it.start).put(it.end).put(it.name).put(it.tail)) }
        }).toString().toByteArray(Charsets.UTF_8)
        check(bytes.size <= MAX_BYTES)
        publish(file, bytes)
        val reachable = refs.mapTo(HashSet()) { it.name }
        shards(file).listFiles().orEmpty().filter { it.name.matches(Regex("[a-f0-9-]{36}[.]json")) && it.name !in reachable }.forEach { it.delete() }
    }
    @Synchronized fun append(file: File, previous: List<Ref>, piece: Piece, tail: Boolean = false): List<Ref> {
        val current = if (file.exists()) metadata(file, false) else {
            checkCoded(previous.isEmpty(), ErrorCode.TRN_506); emptyList()
        }
        current.filter { it !in previous }.forEach { load(file, it) }
        val ref = shard(file, piece, tail)
        val next = (current.filter { it.start != ref.start } + ref).sortedBy { it.start }
        manifest(file, next)
        return next
    }
    @Synchronized fun write(file: File, pieces: List<Piece>, publish: (File, ByteArray) -> Unit = ::atomic) {
        check(pieces.size <= MAX_PIECES)
        val refs = pieces.sortedBy { it.startMillis }.map { shard(file, it, false, publish) }
        manifest(file, refs, publish)
    }
    private fun atomic(file: File, bytes: ByteArray) {
        val temp = File.createTempFile(".transcript-", ".tmp", file.absoluteFile.parentFile)
        try {
            temp.outputStream().use { it.write(bytes); it.fd.sync() }
            Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { temp.delete() }
    }

    fun text(pieces: List<Piece>) = pieces.filter { it.text.isNotBlank() }
        .joinToString("\n\n") { "[${CatchUp.clock(it.startMillis)}] ${it.text.trim()}" }
}

internal class LiveTranscript(
    private val index: AdtsIndex,
    private val store: File,
    private val cut: (AdtsIndex, Int, Int) -> File,
    private var send: (File) -> String,
    private val chunkMillis: Long = CHUNK_MILLIS,
    parallel: Int = 3,
    private val retryMillis: Long = RETRY_MILLIS,
    private val heard: (List<Piece>) -> Unit = {},
    private val persist: (File, List<TranscriptFile.Ref>, Piece, Boolean) -> List<TranscriptFile.Ref> = TranscriptFile::append,
    private val onProblem: (String) -> Unit = {},
) {
    class Snapshot(val pieces: List<Piece>, val tail: Piece?, val endMillis: Long, val gaps: List<Piece>, val problem: String? = null)

    private inner class Job(val chunk: Int, val from: Int, val to: Int, var file: File? = null) {
        val sender = send
    }
    private class Waiter(val outstanding: MutableSet<Int>, val total: Int, val failed: MutableList<Piece>,
                         val progress: (Int, Int) -> Unit, val ready: (Result<Snapshot>) -> Unit, val endFrame: Int) {
        var tail: Piece? = null
    }

    private val control: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { Thread(it, "penlens-lecture").apply { isDaemon = true } }
    private val network: ExecutorService = Executors.newFixedThreadPool(parallel) { Thread(it, "penlens-lecture-send").apply { isDaemon = true } }
    private val done = TreeMap<Int, TranscriptFile.Ref>()
    private var durable = emptyList<TranscriptFile.Ref>()
    private val undurable = linkedMapOf<Job, Piece>()
    private var storageProblem: String? = null
    private var persistenceRetry = false
    private fun materialized() = done.values.map { TranscriptFile.load(store, it) }
    private fun recent() = done.values.toList().takeLast(20).map { TranscriptFile.load(store, it) }
    private val queue = ArrayDeque<Job>()
    private val running = HashMap<Int, Job>()
    private val delayed = HashMap<Int, Job>()
    private val attempts = HashMap<Int, Int>()
    private val gaveUp = HashSet<Int>()
    private val waiters = mutableListOf<Waiter>()
    private var limit = parallel
    private var frames = 1
    private var live = false
    private var liveFrom = 0
    private var finished = false
    private var closed = false
    private var blocked: String? = null
    private var lastError: String? = null
    private var idle: (() -> Unit)? = null

    init {
        post {
            refresh()
            runCatching {
                durable = TranscriptFile.refs(store)
                durable.filter { !it.tail }.forEach { done[chunkOf(it.start)] = it }
                if (done.isNotEmpty()) heard(recent())
                pendingLocal.remove(store.canonicalPath).orEmpty().forEach { saved ->
                    undurable[Job(saved.chunk, saved.from, saved.to, saved.file)] = saved.piece
                }
                retryPersistence()
            }.onFailure { storageProblem = "저장한 전사를 읽지 못했어요."; onProblem(storageProblem!!) }
        }
    }

    @Volatile var isLive = false
        private set

    fun pieces(): List<Piece> =
        runCatching { control.submit<List<Piece>> { materialized() }.get(5, TimeUnit.SECONDS) }.getOrDefault(emptyList())

    fun changeDestination(parallel: Int, next: (File) -> String) = post {
        pauseUploads()
        send = next
        limit = parallel
        blocked = null
    }

    fun setLive(on: Boolean, fromNow: Boolean = false) {
        isLive = on
        post {
            if (on && !live && (fromNow || liveFrom < 0)) { refresh(); liveFrom = index.count }
            live = on
            if (on) blocked = null
            else pauseUploads()
            pump()
        }
    }

    private fun pauseUploads() {
        isLive = false
        live = false
        liveFrom = -1
        val wanted = waiters.flatMapTo(HashSet()) { it.outstanding }
        queue.filter { it.chunk !in wanted }.forEach { it.file?.delete(); queue.remove(it) }
        delayed.entries.removeAll { (chunk, job) ->
            if (chunk in wanted) false else { job.file?.delete(); true }
        }
    }

    fun tick() = post { retryPersistence(); refresh(); pump() }

    fun retryStorage() = post {
        if (undurable.isEmpty()) {
            runCatching {
                durable = TranscriptFile.refs(store)
                done.clear(); durable.filter { !it.tail }.forEach { done[chunkOf(it.start)] = it }
                storageProblem = null
            }.onFailure { storageProblem = "저장한 전사를 읽지 못했어요." }
        }
        retryPersistence(); pump()
    }

    fun catchUp(fromMillis: Long, progress: (done: Int, total: Int) -> Unit, ready: (Result<Snapshot>) -> Unit) = post {
        blocked = null
        refresh()
        val complete = complete()
        val first = chunkOf(fromMillis).coerceAtMost(complete)
        val failed = mutableListOf<Piece>()
        val needed = (first until complete).filter { k ->
            when {
                k in done -> false
                k in gaveUp && finished -> { failed += pieceOf(k); false }
                k in gaveUp -> { gaveUp.remove(k); attempts.remove(k); true }
                else -> true
            }
        }
        val front = needed.filter { it !in running && undurable.keys.none { job -> job.chunk == it } }.map { k ->
            undurable.keys.firstOrNull { it.chunk == k } ?: delayed.remove(k) ?: queue.firstOrNull { it.chunk == k }?.also { queue.remove(it) } ?: job(k)
        }
        front.asReversed().forEach { queue.addFirst(it) }
        val outstanding = needed.toMutableSet()
        val tailFrom = complete * frames
        if (TAIL in running) outstanding += TAIL
        else if (!finished && index.millisAt(index.count) - index.millisAt(tailFrom) >= MIN_SOUND_MILLIS) {
            queue.removeAll { it.chunk == TAIL }
            queue.addFirst(Job(TAIL, tailFrom, index.count))
            outstanding += TAIL
        }
        val waiter = Waiter(outstanding, outstanding.size, failed, progress, ready, index.count)
        waiters += waiter
        if (outstanding.isEmpty()) settle(waiter) else runCatching { progress(0, waiter.total) }
        pump()
    }

    fun finish(whenIdle: () -> Unit): Future<*> = control.submit {
        if (closed) { whenIdle(); return@submit }
        refresh()
        finished = true
        idle = whenIdle
        val last = complete() - 1
        if (TAIL !in running) {
            queue.removeAll { it.chunk == TAIL }
            waiters.forEach { w -> if (w.outstanding.remove(TAIL) && last >= 0 && last !in done) w.outstanding += last }
        }
        val wanted = waiters.flatMapTo(HashSet()) { it.outstanding }
        for (k in 0 until complete()) if ((live && k >= liveFrom / frames || k in wanted) && k !in done && k !in gaveUp && k !in running && undurable.keys.none { it.chunk == k } && k !in delayed &&
            queue.none { it.chunk == k }) queue.addLast(job(k, if (k in wanted) 0 else liveFrom))
        for (job in (queue + delayed.values).toList()) if (materialize(job) == null) {
            queue.remove(job); delayed.remove(job.chunk)
            finishJob(job, Result.failure(CodedIOException(CUT_FAILED)))
        }
        waiters.toList().forEach { if (it.outstanding.isEmpty()) settle(it) }
        pump()
    }

    fun close() = post {
        retryPersistence()
        if (undurable.isNotEmpty()) pendingLocal[store.canonicalPath] = undurable.map { (job, piece) ->
            PendingResult(job.chunk, job.from, job.to, job.file, piece)
        }
        if (undurable.isNotEmpty() || running.isNotEmpty()) onProblem(storageProblem ?: "아직 저장하지 못한 전사 구간이 있어요.")
        closed = true
        (queue + delayed.values).forEach { it.file?.delete() }
        queue.clear(); delayed.clear()
        waiters.toList().forEach { w ->
            undurable.filter { it.key.chunk in w.outstanding }.values.forEach { w.failed += it.copy(text = "") }
            settle(w)
        }
        network.shutdown()
        if (running.isEmpty()) control.shutdown()
    }

    private fun post(action: () -> Unit) {
        runCatching { control.execute { if (!closed) action() } }
    }

    private fun refresh() {
        index.refresh()
        if (index.sampleRate > 0) frames = index.framesFor(chunkMillis)
    }

    private fun complete(): Int = if (index.count == 0) 0 else if (finished) (index.count + frames - 1) / frames else index.count / frames

    private fun chunkOf(millis: Long): Int =
        if (index.sampleRate <= 0) (millis.coerceAtLeast(0) / chunkMillis).toInt()
        else (Math.round(millis.coerceAtLeast(0) * index.sampleRate / (AdtsIndex.SAMPLES * 1000.0)) / frames).toInt()

    private fun job(k: Int, first: Int = 0) = Job(k, maxOf(k * frames, first), minOf((k + 1) * frames, index.count))

    private fun pieceOf(k: Int) = Piece(index.millisAt(k * frames), index.millisAt(minOf((k + 1) * frames, index.count)), "")

    private fun materialize(job: Job): File? {
        job.file?.let { if (it.isFile) return it }
        return runCatching { cut(index, job.from, job.to) }.getOrNull().also { job.file = it }
    }

    private fun pump() {
        if (closed) return
        if (storageProblem != null || undurable.isNotEmpty()) return
        if (pendingLocal.isNotEmpty()) {
            storageProblem = "앞 녹음의 전사를 아직 저장하지 못했어요. 저장 공간을 확인해 주세요."
            runCatching { onProblem(storageProblem!!) }
            return
        }
        if (live && blocked == null) {
            for (k in liveFrom / frames until complete()) {
                if (k in done || k in gaveUp || k in running || undurable.keys.any { it.chunk == k } || k in delayed || queue.any { it.chunk == k }) continue
                queue.addLast(job(k, liveFrom))
            }
        }
        while (running.size < limit && queue.isNotEmpty() && storageProblem == null && undurable.isEmpty()) {
            val job = queue.removeFirst()
            if (job.chunk != TAIL && job.chunk in done) { job.file?.delete(); continue }
            if (index.millisAt(job.to) - index.millisAt(job.from) < MIN_SOUND_MILLIS) {
                finishJob(job, Result.success(""))
                continue
            }
            val file = materialize(job)
            if (file == null) { finishJob(job, Result.failure(CodedIOException(CUT_FAILED))); continue }
            running[job.chunk] = job
            network.execute {
                val result = runCatching { job.sender(file) }
                runCatching { control.execute {
                    running.remove(job.chunk)
                    if (closed) {
                        result.getOrNull()?.let { text ->
                            val p = Piece(index.millisAt(job.from), index.millisAt(job.to), text.trim())
                            runCatching { durable = persist(store, durable, p, job.chunk == TAIL); file.delete() }
                                .onFailure {
                                    pendingLocal.compute(store.canonicalPath) { _, old -> old.orEmpty() + PendingResult(job.chunk,job.from,job.to,job.file,p) }
                                    onProblem("전사를 저장하지 못했어요. 녹음 구간은 기기에 남겨 두었어요.")
                                }
                        }
                    } else { finishJob(job, result); pump() }
                    if (closed && running.isEmpty()) control.shutdown()
                } }
            }
        }
        if (finished && queue.isEmpty() && running.isEmpty() && delayed.isEmpty() && undurable.isEmpty() && storageProblem == null) idle?.let { idle = null; it() }
    }

    private fun finishJob(job: Job, result: Result<String>) {
        val start = index.millisAt(job.from)
        val piece = Piece(start, index.millisAt(job.to).coerceAtLeast(start + 1), result.getOrNull()?.trim().orEmpty())
        val failure = result.exceptionOrNull()
        if (failure == null) {
            undurable[job] = piece
            saveLocal(job, piece)
            return
        } else {
            if (job.sender !== send) {
                job.file?.delete()
                resolved(job, piece, failure)
                return
            }
            lastError = failure.message
            val refused = failure is AudioTranscription.Failure && failure.status in REFUSED
            if (refused && blocked == null) {
                blocked = failure.message
                pauseUploads()
                onProblem(failure.message.orEmpty())
            }
            if (job.chunk == TAIL) job.file?.delete()
            else if (refused || !live && !finished || job.from < liveFrom) {
                if (finished) gaveUp += job.chunk
                job.file?.delete(); job.file = null
            } else {
                val tries = (attempts[job.chunk] ?: 0) + 1
                attempts[job.chunk] = tries
                if (tries >= MAX_ATTEMPTS || finished && job.file == null) { gaveUp += job.chunk; job.file?.delete() }
                else {
                    delayed[job.chunk] = job
                    control.schedule({
                        if (!closed && delayed[job.chunk] === job) {
                            delayed.remove(job.chunk)
                            if (live || finished) queue.addLast(job) else job.file?.delete()
                            pump()
                        }
                    }, retryMillis * tries, TimeUnit.MILLISECONDS)
                }
            }
        }
        resolved(job, piece, failure)
    }

    private fun saveLocal(job: Job, piece: Piece): Boolean {
        return try {
            durable = persist(store, durable, piece, job.chunk == TAIL)
            undurable.remove(job); storageProblem = null
            pendingLocal.remove(store.canonicalPath)
            if (job.chunk == TAIL) waiters.forEach { if (TAIL in it.outstanding) it.tail = piece }
            else {
                done[job.chunk] = durable.first { it.start == piece.startMillis }
                attempts.remove(job.chunk)
            }
            job.file?.delete()
            runCatching { heard(recent()) }
            resolved(job, piece, null)
            true
        } catch (_: Exception) {
            storageProblem = "전사를 기기에 저장하지 못했어요. 저장 공간을 확인해 주세요."
            lastError = storageProblem
            runCatching { onProblem(storageProblem!!) }
            resolved(job, piece.copy(text = ""), IOException(storageProblem))
            if (!persistenceRetry && !closed) {
                persistenceRetry = true
                control.schedule({ persistenceRetry = false; if (!closed) { retryPersistence(); pump() } },
                    retryMillis.coerceAtLeast(100), TimeUnit.MILLISECONDS)
            }
            false
        }
    }
    private fun retryPersistence() {
        for ((job, piece) in undurable.toList()) if (!saveLocal(job, piece)) break
    }

    private fun resolved(job: Job, piece: Piece, failure: Throwable?) {
        waiters.toList().forEach { w ->
            if (w.outstanding.remove(job.chunk)) {
                if (failure != null) w.failed += piece
                runCatching { w.progress(w.total - w.outstanding.size, w.total) }
                if (w.outstanding.isEmpty()) settle(w)
            }
        }
    }

    private fun settle(w: Waiter) {
        waiters.remove(w)
        val pieces = materialized()
        val tail = w.tail?.takeIf { t -> pieces.none { it.startMillis == t.startMillis } }
        val end = maxOf(index.millisAt(w.endFrame), pieces.lastOrNull()?.endMillis ?: 0L, tail?.endMillis ?: 0L)
        val heard = pieces.isNotEmpty() || tail != null
        val result = if (heard || w.failed.isEmpty()) Result.success(Snapshot(pieces, tail, end, w.failed.toList(),
                (storageProblem ?: lastError).takeIf { w.failed.isNotEmpty() || undurable.isNotEmpty() }))
            else Result.failure(AudioTranscription.Failure(lastError?.let(ErrorText::line) ?: ErrorCode.TRN_609.line()))
        runCatching { w.ready(result) }
    }

    companion object {
        private data class PendingResult(val chunk: Int, val from: Int, val to: Int, val file: File?, val piece: Piece)
        private val pendingLocal = java.util.concurrent.ConcurrentHashMap<String, List<PendingResult>>()
        const val CHUNK_MILLIS = 30_000L
        const val MIN_SOUND_MILLIS = 1_000L
        private const val MAX_ATTEMPTS = 3
        private const val RETRY_MILLIS = 20_000L
        private const val TAIL = -1
        private val REFUSED = setOf(400, 401, 403, 404, 409, 413, 415, 422)
        private val CUT_FAILED = ErrorCode.TRN_567
    }
}

internal object CatchUp {
    const val BUDGET = 2300
    const val LEAD_MILLIS = 90_000L
    const val SPAN_MILLIS = 15 * 60_000L

    data class Ink(val atMillis: Long, val page: String)

    fun from(ink: Ink?, now: Long): Long =
        maxOf(0L, now - SPAN_MILLIS, if (ink != null) ink.atMillis - LEAD_MILLIS else 0L)

    fun clock(millis: Long): String {
        val s = millis.coerceAtLeast(0) / 1000
        return if (s >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
        else String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60)
    }

    const val ASK = "지금 어디지?"
    const val LABEL = "놓친 부분"
    private const val OPENING = "$ASK 수업을 놓쳤어."

    fun isQuestion(text: String) = text.startsWith(OPENING)

    fun question(ink: Ink?, now: Long): String {
        val stopped = ink?.let { "필기가 멈춘 ${clock(it.atMillis)}(${it.page}) 뒤로" } ?: "녹음을 시작한 뒤로"
        return "$OPENING 함께 보낸 수업 녹음 전사(시각은 녹음 시작부터 잰 분:초, 지금 ${clock(now)}), 쪽 후보, " +
            "보이는 화면의 내 필기를 보고 세 부분으로 짧게 답해 줘.\n" +
            "1. 지금 위치: 교수님이 지금 설명하는 곳이 이 노트의 몇 쪽인지 \"12쪽\"처럼 꼭 쓰고, 다루는 내용을 한두 문장으로.\n" +
            "2. 놓친 부분: $stopped 나온 내용을 시간 순서대로 글머리 3~6개로.\n" +
            "3. 필기와 이어지는 곳: 내 필기의 마지막 부분이 수업의 어디와 이어지는지, 지금 무엇부터 받아 적으면 되는지.\n" +
            "답 맨 끝에는 두 줄을 따로 붙여 줘. \"${LecturePlace.PAGE_LABEL}: 12\"처럼 지금 위치의 쪽 번호 하나, " +
            "\"${LecturePlace.PHRASE_LABEL}: \" 뒤에 그 쪽에 실제로 적힌 글자 그대로 2~8단어(없으면 이 줄은 빼). " +
            "쪽 번호는 쪽 후보와 노트 전체 PDF의 쪽 순서를 따르고, 확실하지 않으면 가장 가까운 쪽을 쓰고 1에서 그렇다고 말해 줘.\n" +
            "전사는 음성 인식이라 틀린 말이 있을 수 있어. 전사와 필기에 없는 내용은 지어내지 말고, 불분명하면 그렇다고 말해 줘."
    }

    fun lecture(snapshot: LiveTranscript.Snapshot, ink: Ink?, budget: Int = BUDGET): String {
        val now = snapshot.endMillis
        val heard = (snapshot.pieces + listOfNotNull(snapshot.tail)).filter { it.text.isNotBlank() }.sortedBy { it.startMillis }
        val lines = mutableListOf<Line>()
        heard.forEach { lines += Line(it.startMillis, "[${clock(it.startMillis)}] ${it.text.replace(Regex("\\s+"), " ").trim()}") }
        snapshot.gaps.forEach { lines += Line(it.startMillis, "[${clock(it.startMillis)}~${clock(it.endMillis)} 전사하지 못한 구간]") }
        lines.sortBy { it.at }
        var mark = -1
        if (ink != null) {
            val at = heard.firstOrNull { (it.startMillis + it.endMillis) / 2 > ink.atMillis }?.startMillis ?: Long.MAX_VALUE
            mark = lines.indexOfFirst { it.at >= at }.let { if (it < 0) lines.size else it }
            lines.add(mark, Line(at.coerceAtMost(now), "[${clock(ink.atMillis)} 내 필기가 여기서 멈춤, ${ink.page}]"))
        }
        val head = "녹음 시작부터 잰 시각이에요. 음성 인식이라 틀린 말이 있을 수 있어요."
        val end = "[${clock(now)} 지금]"
        val room = budget - head.length - end.length - 2
        fun cost(from: Int, to: Int) = (from until to).sumOf { lines[it].text.length + 1 }

        var start = if (mark < 0) lines.size else mark
        while (start > 0 && ink != null && lines[start - 1].at >= ink.atMillis - LEAD_MILLIS) start--
        val chosen: List<String> = if (cost(start, lines.size) <= room) {
            while (start > 0 && cost(start - 1, lines.size) <= room) start--
            lines.subList(start, lines.size).map { it.text }
        } else {
            val headRoom = room / 4
            var first = mark
            var last = mark + 1
            while (first > start && cost(first - 1, last) <= headRoom / 2) first--
            while (last < lines.size && cost(first, last + 1) <= headRoom) last++
            var back = lines.size
            val note = 48
            while (back > last && cost(first, last) + cost(back - 1, lines.size) + note <= room) back--
            val kept = mutableListOf<String>()
            (first until last).mapTo(kept) { lines[it].text }
            val newestCut = back == lines.size && last < lines.size
            val omitted = if (newestCut) lines.size - 1 else back
            if (omitted > last) kept += "[${clock(lines[last].at)}~${clock(lines[omitted].at)} 사이는 길어서 뺐어요]"
            if (newestCut) {
                val newest = lines.last().text
                val left = (room - cost(first, last) - note - 1).coerceAtLeast(0)
                kept += if (newest.length <= left) newest else "(앞부분 생략) " + newest.takeLast((left - 9).coerceAtLeast(0))
            } else (back until lines.size).mapTo(kept) { lines[it].text }
            kept
        }
        val kept = if (chosen.isEmpty() && lines.isNotEmpty()) lines.last().text.let { newest ->
            listOf(if (newest.length <= room) newest else "(앞부분 생략) " + newest.takeLast((room - 9).coerceAtLeast(0)))
        } else chosen
        return (listOf(head) + kept + end).joinToString("\n")
    }

    private class Line(val at: Long, val text: String)

    private const val NEXT_NAME = "필기와 이어지는"
    private val NEXT_NUMBER = Regex("^(#+\\s*)?(\\*\\*)?\\s*3\\s*[.)]")

    fun missed(answer: String): String {
        val lines = answer.lines()
        val start = lines.indexOfFirst { it.contains("놓친 부분") }
        val picked = if (start < 0) lines else {
            val rest = lines.drop(start + 1)
            val end = rest.indexOfFirst { NEXT_NAME in it }.takeIf { it >= 0 }
                ?: rest.indexOfFirst { NEXT_NUMBER.containsMatchIn(it) }
            val inline = lines[start].substringAfter("놓친 부분").trimStart(':', ' ', '*', ')', '：').trim()
            listOfNotNull(inline.takeIf { line -> line.any { it.isLetterOrDigit() } }) + if (end < 0) rest else rest.take(end)
        }
        return picked.map(::plain).filter { it.isNotBlank() }.joinToString("\n").trim()
    }

    private fun plain(line: String): String = line
        .replace(Regex("^\\s*#+\\s*"), "")
        .replace(Regex("^(\\s*)[*+]\\s+"), "$1- ")
        .replace("**", "").replace("__", "")
        .replace(Regex("`([^`]*)`"), "$1")
        .replace(Regex("\\\\[()\\[\\]]"), "")
        .trimEnd()
}
