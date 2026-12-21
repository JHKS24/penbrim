package kr.penlens.ui

import android.graphics.BitmapFactory
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ScrollView
import android.widget.Toast
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import kr.penlens.R
import kr.penlens.assist.ConnectionAttempt
import kr.penlens.assist.MacPeer
import kr.penlens.assist.SpeechTargets
import kr.penlens.assist.TranscriptionTarget
import kr.penlens.provider.OtherApis
import java.io.File

internal class SpeechSettings(private val activity: MainActivity, private val ui: Ui, private val targets: SpeechTargets,
                              private val listening: LiveListening, private val destinationChanged: () -> Unit) {
    fun liveTitle() = activity.getString(when {
        listening.viaMac && listening.language == LiveListening.KO -> R.string.speech_mac_ko
        listening.viaMac -> R.string.speech_mac_en
        listening.paid -> R.string.dict_mixed_short
        listening.language == LiveListening.KO -> R.string.speech_live_device_ko
        else -> R.string.speech_live_device_en
    })

    fun chooseLive(anchor: View, changed: () -> Unit) = listening.languageMenu(ui, anchor, changed)

    fun title() = targets.load()?.name ?: activity.getString(R.string.speech_none)

    fun choose(refresh: () -> Unit) {
        val changed = { destinationChanged(); refresh() }
        val items = arrayOf("OpenAI", "Groq", activity.getString(R.string.speech_custom), activity.getString(R.string.speech_pair))
        PenDialog.Builder(activity).setTitle(activity.getString(R.string.speech_choose))
            .setItems(items) { _, index ->
                if (index == 0) {
                    targets.selected = "openai"
                    changed()
                    if (targets.load()?.ready != true) toast(activity.getString(R.string.lecture_setup_key))
                } else edit(listOf("openai", "groq", "server", "mac")[index], items[index], changed)
            }.setNegativeButton(activity.getString(R.string.c_close), null).show()
    }

    private fun edit(id: String, title: String, changed: () -> Unit) = with(ui) {
        val saved = targets.load(id)
        val mac = id == "mac"
        val groq = id == "groq"
        val box = stack().apply { pad(this, 24, 4, 24, 8) }
        fun field(hintText: Int, initial: String = "", secret: Boolean = false) = EditText(activity).apply {
            hint = context.getString(hintText)
            contentDescription = hint
            isSingleLine = true
            isSaveEnabled = !secret
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            inputType = InputType.TYPE_CLASS_TEXT or if (secret) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setText(initial)
            setTextColor(Palette.ink); setHintTextColor(Palette.quiet)
            textSize = 14f
            fieldLook(this)
            add(box, this, FILL, 44, top = 8)
        }
        val explanation = when { mac -> R.string.speech_pair_d; groq -> R.string.speech_groq_d; else -> R.string.speech_custom_d }
        add(box, text(context.getString(explanation), 13, Palette.muted), FILL, WRAP)
        val status = text("", 13, Palette.muted)
        val save: () -> Unit
        if (mac) {
            val code = field(if (saved == null) R.string.speech_pair_hint else R.string.speech_pair_saved, secret = true)
            fun pairedCode() = code.text.toString().trim().ifEmpty { targets.pairing }
            var language = targets.language
            val lang = button(if (language == LiveListening.KO) context.getString(R.string.set_lang_ko) else "English", style = "outline") {}
            lang.setOnClickListener {
                language = if (language == LiveListening.KO) LiveListening.EN else LiveListening.KO
                lang.text = if (language == LiveListening.KO) context.getString(R.string.set_lang_ko) else "English"
                status.text = ""
            }
            val tools = row()
            add(tools, button(context.getString(R.string.speech_scan), style = "outline", size = 13) {
                activity.scanMacCode { result ->
                    result.onSuccess { if (it.startsWith("PB1|")) { code.setText(it); status.text = MacPeer.parse(it).address }
                        else status.text = context.getString(R.string.error_trn_628) }
                        .onFailure { status.text = context.getString(R.string.error_trn_628) }
                }
            }, 0, 42, 1f)
            add(tools, lang, WRAP, 42, left = 8)
            add(box, tools, FILL, WRAP, top = 8)
            add(box, button(context.getString(R.string.speech_pair_test), style = "outline") {
                val peer = runCatching { MacPeer.parse(pairedCode()) }.getOrElse {
                    status.text = context.getString(R.string.error_trn_628)
                    return@button
                }
                val checkLanguage = language
                activity.withLocalNetwork(true) {
                    status.text = context.getString(R.string.speech_checking)
                    Thread({
                        val test = runCatching {
                            ConnectionAttempt().use { connection -> peer.connect(checkLanguage, connection).text("end") }
                        }
                        activity.runOnUiThread {
                            status.text = test.fold({ context.getString(R.string.speech_pair_pass) },
                                { it.shownKnown(context) ?: context.getString(R.string.error_trn_629) })
                        }
                    }, "penbrim-mac-check").apply { isDaemon = true; start() }
                }
            }, FILL, 42, top = 8)
            val live = CheckBox(context).apply {
                text = context.getString(R.string.speech_use_live)
                setTextColor(Palette.ink)
                isChecked = listening.viaMac || saved == null
            }
            add(box, live, FILL, WRAP, top = 8)
            add(box, text(context.getString(R.string.speech_live_note), 12, Palette.muted), FILL, WRAP)
            save = {
                val value = pairedCode()
                MacPeer.parse(value)
                targets.pair(value, language)
                if (live.isChecked || listening.viaMac) listening.choose(false, language, live.isChecked)
            }
        } else {
            val url = if (groq) null else field(R.string.speech_endpoint, saved?.address?.removeSuffix("/audio/transcriptions").orEmpty())
            val model = field(R.string.speech_model, saved?.model ?: if (groq) TranscriptionTarget.WHISPER else "whisper-1")
            val key = field(when {
                !saved?.key.isNullOrEmpty() -> R.string.speech_keep_key
                groq -> R.string.speech_key_d
                else -> R.string.speech_key_local
            }, secret = true)
            if (!groq) add(box, text(context.getString(R.string.speech_local_http), 12, Palette.muted), FILL, WRAP, top = 8)
            save = {
                val base = if (url == null) TranscriptionTarget.GROQ else OtherApis.address(url.text.toString()).removeSuffix("/audio/transcriptions")
                val credential = key.text.toString().trim().ifEmpty {
                    saved?.takeIf { it.address == "$base/audio/transcriptions" }?.key.orEmpty()
                }
                targets.save(TranscriptionTarget.server(base, model.text.toString().trim(), credential))
            }
        }
        status.text = saved?.destination.orEmpty()
        add(box, status, FILL, WRAP, top = 8)
        val builder = PenDialog.Builder(activity).setTitle(title).setWidth(500)
            .setView(ScrollView(context).apply { addView(box) })
            .setNegativeButton(context.getString(R.string.c_cancel), null)
            .setPositiveButton(context.getString(R.string.c_save), null)
        if (saved != null) builder.setNeutralButton(context.getString(R.string.speech_reset)) { _, _ ->
            targets.forget(id)
            if (mac && listening.viaMac) listening.choose(false)
            changed()
        }
        val dialog = builder.create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        @Suppress("DEPRECATION")
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dialog.show()
        dialog.getButton(PenDialog.BUTTON_POSITIVE).setOnClickListener {
            runCatching(save).onSuccess {
                dialog.dismiss()
                changed()
                activity.withLocalNetwork(targets.load()?.local == true) {}
            }.onFailure { status.text = it.shownKnown(context) ?: context.getString(R.string.error_trn_624) }
        }
    }

    private fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()

    companion object {
        fun decode(file: File): String {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, opts)
            opts.inJustDecodeBounds = false
            opts.inSampleSize = (maxOf(opts.outWidth, opts.outHeight) / 1400).coerceAtLeast(1)
            val bmp = checkNotNull(BitmapFactory.decodeFile(file.path, opts))
            val pixels = IntArray(bmp.width * bmp.height)
            bmp.getPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
            val luminance = RGBLuminanceSource(bmp.width, bmp.height, pixels)
            bmp.recycle()
            return QRCodeReader().decode(BinaryBitmap(HybridBinarizer(luminance))).text.also { when {
                it.startsWith("PB2|") -> MacPeer.notePeers(it)
                else -> MacPeer.parse(it)
            } }
        }
    }
}

internal fun LiveListening.languageMenu(ui: Ui, anchor: android.view.View, changed: () -> Unit) {
    val context = ui.context
    ui.menuCard(anchor, listOf(
        listOf(
            MenuEntry(context.getString(R.string.set_lang_ko), checked = !paid && !viaMac && language == LiveListening.KO) { choose(false, LiveListening.KO, changed = changed) },
            MenuEntry("English", checked = !paid && !viaMac && language == LiveListening.EN) { choose(false, LiveListening.EN, changed = changed) },
        ),
        if (paired) listOf(
            MenuEntry(context.getString(R.string.speech_mac_ko), checked = viaMac && language == LiveListening.KO) { choose(false, LiveListening.KO, true, changed) },
            MenuEntry(context.getString(R.string.speech_mac_en), checked = viaMac && language == LiveListening.EN) { choose(false, LiveListening.EN, true, changed) },
        ) else emptyList(),
        listOf(
            MenuEntry(context.getString(R.string.dict_mixed), checked = paid) {
                choose(true, changed = changed)
            },
        ),
    ), width = 300)
}
