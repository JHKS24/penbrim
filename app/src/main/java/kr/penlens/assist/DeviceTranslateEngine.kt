package kr.penlens.assist

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kr.penlens.domain.Region
import kr.penlens.ocr.OcrResult
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode
import kr.penlens.error.requireCoded

internal interface LocalLanguageIdentifier : Closeable { fun identify(text: String, request: DeviceTranslateEngine.Request): String? }
internal interface LocalTextTranslator : Closeable { fun translate(text: String, request: DeviceTranslateEngine.Request): String }
internal interface SystemTranslation : Closeable {
    fun onDevice(source: String, target: String, request: DeviceTranslateEngine.Request): Boolean
    fun open(source: String, target: String, request: DeviceTranslateEngine.Request): LocalTextTranslator?
}
internal interface ModelTranslation : Closeable {
    fun supports(language: String): Boolean
    fun canonicalLanguage(tag: String): String? = tag.substringBefore('-').lowercase().takeIf(::supports)
    fun downloaded(request: DeviceTranslateEngine.Request): Set<String>
    fun required(source: String, target: String): Set<String>
    fun open(source: String, target: String, request: DeviceTranslateEngine.Request): LocalTextTranslator
    fun download(language: String, wifiOnly: Boolean, request: DeviceTranslateEngine.Request)
    fun delete(language: String, request: DeviceTranslateEngine.Request)
}

