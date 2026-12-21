package kr.penlens.ui

import android.content.Context
import kr.penlens.assist.AndroidLiveSpeech
import kr.penlens.assist.AudioTranscription
import kr.penlens.assist.LiveSpeech
import kr.penlens.assist.OpenAiLiveSpeech
import kr.penlens.audio.MicCapture

internal class DeviceSpeechEngines(context: Context, private val targets: kr.penlens.assist.SpeechTargets,
                                   private val openAiKey: () -> String?) : SpeechEngines {
    private val app = context.applicationContext
    private val device by lazy {
        AndroidLiveSpeech(app, MicCapture.get(app)) {
            app.getSharedPreferences(LiveListening.PREFS, Context.MODE_PRIVATE).getBoolean(LiveListening.ONLINE_OK, false)
        }
    }
    private var paid: OpenAiLiveSpeech? = null

    override fun device(): LiveSpeech = device

    override fun mac(): LiveSpeech? = targets.load("mac")?.peer?.let {
        kr.penlens.assist.MacLiveSpeech(MicCapture.get(app), it)
    }

    override fun openAi(): LiveSpeech? {
        val key = runCatching { openAiKey()?.trim().orEmpty() }.getOrDefault("")
        if (!runCatching { AudioTranscription.validKey(key) }.getOrDefault(false)) return null
        return paid ?: OpenAiLiveSpeech(MicCapture.get(app)) { runCatching { openAiKey()?.trim() }.getOrNull() }.also { paid = it }
    }

    override fun availability(language: String, done: (LiveSpeech.Availability) -> Unit) =
        AndroidLiveSpeech.availability(app, language, done)

    override fun download(language: String, done: (Boolean, String?) -> Unit) =
        AndroidLiveSpeech.download(app, language, done)
}
