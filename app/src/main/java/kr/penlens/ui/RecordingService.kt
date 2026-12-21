package kr.penlens.ui

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.IBinder
import kr.penlens.R
import kr.penlens.audio.RecordingRuntime
import kr.penlens.audio.RecordingSessions
import kr.penlens.error.ErrorCode
import kr.penlens.error.CodedIOException

class RecordingService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            val wanted = intent.getStringExtra(EXTRA_SESSION)
            if (wanted != null && wanted != runningSessionId) return START_NOT_STICKY
            val legacy = onStopRequest
            runCatching { legacy?.invoke() }
            if (wanted != null) RecordingSessions.stopSession(wanted)
            else if (legacy == null) RecordingSessions.stopAll()
            if (legacy == null) stop(this)
            return START_NOT_STICKY
        }
        val sessionId = intent?.getStringExtra(EXTRA_SESSION)
        val note = intent?.getStringExtra(EXTRA_NOTE).orEmpty()
        val started = intent?.getLongExtra(EXTRA_STARTED, 0L)?.takeIf { it > 0 } ?: System.currentTimeMillis()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.record_notification_channel), NotificationManager.IMPORTANCE_LOW).apply {
                description = getString(R.string.record_notification_description)
                setShowBadge(false)
            })
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).setAction(OPEN_RECORDING),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 1, Intent(this, RecordingService::class.java).setAction(ACTION_STOP).putExtra(EXTRA_SESSION, sessionId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(getString(R.string.record_notification_title))
            .setContentText(note.ifBlank { "Penbrim" })
            .setWhen(started).setShowWhen(true).setUsesChronometer(true)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_square), getString(R.string.record_notification_stop), stop).build())
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
        try {
            startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            running = true
            runningSessionId = sessionId
            requested = false
            RecordingRuntime.service(false, true)
            onProtectionChanged?.invoke(true)
            if (stopWhenStarted) { stopWhenStarted = false; running = false; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
        } catch (error: Exception) {
            running = false
            requested = false
            stopWhenStarted = false
            stopSelf()
            RecordingRuntime.service(false, false, failed = true)
            onProtectionChanged?.invoke(false)
            if (sessionId != null) RecordingSessions.failSession(sessionId, CodedIOException(ErrorCode.SYS_001, getString(R.string.recording_notification_start_failed), cause = error)) else RecordingSessions.stopAll()
            onStartFailed?.invoke()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        val interrupted = running && RecordingSessions.hasAudioWork()
        running = false
        onProtectionChanged?.invoke(false)
        if (interrupted) {
            runningSessionId?.let { RecordingSessions.failSession(it, CodedIOException(ErrorCode.SYS_001, getString(R.string.recording_notification_stopped))) }
            onStartFailed?.invoke()
        }
        RecordingRuntime.service(false, false, failed = interrupted)
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "recording"
        private const val NOTIFICATION = 4107
        internal const val OPEN_RECORDING = "kr.penlens.recording.OPEN"
        private const val ACTION_STOP = "kr.penlens.recording.STOP"
        private const val EXTRA_NOTE = "note"
        private const val EXTRA_STARTED = "started"
        private const val EXTRA_SESSION = "session"
        @Volatile private var runningSessionId: String? = null

        @Volatile var onStopRequest: (() -> Unit)? = null
        @Volatile var onProtectionChanged: ((Boolean) -> Unit)? = null
        @Volatile var onStartFailed: (() -> Unit)? = null
        @Volatile var running = false
            private set
        @Volatile var requested = false
            private set
        @Volatile private var stopWhenStarted = false

        fun start(context: Context, note: String, started: Long): Boolean =
            startSession(context, note, started, RecordingSessions.currentSessionId)

        fun startSession(context: Context, note: String, started: Long, sessionId: String? = null): Boolean {
            stopWhenStarted = false
            if (!running) requested = true
            RecordingRuntime.service(requested, running)
            return runCatching {
                context.startForegroundService(Intent(context, RecordingService::class.java)
                    .putExtra(EXTRA_NOTE, note).putExtra(EXTRA_STARTED, started).putExtra(EXTRA_SESSION, sessionId))
            }.onFailure { error ->
                requested = false; RecordingRuntime.service(false, false, failed = true)
                sessionId?.let { RecordingSessions.failSession(it, CodedIOException(ErrorCode.SYS_001, context.getString(R.string.recording_notification_start_failed), cause = error)) }
                onProtectionChanged?.invoke(false)
            }.isSuccess
        }

        fun stopSession(context: Context, sessionId: String) {
            if (runningSessionId == sessionId || (requested && RecordingSessions.currentSessionId == sessionId)) stop(context)
        }

        fun stop(context: Context) {
            if (RecordingSessions.hasAudioWork()) {
                val app = context.applicationContext
                RecordingSessions.onAudioFinished = { android.os.Handler(android.os.Looper.getMainLooper()).post {
                    RecordingSessions.onAudioFinished = null
                    stop(app)
                } }
                if (RecordingSessions.hasAudioWork()) return
                RecordingSessions.onAudioFinished = null
            }
            if (requested) { stopWhenStarted = true; return }
            running = false
            onProtectionChanged?.invoke(false)
            RecordingRuntime.service(false, false)
            context.stopService(Intent(context, RecordingService::class.java))
        }
    }
}
