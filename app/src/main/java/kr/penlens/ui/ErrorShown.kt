package kr.penlens.ui

import android.content.Context
import kr.penlens.R
import kr.penlens.error.Coded
import kr.penlens.error.ErrorCode
import kr.penlens.error.ErrorLine
import kr.penlens.error.ErrorText

internal class ErrorWords(val template: (ErrorCode) -> String, val server: String) {
    fun text(error: Throwable?): String? {
        if (error == null) return null
        val line = ErrorText.of(error) ?: return error.message?.let(::stored)
        return line(line)
    }

    fun known(error: Throwable?): String? {
        if (error == null) return null
        ErrorText.of(error)?.let { return line(it) }
        return if (error is Coded && !error.errorForeign) error.message else null
    }

    fun stored(text: String): String = ErrorText.match(text)?.let(::line) ?: text

    fun plain(line: ErrorLine): String = if (line.coded) ErrorText.fill(template(line.code), arguments(line)) + line.suffix else line.korean

    private fun argument(text: String) = ErrorText.match(text)?.let { ErrorText.fill(template(it.code), it.arguments) + it.suffix }

    private fun arguments(line: ErrorLine) = line.arguments.map { whole ->
        if ("\n" in whole) whole.split("\n").joinToString("\n") { argument(it) ?: it } else argument(whole) ?: whole
    }

    fun line(line: ErrorLine): String {
        if (!line.coded) return line.arguments.firstOrNull().orEmpty() + line.suffix
        val arguments = arguments(line)
        val tail = line.suffix.replace(ErrorText.SERVER, " $server: ")
        val text = ErrorText.fill(template(line.code), arguments) + tail
        return if (line.code.userCancel) text else text + " (" + line.code.id + ")"
    }
}

object ErrorShown {
    val reconnect = setOf(ErrorCode.BAK_526, ErrorCode.DRV_501, ErrorCode.DRV_544, ErrorCode.DRV_547, ErrorCode.DRV_551)

    private fun words(context: Context) = ErrorWords({ template(context, it) }, context.getString(R.string.ui_server_said))

    fun text(context: Context, error: Throwable?): String? = words(context).text(error)

    fun known(context: Context, error: Throwable?): String? = words(context).known(error)

    fun stored(context: Context, text: String): String = words(context).stored(text)

    fun line(context: Context, line: ErrorLine): String = words(context).line(line)

    fun plain(context: Context, line: ErrorLine): String = words(context).plain(line)

    fun template(context: Context, code: ErrorCode): String = context.getString(ERROR_STRINGS[code.ordinal])
}

fun Throwable.shown(context: Context): String? = ErrorShown.text(context, this)

fun Throwable.shownKnown(context: Context): String? = ErrorShown.known(context, this)
