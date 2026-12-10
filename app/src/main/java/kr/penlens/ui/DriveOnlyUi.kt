package kr.penlens.ui

import kr.penlens.R

import android.content.Context
import android.content.res.ColorStateList
import android.text.TextUtils
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Switch
import kr.penlens.sync.DriveOnlyNotes
import java.util.Locale

internal class DriveOnlyCard(
    val enabled: Boolean,
    val months: Int,
    val away: Int,
    val returnable: Int,
    val markedFolders: Int,
    val markedNotes: Int,
    val turn: (Boolean) -> Unit,
    val choose: (Int) -> Unit,
    val bringAll: ((String) -> Unit) -> Unit,
)

internal fun Ui.driveOnlySection(card: DriveOnlyCard, status: (String) -> Unit): View {
    val section = stack()
    val head = row()
    val words = stack()
    add(words, text(context.getString(R.string.drive_only_mode), 16, bold = true), FILL, WRAP)
    val detail = text("", 13, Palette.muted)
    add(words, detail, FILL, WRAP, top = 2)
    add(head, words, 0, WRAP, 1f)
    val switch = Switch(context).apply {
        isChecked = card.enabled
        contentDescription = context.getString(R.string.drive_only_mode)
        thumbTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(Palette.accent, Palette.paper))
        trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf((Palette.accent and 0x00FFFFFF) or 0x66000000, Palette.border))
    }
    add(head, switch, WRAP, 43, left = 10)
    add(section, head, FILL, WRAP)

    val periods = row()
    add(periods, text(context.getString(R.string.drive_unused_for), 14), 0, WRAP, 1f)
    var months = card.months
    for (value in DriveOnlyNotes.PERIODS) {
        add(periods, button(context.resources.getQuantityString(R.plurals.drive_months, value, value), style = "outline", size = 13) {
            months = value
            card.choose(value)
            paint(periods, value)
            detail.text = describe(true, value)
        }.apply { tag = value }, 64, 39, left = 6)
    }
    add(section, periods, FILL, WRAP, top = 8)

    val away = row()
    add(away, text(context.resources.getQuantityString(R.plurals.drive_only_count, card.away, card.away), 14), 0, WRAP, 1f)
    val bring = button(context.getString(R.string.drive_restore_all), style = "outline", size = 13) { card.bringAll(status) }
    add(away, bring, WRAP, 39, left = 8)
    add(section, away, FILL, WRAP, top = 8)
    away.visibility = if (card.away > 0) View.VISIBLE else View.GONE
    if (card.markedFolders + card.markedNotes > 0) {
        val res = context.resources
        val parts = listOfNotNull(
            card.markedFolders.takeIf { it > 0 }?.let { res.getQuantityString(R.plurals.drive_marked_folders, it, it) },
            card.markedNotes.takeIf { it > 0 }?.let { res.getQuantityString(R.plurals.drive_marked_notes, it, it) })
        add(section, text(context.getString(R.string.drive_marked, parts.joinToString(", ")), 13, Palette.muted), FILL, WRAP, top = 8)
    }

    fun show(on: Boolean) {
        detail.text = describe(on, months)
        periods.visibility = if (on) View.VISIBLE else View.GONE
        bring.visibility = if (on || card.returnable == 0) View.GONE else View.VISIBLE
    }
    paint(periods, months)
    show(card.enabled)
    switch.setOnCheckedChangeListener { _, on -> card.turn(on); show(on) }
    return section
}

private fun Ui.describe(on: Boolean, months: Int) =
    if (on) context.resources.getQuantityString(R.plurals.drive_only_period, months, months)
    else context.getString(R.string.drive_offload_off)

private fun Ui.paint(row: LinearLayout, months: Int) {
    for (i in 0 until row.childCount) {
        val child = row.getChildAt(i) as? android.widget.Button ?: continue
        val on = child.tag == months
        child.background = shape(if (on) Palette.accent else Palette.paper, 10, if (on) null else Palette.border)
        child.setTextColor(if (on) Palette.paper else Palette.muted)
        child.isSelected = on
        child.contentDescription = context.getString(R.string.drive_unused_period_description, child.text) + if (on) context.getString(R.string.ui_selected) else ""
    }
}

internal class DriveDownload(private val context: Context, name: String, cancel: () -> Unit) {
    private val ui = Ui(context)
    private val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 1000
        isIndeterminate = true
        progressTintList = ColorStateList.valueOf(Palette.accent)
        indeterminateTintList = ColorStateList.valueOf(Palette.accent)
        progressBackgroundTintList = ColorStateList.valueOf(Palette.border)
    }
    private val amount = ui.text(context.getString(R.string.drive_connecting), 13, Palette.muted)
    private val dialog: PenDialog

    init {
        val body = ui.stack()
        ui.add(body, ui.text(name, 15, Palette.ink).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }, FILL, WRAP)
        ui.add(body, bar, FILL, 12, top = 12)
        ui.add(body, amount, FILL, WRAP, top = 6)
        ui.pad(body, 24, 0, 24, 4)
        dialog = PenDialog.Builder(context).setTitle(context.getString(R.string.drive_downloading)).setView(body).setCancelable(false)
            .setNegativeButton(context.getString(R.string.c_cancel)) { _, _ -> cancel() }.create()
    }

    fun show() = dialog.show()

    fun progress(done: Long, total: Long) = bar.post {
        if (total > 0) {
            bar.isIndeterminate = false
            bar.progress = (done.coerceIn(0, total) * 1000 / total).toInt()
            amount.text = "${size(done)} / ${size(total)}"
        } else amount.text = size(done)
        amount.contentDescription = context.getString(R.string.drive_qty_received, amount.text)
    }

    fun dismiss() { if (dialog.isShowing) dialog.dismiss() }

    companion object {
        fun size(bytes: Long): String = when {
            bytes < 1024 * 1024 -> "${(bytes + 1023) / 1024} KB"
            bytes < 1024L * 1024 * 1024 -> String.format(Locale.ROOT, "%.1f MB", bytes / 1048576.0)
            else -> String.format(Locale.ROOT, "%.2f GB", bytes / 1073741824.0)
        }
    }
}
