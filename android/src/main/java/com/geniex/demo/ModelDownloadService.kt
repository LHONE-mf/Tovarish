package com.geniex.demo

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import com.geniex.demo.bean.ModelData
import com.geniex.sdk.ModelManagerWrapper
import com.geniex.sdk.bean.HubSource
import com.geniex.sdk.bean.ModelPullInput
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class ModelDownloadService : Service() {
    data class Status(val busy: Boolean = false, val stopping: Boolean = false,
        val timedOut: Boolean = false, val model: ModelData? = null, val text: String = "",
        val percent: Int? = null, val error: Boolean = false) {
        val name: String get() = model?.displayName.orEmpty()
    }
    companion object {
        private val mutable = MutableStateFlow(Status())
        val state = mutable.asStateFlow()
        private const val PENDING = "pending"
        private fun preferences(context: Context) =
            context.getSharedPreferences("model_download", Context.MODE_PRIVATE)

        private fun key(model: ModelData) =
            listOf(model.id, model.modelName, model.runtime, model.chipset).joinToString("|")

        suspend fun recover(context: Context, models: List<ModelData>) {
            if (mutable.value.model != null) return
            val prefs = preferences(context)
            val pending = prefs.getString(PENDING, null) ?: return
            val model = models.firstOrNull { key(it) == pending } ?: return
            val installed = withContext(Dispatchers.IO) {
                runCatching { ModelManagerWrapper.getPaths(model.modelName) != null }.getOrDefault(false)
            }
            if (mutable.value.model != null || prefs.getString(PENDING, null) != pending) return
            if (installed) prefs.edit().remove(PENDING).apply()
            else mutable.value = Status(model = model, text = "Download interrupted. Tap Retry to continue.", error = true)
        }

        fun begin(context: Context, model: ModelData) {
            if (mutable.value.busy) return
            preferences(context).edit().putString(PENDING, key(model)).apply()
            mutable.value = Status(busy = true, model = model, text = "Connecting…")
            try {
                context.startForegroundService(Intent(context, ModelDownloadService::class.java))
            } catch (e: Exception) {
                mutable.value = Status(model = model, text = "Cannot start download: " + e.javaClass.simpleName, error = true)
            }
        }
        fun pause(context: Context) {
            if (!mutable.value.busy || mutable.value.stopping) return
            try {
                context.startService(Intent(context, ModelDownloadService::class.java).setAction("pause"))
            } catch (e: Exception) {
                mutable.value = mutable.value.copy(text = "Cannot request pause: " + e.javaClass.simpleName)
            }
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var task: Job? = null
    private var wake: PowerManager.WakeLock? = null
    private lateinit var notifications: NotificationManager
    private val channel = "model_downloads"
    private val notificationId = 4201
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate()
        notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(channel, "Model downloads", NotificationManager.IMPORTANCE_LOW))
    }
    private fun notification(): Notification {
        val status = mutable.value
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, channel)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(status.name.ifEmpty { "Tovarish download" })
            .setContentText(if (status.stopping) "Stopping…" else status.text.lineSequence().firstOrNull().orEmpty())
            .setProgress(100, status.percent ?: 0, status.percent == null)
            .setOnlyAlertOnce(true).setOngoing(true).setContentIntent(open).build()
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "pause") {
            if (task?.isCompleted == false && !mutable.value.stopping) {
                mutable.value = mutable.value.copy(stopping = true, text = "Stopping download…")
                val previous = task
                previous?.cancel()
                scope.launch {
                    if (withTimeoutOrNull(3000L) { previous?.join(); true } != true && mutable.value.busy) {
                        mutable.value = mutable.value.copy(timedOut = true, text = "Native download still stopping. Reopen app settings if needed.")
                    }
                }
            }
            return START_NOT_STICKY
        }
        if (task?.isCompleted == false) return START_NOT_STICKY
        startForeground(notificationId, notification())
        val model = mutable.value.model
        if (model == null || !mutable.value.busy) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        task = scope.launch(start = CoroutineStart.LAZY) {
            var outcome = Status(model = model, text = "Download interrupted; tap Download to retry.", error = true)
            var monitor: Job? = null
            var installed = false
            try {
                wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tovarish:model_download")
                wake?.acquire(2 * 60 * 60 * 1000L)
                if (ModelManagerWrapper.getPaths(model.modelName) != null) {
                    installed = true
                    outcome = Status(model = model, text = "Model already downloaded.")
                    return@launch
                }
                val hub = runCatching { HubSource.valueOf(model.hub ?: "AUTO") }.getOrDefault(HubSource.AUTO)
                val archiveRoot = java.io.File(filesDir, "qairt-transfers")
                val isQairt = model.runtime == "qairt"
                val input = if (isQairt) {
                    val extracted = QairtArchiveDownloader.prepare(archiveRoot, model) { done, total, phase ->
                        withContext(Dispatchers.Main) {
                            val fraction = total?.takeIf { it > 0 }?.let { (100.0 * done / it).toInt().coerceIn(0, 100) }
                            val amount = String.format(java.util.Locale.US, "%.1f MB", done / 1e6)
                            mutable.value = mutable.value.copy(text = phase + " · " + amount, percent = fraction)
                            notifications.notify(notificationId, notification())
                        }
                    }
                    ModelPullInput(model_name = model.modelName, hub = HubSource.LOCALFS, local_path = extracted.absolutePath)
                } else {
                    ModelPullInput(model_name = model.modelName, precision = model.quant, hub = hub,
                        chipset = model.chipset, display_name = model.aiHubDisplayName)
                }
                val meter = DownloadMeter()
                val started = SystemClock.elapsedRealtime()
                val initialRx = android.net.TrafficStats.getUidRxBytes(android.os.Process.myUid())
                var lastCallback = started
                var sdkText = if (isQairt) "Importing verified archive into GenieX…" else "Waiting for SDK progress…"
                var percent: Int? = null
                monitor = launch {
                    while (true) {
                        val now = SystemClock.elapsedRealtime()
                        val rx = android.net.TrafficStats.getUidRxBytes(android.os.Process.myUid())
                        val traffic = if (initialRx >= 0 && rx >= initialRx)
                            String.format(java.util.Locale.US, "%.1f MB app traffic", (rx-initialRx)/1e6) else "App traffic unavailable"
                        if (!mutable.value.stopping) {
                            mutable.value = Status(busy = true, model = model, percent = percent,
                                text = sdkText + "\n" + traffic + "\nSDK update: " + ((now-lastCallback)/1000) + "s ago")
                            notifications.notify(notificationId, notification())
                        }
                        delay(1000)
                    }
                }
                ModelManagerWrapper.pullFlow(input).collect { event ->
                    when (event) {
                        is ModelManagerWrapper.PullEvent.Progress -> {
                            val done = event.files.sumOf { it.downloaded_bytes.coerceAtLeast(0L) }
                            val total = if (event.files.isNotEmpty() && event.files.all { it.total_bytes > 0L })
                                event.files.sumOf { it.total_bytes } else null
                            val progress = meter.update(done, total, SystemClock.elapsedRealtime())
                            sdkText = (if (isQairt) "Importing verified archive\n" else "") + progress.text
                            percent = progress.percent
                            lastCallback = SystemClock.elapsedRealtime()
                        }
                        is ModelManagerWrapper.PullEvent.Completed -> {
                            if (ModelManagerWrapper.getPaths(model.modelName) == null) {
                                outcome = Status(model = model, text = "Import completed but model registration is missing.", error = true)
                            } else {
                                if (isQairt) withContext(Dispatchers.IO) { QairtArchiveDownloader.cleanup(archiveRoot, model) }
                                installed = true
                                outcome = Status(model = model, text = "Model downloaded.")
                            }
                        }
                        is ModelManagerWrapper.PullEvent.Error -> {
                            outcome = Status(model = model, text = "Download failed (code " + event.code + "). Tap Download to retry.", error = true)
                        }
                    }
                }
            } catch (e: CancellationException) {
                outcome = Status(model = model, text = "Download stopped. Tap Download to continue.")
                throw e
            } catch (e: Exception) {
                outcome = Status(model = model, text = "Download failed: " + (e.message ?: e.javaClass.simpleName).take(240), error = true)
            } finally {
                monitor?.cancel()
                wake?.let { if (it.isHeld) it.release() }
                wake = null
                if (installed) preferences(this@ModelDownloadService).edit().remove(PENDING).apply()
                mutable.value = outcome
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        task?.start()
        return START_NOT_STICKY
    }
    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
