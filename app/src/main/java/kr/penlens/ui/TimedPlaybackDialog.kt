package kr.penlens.ui

import android.app.Activity
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.Locale
import kr.penlens.R
import kr.penlens.assist.RecordingTimeline

internal object TimedPlaybackDialog {
    interface Handle : AutoCloseable { fun seek(ms: Long) }

    fun show(activity: Activity, recording: File, displayNumber: (Int) -> Int,
             onPosition: (Long, Long) -> Unit = { _, _ -> }, onClosed: () -> Unit = {},
             onAnchor: (RecordingTimeline.Anchor) -> Unit): Handle {
        val main = Handler(Looper.getMainLooper())
        val player = MediaPlayer()
        val viewport = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (activity.resources.displayMetrics.density * 20f).toInt()
            setPadding(padding, 0, padding, 0)
        }
        val label = TextView(activity).apply { setText(R.string.playback_loading) }
        val seek = SeekBar(activity).apply { contentDescription = activity.getString(R.string.playback_seek); isEnabled = false }
        viewport.addView(label)
        viewport.addView(seek)
        val dialog = PenDialog.Builder(activity).setTitle(recording.name).setWidth(PenDialog.ROOMY).setView(viewport)
            .setNegativeButton(activity.getString(R.string.c_close), null).setPositiveButton(activity.getString(R.string.playback_pause), null).create()
        var disposed = false
        var ready = false
        var scrubbing = false
        var waitingSeekUntil = 0L
        var duration = 0
        var lastAnchor: RecordingTimeline.Anchor? = null
        var anchors = emptyList<RecordingTimeline.Anchor>()
        var interactive = true

        fun clock(ms: Int) = String.format(Locale.ROOT, "%d:%02d", ms / 60_000, ms / 1_000 % 60)
        fun paint(ms: Int, send: Boolean) {
            if (disposed) return
            runCatching { onPosition(ms.toLong(), duration.toLong()) }
            val anchor = RecordingTimeline.at(anchors, ms.toLong())
            val elapsed = "${clock(ms)} / ${clock(duration)}"
            label.text = when {
                anchor != null -> activity.getString(R.string.playback_time_page, elapsed, displayNumber(anchor.page))
                anchors.isEmpty() -> activity.getString(R.string.playback_time_no_ink, elapsed)
                else -> elapsed
            }
            if (send && anchor != lastAnchor) {
                lastAnchor = anchor
                if (anchor != null) runCatching { onAnchor(anchor) }
            }
        }
        val tick = object : Runnable {
            override fun run() {
                if (disposed || !ready) return
                if (!scrubbing && android.os.SystemClock.elapsedRealtime() >= waitingSeekUntil) {
                    val position = runCatching { player.currentPosition }.getOrDefault(seek.progress).coerceIn(0, duration)
                    seek.progress = position
                    paint(position, true)
                }
                main.postDelayed(this, 200)
            }
        }
        fun release() {
            if (disposed) return
            disposed = true
            main.removeCallbacks(tick)
            runCatching { player.release() }
            runCatching { onClosed() }
        }
        fun fail() {
            if (disposed) return
            Toast.makeText(activity, R.string.playback_failed, Toast.LENGTH_SHORT).show()
            dialog.dismiss()
            release()
        }

        dialog.setOnDismissListener { release() }
        dialog.setCanceledOnTouchOutside(false)
        dialog.show()
        dialog.window?.apply {
            addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setGravity(Gravity.BOTTOM)
        }
        val play = dialog.getButton(PenDialog.BUTTON_POSITIVE).apply { isEnabled = false }
        play.setOnClickListener {
            if (ready && !disposed) runCatching {
                if (player.isPlaying) { player.pause(); play.setText(R.string.ui_play) }
                else {
                    if (seek.progress >= duration) {
                        lastAnchor = null
                        player.seekTo(0)
                    }
                    player.start()
                    play.setText(R.string.playback_pause)
                }
            }.onFailure { fail() }
        }

        fun finishSeek(ms: Int) {
            if (!ready || disposed) return
            waitingSeekUntil = android.os.SystemClock.elapsedRealtime() + 1500L
            runCatching { player.seekTo(ms.toLong(), MediaPlayer.SEEK_CLOSEST) }.onFailure { fail() }
            paint(ms, true)
        }
        fun jump(ms: Int) {
            if (!ready || disposed) return
            val at = ms.coerceIn(0, duration)
            interactive = false; seek.progress = at; interactive = true
            finishSeek(at)
            if (!disposed && !player.isPlaying) runCatching { player.start(); play.setText(R.string.playback_pause) }.onFailure { fail() }
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) { scrubbing = true }
            override fun onStopTrackingTouch(bar: SeekBar) { scrubbing = false; finishSeek(bar.progress) }
            override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                if (!fromUser || !interactive) return
                if (scrubbing) paint(value, false) else finishSeek(value)
            }
        })
        try {
            player.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            player.setDataSource(recording.absolutePath)
            player.setOnPreparedListener {
                if (disposed) return@setOnPreparedListener
                duration = runCatching { it.duration }.getOrDefault(0).coerceAtLeast(0)
                if (duration <= 0) { fail(); return@setOnPreparedListener }
                ready = true
                seek.max = duration
                seek.isEnabled = true
                play.isEnabled = true
                runCatching { it.start() }.onFailure { fail() }
                main.post(tick)
            }
            player.setOnSeekCompleteListener { waitingSeekUntil = 0L }
            player.setOnCompletionListener {
                if (!disposed) {
                    interactive = false
                    seek.progress = duration
                    interactive = true
                    play.setText(R.string.ui_play)
                    paint(duration, true)
                }
            }
            player.setOnErrorListener { _, _, _ -> fail(); true }
            player.prepareAsync()
            Thread({
                val loaded = RecordingTimeline.read(recording)
                main.post { if (!disposed) anchors = loaded }
            }, "penlens-recording-anchors").apply { isDaemon = true }.start()
        } catch (_: Exception) { fail() }
        return object : Handle {
            override fun seek(ms: Long) {
                val go = { jump(ms.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()) }
                if (Looper.myLooper() == Looper.getMainLooper()) go() else main.post { go() }
            }
            override fun close() {
                val end = { if (!disposed) { dialog.dismiss(); release() } }
                if (Looper.myLooper() == Looper.getMainLooper()) end() else main.post { end() }
            }
        }
    }
}