internal class DeviceTranslateEngine(
    private val system: SystemTranslation,
    private val models: ModelTranslation,
    private val identifier: LocalLanguageIdentifier,
    private val post: (() -> Unit) -> Unit,
    private val worker: ExecutorService = Executors.newFixedThreadPool(2) { Thread(it, "device-translation").apply { isDaemon = true } },
) : Closeable {
    enum class Engine { SYSTEM, ML_KIT, ORIGINAL }
    data class Model(val language: String, val approximateBytes: Long = 30L * 1024 * 1024)
    sealed interface Availability {
        data class Ready(val engines: Set<Engine>) : Availability
        data class NeedsDownload(val models: List<Model>, val engines: Set<Engine>) : Availability {
            val approximateBytes get() = models.sumOf { it.approximateBytes }
        }
        data class Unsupported(val code: ErrorCode) : Availability
    }
    data class Translation(val blocks: List<Pair<Region, String>>, val blockEngines: List<Engine>) {
        val engines get() = blockEngines.toSet()
        val requiresGoogleAttribution get() = Engine.ML_KIT in engines
    }
    data class TextTranslation(val text: String, val engine: Engine) {
        val requiresGoogleAttribution get() = engine == Engine.ML_KIT
    }
    class ModelsNeeded(val availability: Availability.NeedsDownload) : CodedIOException(ErrorCode.WRD_504)
    class Request internal constructor() : Closeable {
        private val cancelled = AtomicBoolean()
        private val resources = mutableSetOf<Closeable>()
        private var acceptingResources = true
        fun cancel() = close()
        fun check() { if (cancelled.get()) throw CancellationException() }
        @Synchronized fun own(resource: Closeable) {
            if (cancelled.get() || !acceptingResources) { resource.close(); throw CancellationException() }
            resources.add(resource)
        }
        @Synchronized fun release(resource: Closeable) { if (resources.remove(resource)) runCatching { resource.close() } }
        @Synchronized internal fun releaseAll() { acceptingResources = false; resources.toList().forEach { runCatching { it.close() } }; resources.clear() }
        internal fun pending() = !cancelled.get()
        override fun close() { cancelled.set(true); releaseAll() }
    }
    private data class BlockPlan(val source: String?, val engine: Engine, val translator: LocalTextTranslator?)
    private data class Plan(val availability: Availability, val blocks: List<BlockPlan>)
    private val requests = java.util.concurrent.ConcurrentHashMap.newKeySet<Request>()
    private val closed = AtomicBoolean()

    fun availability(target: String, blocks: List<OcrResult.Block>, done: (Result<Availability>) -> Unit): Request =
        availability(target, blocks, null, done)

    fun availability(target: String, blocks: List<OcrResult.Block>, source: String? = null, done: (Result<Availability>) -> Unit): Request = pageRequest(blocks, done) { request, input ->
        plan(target, input, request, source).availability
    }
    fun translate(target: String, blocks: List<OcrResult.Block>, done: (Result<Translation>) -> Unit): Request =
        translate(target, blocks, null, done)

    fun translate(target: String, blocks: List<OcrResult.Block>, source: String? = null, done: (Result<Translation>) -> Unit): Request = pageRequest(blocks, done) { request, blocks ->
        translateBlocks(target, blocks, request, source)
    }

    fun translateText(source: String?, target: String, text: String, done: (Result<TextTranslation>) -> Unit): Request = submit(done) { request ->
        requireCoded(text.length <= PdfOverlay.MAX_BLOCK_CHARS, ErrorCode.WRD_505)
        val result = translateBlocks(target, listOf(OcrResult.Block(text, Region(0f, 0f, 1f, 1f))), request, source, page = false)
        TextTranslation(result.blocks.single().second, result.blockEngines.single())
    }

    private fun translateBlocks(target: String, blocks: List<OcrResult.Block>, request: Request, source: String?, page: Boolean = true): Translation {
        val plan = plan(target, blocks, request, source, page)
        when (val availability = plan.availability) {
            is Availability.NeedsDownload -> throw ModelsNeeded(availability)
            is Availability.Unsupported -> throw CodedIOException(availability.code)
            is Availability.Ready -> Unit
        }
        val installed by lazy { models.downloaded(request) }
        val targetCode = languageCode(target)!!
        val engines = mutableListOf<Engine>()
        val out = blocks.mapIndexed { i, block ->
            request.check()
            val item = plan.blocks[i]
            var engine = item.engine
            val translated = if (engine == Engine.ORIGINAL) block.text else {
                var translator = item.translator
                var value: String? = null
                if (engine == Engine.SYSTEM) {
                    value = runCatching { translator!!.translate(block.text, request) }.getOrNull()
                    request.check()
                    if (value.isNullOrBlank()) {
                        val missing = models.required(item.source!!, targetCode) - installed
                        if (missing.isNotEmpty()) throw ModelsNeeded(Availability.NeedsDownload(missing.sorted().map(::Model), setOf(Engine.ML_KIT)))
                        translator = models.open(item.source, targetCode, request).also(request::own)
                        engine = Engine.ML_KIT
                    }
                }
                value?.takeIf { it.isNotBlank() } ?: translator!!.translate(block.text, request)
            }
            requireCoded(engine == Engine.ORIGINAL || (translated.isNotBlank() && translated.length <= PdfOverlay.MAX_BLOCK_CHARS), ErrorCode.WRD_506)
            engines += engine
            block.bounds to translated
        }
        return Translation(out, engines)
    }
    fun download(required: List<Model>, wifiOnly: Boolean = true, done: (Result<List<Model>>) -> Unit): Request {
        val requested = required.map { it.language }.distinct()
        return submit(done) { request ->
        requested.forEach { language ->
            request.check(); requireCoded(models.supports(language), ErrorCode.WRD_507)
            models.download(language, wifiOnly, request)
        }
        models.downloaded(request).sorted().map(::Model)
        }
    }
    fun downloadedModels(done: (Result<List<Model>>) -> Unit): Request = submit(done) { request -> models.downloaded(request).sorted().map(::Model) }
    fun deleteModel(language: String, done: (Result<Unit>) -> Unit): Request = submit(done) { request ->
        requireCoded(models.supports(language), ErrorCode.WRD_508)
        models.delete(language, request)
    }
    private fun <T> pageRequest(blocks: List<OcrResult.Block>, done: (Result<T>) -> Unit,
        action: (Request, List<OcrResult.Block>) -> T): Request {
        val snapshot = blocks.take(PdfOverlay.MAX_BLOCKS + 1)
        return submit(done) { request -> action(request, snapshot) }
    }
    private fun <T> submit(done: (Result<T>) -> Unit, action: (Request) -> T): Request {
        val request = Request(); requests.add(request)
        if (closed.get()) {
            post { requests.remove(request); if (request.pending()) done(Result.failure(CodedIOException(ErrorCode.WRD_509))) }
            return request
        }
        val accepted = runCatching { worker.execute {
            val result = runCatching { request.check(); action(request).also { request.check() } }.recoverCatching { error ->
                if (error is CancellationException || error is ModelsNeeded || error is IllegalArgumentException) throw error
                throw CodedIOException(ErrorCode.WRD_510, cause = error)
            }
            request.releaseAll()
            post { requests.remove(request); if (!closed.get() && request.pending()) done(result) }
        } }
        if (accepted.isFailure) { requests.remove(request); request.cancel() }
        return request
    }
    private fun plan(target: String, blocks: List<OcrResult.Block>, request: Request, source: String?, page: Boolean = true): Plan {
        val target = languageCode(target) ?: return Plan(Availability.Unsupported(ErrorCode.WRD_507), emptyList())
        val explicitSource = source?.let { languageCode(it) ?: return Plan(Availability.Unsupported(ErrorCode.WRD_516), emptyList()) }
        if (page) PdfOverlay.source(target, blocks)
        requireCoded(blocks.all { it.text.length <= PdfOverlay.MAX_BLOCK_CHARS }, ErrorCode.WRD_511)
        val translators = mutableMapOf<String, Pair<Engine, LocalTextTranslator?>>()
        val missing = sortedSetOf<String>()
        var installed: Set<String>? = null
        val plan = blocks.map { block ->
            request.check()
            if (block.text.none(Char::isLetter)) return@map BlockPlan(null, Engine.ORIGINAL, null)
            val rawSource = explicitSource ?: run {
                val identified = runCatching { identifier.identify(block.text, request) }.getOrNull()
                request.check()
                identified?.takeIf { it != "und" && it.isNotBlank() }?.substringBefore('-')?.lowercase()
                    ?: scriptLanguage(block.text)
            }
            val source = rawSource?.let { models.canonicalLanguage(it) ?: it }
            if (source == target) return@map BlockPlan(source, Engine.ORIGINAL, null)
            if (source == null) return Plan(Availability.Unsupported(ErrorCode.WRD_516), emptyList())
            val chosen = translators.getOrPut(source) {
                val systemTranslator = runCatching {
                    if (system.onDevice(source, target, request)) system.open(source, target, request) else null
                }.getOrNull()
                request.check()
                if (systemTranslator != null) { request.own(systemTranslator); Engine.SYSTEM to systemTranslator }
                else {
                    if (!models.supports(source)) return Plan(Availability.Unsupported(ErrorCode.WRD_516), emptyList())
                    val downloaded = installed ?: models.downloaded(request).also { installed = it }
                    val needed = models.required(source, target) - downloaded
                    missing += needed
                    if (needed.isEmpty()) Engine.ML_KIT to models.open(source, target, request).also(request::own)
                    else Engine.ML_KIT to null
                }
            }
            BlockPlan(source, chosen.first, chosen.second)
        }
        val engines = plan.map { it.engine }.toSet()
        return Plan(if (missing.isEmpty()) Availability.Ready(engines) else Availability.NeedsDownload(missing.map(::Model), engines), plan)
    }
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        requests.toList().forEach { it.cancel() }; requests.clear(); worker.shutdownNow()
        runCatching { identifier.close() }; runCatching { system.close() }; runCatching { models.close() }
    }
    companion object {
        const val GOOGLE_ATTRIBUTION = "Google Translate"
        private val targets = mapOf("Korean" to "ko", "English" to "en", "Japanese" to "ja", "Simplified Chinese" to "zh",
            "Spanish" to "es", "French" to "fr", "German" to "de")
        fun languageCode(name: String): String? = targets[name] ?: name.lowercase().substringBefore('-').takeIf { it in targets.values }
        fun target(name: String): String? = languageCode(name)
        fun scriptLanguage(text: String): String? {
            val scripts = text.codePoints().toArray().filter { Character.isLetter(it) }.map { Character.UnicodeScript.of(it) }.toSet()
            return when {
                Character.UnicodeScript.HANGUL in scripts -> "ko"
                Character.UnicodeScript.HIRAGANA in scripts || Character.UnicodeScript.KATAKANA in scripts -> "ja"
                Character.UnicodeScript.HAN in scripts -> "zh"
                Character.UnicodeScript.CYRILLIC in scripts -> "ru"
                Character.UnicodeScript.ARABIC in scripts -> "ar"
                Character.UnicodeScript.DEVANAGARI in scripts -> "hi"
                Character.UnicodeScript.GREEK in scripts -> "el"
                Character.UnicodeScript.HEBREW in scripts -> "he"
                scripts == setOf(Character.UnicodeScript.LATIN) -> "en"
                else -> null
            }
        }
    }
}
