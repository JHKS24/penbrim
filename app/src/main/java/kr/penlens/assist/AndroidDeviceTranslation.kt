package kr.penlens.assist

import android.content.Context
import android.icu.util.ULocale
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.view.translation.TranslationCapability
import android.view.translation.TranslationContext
import android.view.translation.TranslationManager
import android.view.translation.TranslationRequest
import android.view.translation.TranslationRequestValue
import android.view.translation.TranslationResponse
import android.view.translation.TranslationResponseValue
import android.view.translation.TranslationSpec
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kr.penlens.error.CodedIOException
import kr.penlens.error.ErrorCode

internal object AndroidDeviceTranslation {
    fun create(context: Context): DeviceTranslateEngine {
        val main = Handler(Looper.getMainLooper())
        val identifier = LanguageIdentification.getClient()
        return DeviceTranslateEngine(AndroidSystemTranslation(context.applicationContext), MlKitTranslation(),
            object : LocalLanguageIdentifier {
                override fun identify(text: String, request: DeviceTranslateEngine.Request): String? = await(identifier.identifyLanguage(text), request)
                override fun close() = identifier.close()
            }, { main.post(it) })
    }
    private fun <T> await(task: Task<T>, request: DeviceTranslateEngine.Request, timeoutMillis: Long = 30_000): T {
        val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (true) {
            request.check()
            if (System.nanoTime() >= until) throw CodedIOException(ErrorCode.WRD_501)
            try { return Tasks.await(task, 50, TimeUnit.MILLISECONDS) }
            catch (_: TimeoutException) { continue }
        }
    }
    private fun wait(latch: CountDownLatch, request: DeviceTranslateEngine.Request) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!latch.await(50, TimeUnit.MILLISECONDS)) {
            request.check()
            if (System.nanoTime() >= until) throw CodedIOException(ErrorCode.WRD_502)
        }
        request.check()
    }
    private class AndroidSystemTranslation(context: Context) : SystemTranslation {
        private val manager = context.getSystemService(TranslationManager::class.java)
        override fun onDevice(source: String, target: String, request: DeviceTranslateEngine.Request): Boolean {
            request.check()
            return manager?.getOnDeviceTranslationCapabilities(TranslationSpec.DATA_FORMAT_TEXT, TranslationSpec.DATA_FORMAT_TEXT)
                ?.any { it.state == TranslationCapability.STATE_ON_DEVICE &&
                    it.sourceSpec.locale.language == source && it.targetSpec.locale.language == target &&
                    (target != "zh" || it.targetSpec.locale.script != "Hant") } == true
        }
        override fun open(source: String, target: String, request: DeviceTranslateEngine.Request): LocalTextTranslator? {
            val service = manager ?: return null
            val ready = CountDownLatch(1)
            var result: LocalTextTranslator? = null
            fun locale(language: String) = ULocale.forLanguageTag(if (language == "zh") "zh-Hans" else language)
            val context = TranslationContext.Builder(TranslationSpec(locale(source), TranslationSpec.DATA_FORMAT_TEXT),
                TranslationSpec(locale(target), TranslationSpec.DATA_FORMAT_TEXT)).build()
            service.createOnDeviceTranslator(context, { it.run() }) { translator ->
                if (translator != null) {
                    val wrapped = object : LocalTextTranslator {
                        override fun translate(text: String, request: DeviceTranslateEngine.Request): String {
                            val signal = CancellationSignal(); val cancel = Closeable { signal.cancel() }
                            request.own(cancel)
                            try {
                                val done = CountDownLatch(1); var translated: String? = null
                                val input = TranslationRequest.Builder().setTranslationRequestValues(listOf(TranslationRequestValue.forText(text))).build()
                                translator.translate(input, signal, { it.run() }) { response ->
                                    if (response.isFinalResponse) {
                                        val value = response.translationResponseValues[0]
                                        if (response.translationStatus == TranslationResponse.TRANSLATION_STATUS_SUCCESS &&
                                            value?.statusCode == TranslationResponseValue.STATUS_SUCCESS) translated = value.text?.toString()
                                        done.countDown()
                                    }
                                }
                                wait(done, request)
                                return translated?.takeIf { it.isNotBlank() } ?: throw CodedIOException(ErrorCode.WRD_503)
                            } finally { request.release(cancel) }
                        }
                        override fun close() { if (!translator.isDestroyed) translator.destroy() }
                    }
                    runCatching { request.own(wrapped); result = wrapped }
                }
                ready.countDown()
            }
            wait(ready, request)
            return result
        }
        override fun close() {}
    }
    private class MlKitTranslation : ModelTranslation {
        private val manager = RemoteModelManager.getInstance()
        override fun canonicalLanguage(tag: String): String? = TranslateLanguage.fromLanguageTag(tag)
        override fun supports(language: String) = TranslateLanguage.fromLanguageTag(language) != null
        override fun downloaded(request: DeviceTranslateEngine.Request): Set<String> =
            await(manager.getDownloadedModels(TranslateRemoteModel::class.java), request).mapTo(HashSet()) { it.language }
        override fun required(source: String, target: String) = setOf(source, target) - "en"
        override fun open(source: String, target: String, request: DeviceTranslateEngine.Request): LocalTextTranslator {
            val translator = Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(source).setTargetLanguage(target).build())
            return object : LocalTextTranslator {
                override fun translate(text: String, request: DeviceTranslateEngine.Request) = await(translator.translate(text), request)
                override fun close() = translator.close()
            }
        }
        override fun download(language: String, wifiOnly: Boolean, request: DeviceTranslateEngine.Request) {
            if (language == "en") return
            val conditions = DownloadConditions.Builder().apply { if (wifiOnly) requireWifi() }.build()
            await(manager.download(TranslateRemoteModel.Builder(language).build(), conditions), request, 120_000)
        }
        override fun delete(language: String, request: DeviceTranslateEngine.Request) {
            if (language == "en") return
            await(manager.deleteDownloadedModel(TranslateRemoteModel.Builder(language).build()), request)
        }
        override fun close() {}
    }
}
