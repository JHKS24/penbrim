package kr.penlens.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.PowerManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.work.*
import kr.penlens.error.ErrorLog
import kr.penlens.storage.LocalNotebooks
import kr.penlens.storage.NotebookChanges
import kr.penlens.storage.PageManagement
import kr.penlens.storage.TypedBlocks
import java.io.Closeable
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

object AutoSync {
    sealed interface State {
        object WaitingForNetwork : State
        object WaitingForWifi : State
        object Off : State
        data class Idle(val lastSuccess: Long?, val waitingForClose: Int) : State {
            val waitingMessage get() = if (waitingForClose > 0) "편집 중인 노트 ${waitingForClose}권은 닫으면 동기화해요." else null
        }
        data class Pending(val notes: Int) : State
        data class Running(val done: Int, val total: Int, val uploading: Boolean, val stage: SyncStage = SyncStage.NOTES) : State
        data class Failed(val message: String, val needsReconnect: Boolean, val retryAt: Long?) : State
    }
    @Volatile var state: State = State.Off
        private set
    @Volatile var onNotesChanged: ((changedIds: Set<String>, removedIds: Set<String>) -> Unit)? = null
    private val main = Handler(Looper.getMainLooper())
    private val guard = Any()
    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "penlens-auto-scheduler").apply { isDaemon = true } }
    private val foregroundExecutor = Executors.newSingleThreadExecutor { Thread(it, "penlens-delta-sync").apply { isDaemon = true } }
    private var foregroundPass = false
    private var foregroundFailures = 0
    private var poll: ScheduledFuture<*>? = null
    private var incremental = false
    private val listeners = CopyOnWriteArraySet<(State) -> Unit>()
    private val policy = SyncPolicy()
    private val recovery = SyncRecovery()
    private lateinit var context: Context
    private lateinit var prefs: SharedPreferences
    private lateinit var connectivity: ConnectivityManager
    private lateinit var connection: SyncConnection
    private val storage by lazy { LocalNotebooks(context) }
    private val cloud by lazy { CloudNotebooks(context, storage) }
    private var hook: Closeable? = null
    private var preferenceHook: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var alarm: ScheduledFuture<*>? = null
    private var foreground = false
    private var queued = false
    private var delayed = false
    private var queuedExpedited = false
    private var running = false
    private var urgent = false
    private var event: String? = null
    private var manual = false
    private var pull = false
    private var connectionVersion = 0L
    private var blocked = false
    private var retryAt = 0L
    private var failedAt = 0L
    private var offline = false
    private var lastForeground = -FOREGROUND_MS
    private var runningSince = 0L
    val runningSeconds: Long get() = (SystemClock.elapsedRealtime() - runningSince) / 1000

    fun init(context: Context) = synchronized(guard) {
        if (this::context.isInitialized) return@synchronized
        this.context = context.applicationContext
        prefs = this.context.getSharedPreferences("auto-sync-v1", Context.MODE_PRIVATE)
        connection = SyncConnection(this.context)
        incremental = prefs.getBoolean("incremental", false)
        policy.idleMs = idleSeconds * 1000L
        prefs.getStringSet("dirty", emptySet()).orEmpty().forEach { policy.changed(it, -policy.idleMs) }
        manual = prefs.getBoolean("waitingManual", false)
        connectivity = this.context.getSystemService(ConnectivityManager::class.java)
        refreshNetwork()
        recovery.online = usable(connectivity.getNetworkCapabilities(connectivity.activeNetwork))
        connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { networkChanged(caps) }
            override fun onLost(network: Network) { networkChanged(null) }
        })
        blocked = prefs.getBoolean("blocked", false)
        retryAt = prefs.getString("retryAt", null)?.toLongOrNull() ?: 0
        offline = SyncRetry.restoredOffline(if (prefs.contains("offline")) prefs.getBoolean("offline", false) else null, blocked, retryAt)
        SyncRecovery.restored(offline, blocked, retryAt, prefs.getString("failedEvent", null), { prefs.getBoolean(it, false) },
            prefs.getBoolean("failedManual", false)).let { (failedEvent, failedManual) ->
            event = failedEvent
            manual = manual || failedManual
        }
        failedAt = prefs.getString("failedAt", null)?.toLongOrNull() ?: 0
        if (!blocked && retryWait() > 0) emit(State.Failed(
            prefs.getString("failure", null) ?: "다시 동기화할 때까지 기다려 주세요.", false, retryAt))
        hook = NotebookChanges.observe(this.context.filesDir, ::changed)
        preferenceHook = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key in CONNECTION_KEYS) connectionChanged()
        }.also { this.context.getSharedPreferences("penlens_connections_v1", Context.MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(it) }
        this.context.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_SCREEN_OFF) synchronized(guard) { stopForeground("screenOff") }
            }
        }, IntentFilter(Intent.ACTION_SCREEN_OFF), Context.RECEIVER_NOT_EXPORTED)
        timer.execute { synchronized(guard) { configure(); schedule() } }
    }

    var enabled: Boolean
        get() = synchronized(guard) { !::prefs.isInitialized || prefs.getBoolean("enabled", true) }
        set(value) = synchronized(guard) {
            check(::prefs.isInitialized) { "Call AutoSync.init first" }
            prefs.edit().putBoolean("enabled", value).apply()
            timer.execute { synchronized(guard) { configure(); schedule() } }
        }

    var allowMobileData: Boolean
        get() = prefs.getBoolean("allowMobileData", false)
        set(value) = synchronized(guard) {
            prefs.edit().putBoolean("allowMobileData", value).apply()
            refreshNetwork()
            configure(replacePeriodic = true)
            val resumed = recovery.network(usable(connectivity.getNetworkCapabilities(connectivity.activeNetwork))) && resume(online = true)
            if (resumed) { urgent = true; pull = true }
            if (!running && available(manual) && (resumed || queued || manual || event != null || (onIdle && policy.pending > 0))) {
                val delay = if (resumed || manual || event != null) 0L else ((policy.nextAt() ?: 0L) - SystemClock.elapsedRealtime()).coerceAtLeast(0)
                enqueue(replace = true, delay = delay)
            } else if (manual || event != null || (foreground && onIdle)) request(checkRemote = true)
            else schedule()
        }
    var onIdle: Boolean
        get() = prefs.getBoolean("onIdle", true)
        set(value) = setTrigger("onIdle", value)
    var onLeave: Boolean
        get() = prefs.getBoolean("leave", false)
        set(value) = setTrigger("leave", value)
    var onExit: Boolean
        get() = prefs.getBoolean("exit", false)
        set(value) = setTrigger("exit", value)
    var onScreenOff: Boolean
        get() = prefs.getBoolean("screenOff", false)
        set(value) = setTrigger("screenOff", value)
    var idleSeconds: Int
        get() = prefs.getInt("idleSeconds", 30)
        set(value) = synchronized(guard) {
            val seconds = (value / 5 * 5).coerceIn(5, 300)
            prefs.edit().putInt("idleSeconds", seconds).apply()
            policy.idleMs = seconds * 1000L
            if (queued && !running && !manual && event == null && onIdle) {
                policy.nextAt()?.let { enqueue(replace = true, delay = (it - SystemClock.elapsedRealtime()).coerceAtLeast(0)) }
            }
            schedule()
        }
    private fun setTrigger(key: String, value: Boolean) = synchronized(guard) {
        prefs.edit().putBoolean(key, value).apply()
        if (!value && event == key) event = null
        if (key == "onIdle") { configure(); startPolling() }
        schedule()
    }
    fun waitingForWifi() = SyncGate.waitForWifi
    private fun refreshNetwork() { SyncGate.waitForWifi = held(connectivity.getNetworkCapabilities(connectivity.activeNetwork)) }
    private fun held(caps: NetworkCapabilities?) = caps != null && SyncRecovery.heldForWifi(allowMobileData,
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR), caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
    private fun usable(caps: NetworkCapabilities?) = caps != null && if (connection.nearby)
        !held(caps) && (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) else SyncRecovery.usable(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED), held(caps))
    private fun networkChanged(caps: NetworkCapabilities?) = synchronized(guard) {
        val wasHeld = waitingForWifi()
        SyncGate.waitForWifi = held(caps)
        if (recovery.network(usable(caps)) && recover(online = true)) return@synchronized
        if (wasHeld == waitingForWifi()) return@synchronized
        if (waitingForWifi()) {
            if (available(manual) && (onIdle || manual || event != null)) emit(State.WaitingForWifi)
        } else if (available(manual) && (onIdle || manual || event != null)) {
            request(checkRemote = true)
        }
    }
    private fun fire(key: String) {
        if (!enabled || !prefs.getBoolean(key, false)) return
        event = key
        request(urgent = true, checkRemote = true)
    }

    fun changed(noteId: String) = synchronized(guard) {
        if (!::context.isInitialized || !NOTE_ID.matches(noteId)) return@synchronized
        policy.changed(noteId, SystemClock.elapsedRealtime())
        persistDirty()
        timer.execute { synchronized(guard) { schedule() } }
    }
    fun saved(noteId: String) = synchronized(guard) {
        if (!::context.isInitialized || !enabled || !onIdle) return@synchronized
        policy.saved(noteId)
        timer.execute { synchronized(guard) { schedule() } }
    }
    fun editorOpened(noteId: String) {
        NotebookChanges.editor(context.filesDir, noteId, true)
        synchronized(guard) { startPolling() }
    }
    fun editorClosed(noteId: String) {
        NotebookChanges.editor(context.filesDir, noteId, false)
        synchronized(guard) {
            policy.close(noteId)
            if (onIdle) request(checkRemote = true)
        }
    }
    fun appForeground() = synchronized(guard) {
        foreground = true
        configure()
        startPolling()
        val now = SystemClock.elapsedRealtime()
        if (recover(usable(connectivity.getNetworkCapabilities(connectivity.activeNetwork)))) {
            lastForeground = now
        } else if (onIdle && now - lastForeground >= FOREGROUND_MS) {
            lastForeground = now
            request(checkRemote = true)
        } else schedule()
    }
    private fun resume(online: Boolean): Boolean {
        if (!recovery.allow(offline, blocked, retryAt != 0L, available(manual) && (manual || event != null || onIdle),
                online, waitingForWifi(), SystemClock.elapsedRealtime(), running)) return false
        retryAt = 0
        prefs.edit().remove("retryAt").apply()
        alarm?.cancel(false); alarm = null
        return true
    }
    private fun recover(online: Boolean, inWorker: Boolean = false): Boolean {
        if (!resume(online)) return false
        if (inWorker) queued = false
        request(urgent = true, checkRemote = true, replace = !inWorker)
        return true
    }
    fun appBackground() = synchronized(guard) {
        stopForeground(if (context.getSystemService(PowerManager::class.java).isInteractive) "leave" else null)
    }
    fun appExit() = synchronized(guard) { stopForeground("exit") }
    private fun stopForeground(trigger: String?) {
        foreground = false
        poll?.cancel(false); poll = null
        trigger?.let(::fire)
        if (running && foregroundPass && !queued && (onIdle || manual || event != null)) enqueue()
        schedule()
    }
    fun syncNow(reason: String = "manual") = synchronized(guard) {
        blocked = false; retryAt = 0
        prefs.edit().putBoolean("blocked", false).remove("retryAt").remove("failedEvent").remove("failedManual").apply()
        request(urgent = true, checkRemote = true, manual = true)
    }
    fun connectionChanged() = synchronized(guard) {
        if (!::context.isInitialized) return@synchronized
        connectionVersion++
        incremental = false; foregroundFailures = 0
        blocked = false; retryAt = 0
        prefs.edit().putBoolean("blocked", false).remove("retryAt").remove("failedEvent").remove("failedManual").apply()
        timer.execute { synchronized(guard) { configure(); request(checkRemote = true) } }
    }
    fun observe(listener: (State) -> Unit): Closeable {
        listeners.add(listener)
        main.post { if (listener in listeners) runCatching { listener(state) } }
        return Closeable { listeners.remove(listener) }
    }

    private fun emit(value: State) {
        if (state == value) return
        if (value is State.Running && state !is State.Running) runningSince = SystemClock.elapsedRealtime()
        state = value
        main.post { notifyState(value) }
    }
    private fun notifyState(value: State) {
        listeners.forEach { listener -> runCatching { listener(value) }.onFailure { ErrorLog.swallowed(it, "AutoSync.notifyState") } }
        if (value is State.Running && state === value && foreground) {
            main.postDelayed({ if (state === value) notifyState(value) }, 1000)
        }
    }
    private fun persistDirty() { prefs.edit().putStringSet("dirty", policy.ids).apply() }
    private fun available(manual: Boolean = false) = connection.connected && (enabled || manual) && !blocked
    private fun configure(replacePeriodic: Boolean = false) {
        if (!enabled || !connection.connected || blocked) {
            WorkManager.getInstance(context).cancelUniqueWork(PERIODIC)
            alarm?.cancel(false)
            if (!blocked) emit(State.Off)
            else emit(State.Failed(prefs.getString("failure", null) ?: "설정에서 연결을 확인해 주세요.",
                prefs.getBoolean("reconnect", false), null))
            return
        }
        if (onIdle) WorkManager.getInstance(context).enqueueUniquePeriodicWork(PERIODIC,
            if (replacePeriodic) ExistingPeriodicWorkPolicy.REPLACE else ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequest.Builder(AutoSyncWorker::class.java, 15, TimeUnit.MINUTES)
                .setConstraints(network()).setInitialDelay(15, TimeUnit.MINUTES)
                .setInputData(Data.Builder().putBoolean("periodic", true).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, SyncRetry.INITIAL_MS, TimeUnit.MILLISECONDS).build())
        else WorkManager.getInstance(context).cancelUniqueWork(PERIODIC)
        if (!running && state !is State.Failed) emit(resting())
    }
    private fun startPolling() {
        poll?.cancel(false); poll = null
        if (!foreground || !incremental || !onIdle || !available()) return
        val interval = if (connection.target(connectionVersion) is WebDavConfig) 30_000L else 5_000L
        poll = timer.scheduleWithFixedDelay({ synchronized(guard) {
            if (foreground && available() && !running && (!queued || delayed)) request(checkRemote = true)
        } }, interval, interval, TimeUnit.MILLISECONDS)
    }
    private fun idle() = State.Idle(connection.lastSuccess, if (policy.nextAt() == null) policy.pending else 0)
    private fun retryWait(): Long {
        if (retryAt <= 0) return 0
        val now = System.currentTimeMillis()
        if (now < failedAt) {
            retryAt = now + (retryAt - failedAt).coerceIn(0, MAX_RETRY_WAIT_MS); failedAt = now
            prefs.edit().putString("retryAt", retryAt.toString()).putString("failedAt", failedAt.toString()).apply()
        }
        return (retryAt - now).coerceIn(0, MAX_RETRY_WAIT_MS)
    }
    private fun schedule() {
        alarm?.cancel(false); alarm = null
        if (!available(manual) || running) return
        val next = if (onIdle) policy.nextAt() else null
        if (state !is State.Failed) emit(resting(next))
        if (next == null) return
        val delay = maxOf(next - SystemClock.elapsedRealtime(), retryWait(), 0)
        if (!foreground) { if (!queued) enqueue(delay = delay); return }
        alarm = timer.schedule({ synchronized(guard) { request() } }, delay, TimeUnit.MILLISECONDS)
    }
    private fun resting(next: Long? = if (onIdle) policy.nextAt() else null): State = when {
        manual && connectivity.activeNetwork == null -> State.WaitingForNetwork
        next == null -> if (waitingForWifi() && (onIdle || manual || event != null)) State.WaitingForWifi else idle()
        waitingForWifi() -> State.WaitingForWifi
        else -> State.Pending(policy.pending)
    }
    private fun request(urgent: Boolean = false, checkRemote: Boolean = false, manual: Boolean = false, replace: Boolean = false) {
        if (!available(manual || this.manual)) { if (!blocked) emit(State.Off); return }
        if (!manual && !this.manual && event == null && !onIdle) return
        this.urgent = this.urgent || urgent
        this.manual = this.manual || manual
        pull = pull || checkRemote
        if (!pull && !this.manual && event == null && policy.nextAt()?.let { it > SystemClock.elapsedRealtime() } == true) { schedule(); return }
        val disconnected = this.manual && connectivity.activeNetwork == null
        if (disconnected || waitingForWifi()) {
            emit(if (disconnected) State.WaitingForNetwork else State.WaitingForWifi)
            if (this.manual) prefs.edit().putBoolean("waitingManual", true).apply()
            if (!running && (!queued || (urgent && !queuedExpedited)) && (this.manual || event != null || policy.pending > 0))
                enqueue(replace = queued)
            return
        }
        if (running) return
        if (queued) {
            if ((urgent && !queuedExpedited || pull && delayed) && retryWait() == 0L) enqueue(replace = true)
            return
        }
        if (!this.manual && retryWait() > 0) {
            alarm?.cancel(false)
            alarm = timer.schedule({ synchronized(guard) { request() } }, retryWait(), TimeUnit.MILLISECONDS)
            return
        }
        if (foreground && incremental && foregroundFailures < 3) {
            val online = connectivity.getNetworkCapabilities(connectivity.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            if (online) {
                if (replace) { WorkManager.getInstance(context).cancelUniqueWork(ONCE); delayed = false; queuedExpedited = false }
                queued = true
                foregroundExecutor.execute {
                    synchronized(guard) { foregroundPass = true }
                    try { perform(explicit = false, immediate = false, periodic = false, attempt = foregroundFailures, direct = true) }
                    finally { synchronized(guard) { foregroundPass = false } }
                }
                return
            }
        }
        enqueue(replace = replace)
    }
    private fun enqueue(replace: Boolean = false, delay: Long = 0) {
        queued = true
        delayed = delay > 0
        queuedExpedited = urgent
        val request = OneTimeWorkRequest.Builder(AutoSyncWorker::class.java).setConstraints(network())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, SyncRetry.INITIAL_MS, TimeUnit.MILLISECONDS)
            .setInputData(Data.Builder().putBoolean("manual", manual).putBoolean("urgent", urgent).putString("event", event).build())
        if (delay > 0) request.setInitialDelay(delay, TimeUnit.MILLISECONDS)
        else if (urgent) request.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        WorkManager.getInstance(context).enqueueUniqueWork(ONCE,
            if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.APPEND_OR_REPLACE, request.build())
    }
    private fun network() = Constraints.Builder().setRequiredNetworkType(if (allowMobileData) NetworkType.CONNECTED else NetworkType.UNMETERED).build()

    internal enum class Outcome { DONE, RETRY, BLOCKED, YIELDED }
    internal fun perform(explicit: Boolean, immediate: Boolean, periodic: Boolean, attempt: Int, workerEvent: String? = null,
                         direct: Boolean = false): Outcome = SyncGate.background pass@{
        val batch: Map<String, SyncPolicy.Ticket>
        val version: Long
        val excluded: Set<String>
        val showCheck: Boolean
        val passEvent: String?
        val passManual: Boolean
        synchronized(guard) {
            if (!periodic) { queued = false; queuedExpedited = false; delayed = false }
            if (!available(explicit || manual)) return@pass Outcome.DONE
            if (immediate && event == null && workerEvent != null && prefs.getBoolean(workerEvent, false)) event = workerEvent
            if (!explicit && !manual && event == null && !onIdle) return@pass Outcome.DONE
            refreshNetwork()
            if (waitingForWifi()) {
                if (explicit) manual = true
                if (manual) prefs.edit().putBoolean("waitingManual", true).apply()
                emit(State.WaitingForWifi)
                return@pass Outcome.RETRY
            }
            if (!explicit && !manual && retryWait() > 0) { schedule(); return@pass Outcome.DONE }
            val now = SystemClock.elapsedRealtime()
            val forced = explicit || manual || event != null
            val selected = policy.eligible(now, forced)
            if (!pull && !periodic && !forced && selected.isEmpty() && policy.nextAt()?.let { it > now } == true) { schedule(); return@pass Outcome.DONE }
            running = true
            version = connectionVersion
            excluded = policy.ids - selected
            batch = policy.begin(selected, now)
            passEvent = event
            passManual = explicit || manual
            event = null
            showCheck = explicit || manual || connection.lastSuccess == null || batch.isNotEmpty()
            urgent = false; manual = false; pull = false
            if (showCheck) emit(State.Running(0, 0, false, SyncStage.CHECK))
        }
        var shown = showCheck
        var lastCheck = 0L
        var outcome = Outcome.DONE
        var retryOffline = false
        var before: Set<String>? = null
        var beforeTrash: Set<String> = emptySet()
        val received = mutableSetOf<String>()
        val refreshed = mutableSetOf<String>()
        try {
            SyncGate.checkpoint()
            val target = connection.target(version) ?: return@pass Outcome.DONE
            val result = cloud.syncAutomatic(target, excluded, { received.addAll(it) }, beforeSync = {
                DeltaStore.recover(context, storage)
                val books = storage.notebooks()
                before = books.mapTo(mutableSetOf()) { it.id } - storage.recoveryCopies().keys
                beforeTrash = storage.regularTrash().keys
                PageManagement(context, storage, TypedBlocks(context)).recover()
            }, stage = { next ->
                if (next == SyncStage.RESUME || next == SyncStage.CLEANUP) shown = true
                if (shown) emit(State.Running(0, 0, false, next))
            }, checked = { done, total ->
                if (shown) {
                    val now = SystemClock.elapsedRealtime()
                    if (done == total || now - lastCheck >= 150L) {
                        lastCheck = now
                        emit(State.Running(done, total, false, SyncStage.CHECK))
                    }
                }
            }, onOpenUpdate = { id ->
                refreshed += id
                main.post { onNotesChanged?.invoke(setOf(id), emptySet()) }
            }) { done, total, uploading ->
                shown = true
                lastCheck = 0L
                emit(State.Running(done, total, uploading))
            }
            val now = System.currentTimeMillis()
            synchronized(guard) {
                if (version != connectionVersion) {
                    urgent = true; pull = true
                    if (state is State.Running) emit(resting())
                    return@pass Outcome.DONE
                }
                val transferred = result.trashChanged || result.uploaded + result.added + result.updated + result.removed + result.conflicts > 0
                if (result.failed.isEmpty() && (showCheck || transferred)) {
                    connection.succeeded(target, now)
                    prefs.edit().putString("last", now.toString()).apply()
                }
                if (passManual && !manual && prefs.contains("waitingManual")) prefs.edit().remove("waitingManual").apply()
                if (incremental != result.incremental) {
                    incremental = result.incremental
                    prefs.edit().putBoolean("incremental", incremental).apply()
                }
                foregroundFailures = 0
                startPolling()
                policy.complete(batch, if (result.incremental) result.heldUploads else result.deferred,
                    failed = result.failed.keys, now = SystemClock.elapsedRealtime())
                if (batch.isNotEmpty() || result.failed.isNotEmpty()) persistDirty()
                if (retryAt != 0L || blocked || offline) prefs.edit().putBoolean("blocked", false).remove("retryAt").remove("offline")
                    .remove("failedEvent").remove("failedManual").apply()
                retryAt = 0
                offline = false
                val issue = result.failed.values.firstOrNull()
                if (issue != null) emit(State.Failed(issue, false, now + ((policy.nextAt() ?: 0) - SystemClock.elapsedRealtime()).coerceAtLeast(0)))
                else emit(if (policy.pending > 0 && policy.nextAt() != null) State.Pending(policy.pending) else idle())
            }
        } catch (_: SyncGate.Yield) {
            outcome = Outcome.YIELDED
            synchronized(guard) {
                if (event == null) event = passEvent
                manual = manual || passManual
                urgent = true; pull = true
                emit(if (waitingForWifi()) State.WaitingForWifi else State.Pending(policy.pending))
            }
        } catch (error: InterruptedException) {
            outcome = Outcome.RETRY
            synchronized(guard) { emit(State.Pending(policy.pending)) }
            throw error
        } catch (error: Exception) {
            val failure = SyncRetry.failure(error, attempt, System.currentTimeMillis(), incremental)
            synchronized(guard) {
                if (version != connectionVersion) {
                    urgent = true; pull = true
                    if (state is State.Running) emit(resting())
                    return@pass Outcome.DONE
                }
                blocked = failure.retryAt == null
                retryAt = failure.retryAt ?: 0
                failedAt = System.currentTimeMillis()
                offline = SyncRetry.retryable(error)
                retryOffline = offline && !blocked
                prefs.edit().putBoolean("blocked", blocked).putBoolean("offline", offline).putString("failure", failure.message)
                    .putString("failedEvent", passEvent).putBoolean("failedManual", passManual)
                    .putBoolean("reconnect", failure.needsReconnect).putString("retryAt", failure.retryAt?.toString())
                    .putString("failedAt", failedAt.toString()).apply()
                emit(State.Failed(failure.message, failure.needsReconnect, failure.retryAt))
                outcome = if (blocked) Outcome.BLOCKED else Outcome.RETRY
                if (blocked) configure()
            }
        } finally {
            try {
                before?.let { prior ->
                    val after = storage.notebooks().map { it.id }.toSet() - storage.recoveryCopies().keys
                    val afterTrash = storage.regularTrash().keys
                    val removed = (prior - after) + (afterTrash - beforeTrash)
                    val changed = ((received - refreshed + (after - prior) + (beforeTrash - afterTrash)).intersect(after)) - removed
                    if (changed.isNotEmpty() || removed.isNotEmpty()) {
                        main.post { onNotesChanged?.invoke(changed, removed) }
                    }
                }
            } catch (error: Exception) {
                if (error is InterruptedException) Thread.currentThread().interrupt()
                ErrorLog.swallowed(error, "AutoSync.notifyChanges")
            } finally {
                synchronized(guard) {
                    running = false
                    if (outcome == Outcome.YIELDED) {
                        queued = false
                        if (foreground && incremental) timer.execute { synchronized(guard) { request(urgent = true, checkRemote = true) } }
                        else enqueue()
                    }
                    if (outcome == Outcome.RETRY) {
                        if (event == null) event = passEvent
                        manual = manual || passManual
                    }
                    if (outcome == Outcome.RETRY && !periodic) {
                        if (foregroundPass) {
                            foregroundFailures++; queued = false
                            if (foregroundFailures >= 3 || !foreground) enqueue() else {
                                alarm?.cancel(false)
                                alarm = timer.schedule({ synchronized(guard) { request(checkRemote = true) } },
                                    retryWait(), TimeUnit.MILLISECONDS)
                            }
                        } else queued = true
                    }
                    if (outcome == Outcome.DONE && available(manual)) {
                        if (pull || manual || (urgent && policy.nextAt() != null)) request() else schedule()
                    } else if (outcome == Outcome.DONE && !blocked) emit(State.Off)
                    if (recovery.finished(retryOffline) && recover(usable(connectivity.getNetworkCapabilities(connectivity.activeNetwork)),
                            inWorker = !direct && !periodic) && !direct && !periodic) outcome = Outcome.DONE
                }
            }
        }
        outcome
    }

    private const val ONCE = "penlens-auto-once-v1"
    private const val PERIODIC = "penlens-auto-periodic-v1"
    private const val FOREGROUND_MS = 60_000L
    private const val MAX_RETRY_WAIT_MS = 86_400_000L
    private val NOTE_ID = Regex("[A-Za-z0-9_-]{1,80}")
    private val CONNECTION_KEYS = setOf("pref.nearby.pin", "secret.nearby.mac",
        "pref.webdav.url", "pref.webdav.user", "secret.webdav.password")
}
