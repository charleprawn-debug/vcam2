package com.vcam.service

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.vcam.R
import com.vcam.ui.MainActivity
import com.vcam.utils.CameraInjector
import com.vcam.utils.CameraSystemLogCollector
import com.vcam.utils.DiagnosticLog
import com.vcam.utils.MediaSlotManager
import com.vcam.utils.RootManager
import com.vcam.utils.VcplaxEngine
import kotlinx.coroutines.*
import org.json.JSONObject
import android.util.Base64
import java.io.File
import java.io.FileOutputStream

class VCamService : Service() {

    companion object {
        const val ACTION_START          = "com.vcam.ACTION_START"
        const val ACTION_STOP           = "com.vcam.ACTION_STOP"
        const val ACTION_ENABLE_LINK    = "com.vcam.ACTION_ENABLE_LINK"
        const val ACTION_DISABLE_LINK   = "com.vcam.ACTION_DISABLE_LINK"
        const val ACTION_START_BRIDGE  = "com.vcam.ACTION_START_BRIDGE"
        const val ACTION_BRIDGE_FRAME = "com.vcam.ACTION_BRIDGE_FRAME"
        const val ACTION_INJECTION_STATE = "com.vcam.ACTION_INJECTION_STATE"
        const val EXTRA_STATE_ACTIVE   = "extra_state_active"
        const val EXTRA_STATE_ENGINE   = "extra_state_engine"
        const val EXTRA_STATE_ERROR    = "extra_state_error"
        const val EXTRA_FRAME_PATH    = "extra_frame_path"
        const val EXTRA_MEDIA_URI       = "extra_media_uri"
        const val EXTRA_MEDIA_PATH      = "extra_media_path"
        const val EXTRA_TARGET_PACKAGE  = "extra_target_package"
        const val EXTRA_TARGET_NAME     = "extra_target_name"
        const val EXTRA_IS_VIDEO        = "extra_is_video"
        const val EXTRA_ROTATION        = "extra_rotation"
        const val EXTRA_SLOT            = "extra_slot"

        private const val CHANNEL_ID      = "vcam_channel"
        private const val NOTIFICATION_ID = 1001

        @Volatile
        var isActive: Boolean = false
            private set
    }

    private val serviceScope = CoroutineScope(Dispatchers.IO + Job())
    private var injector: CameraInjector? = null
    private var connectServer: ConnectServer? = null
    private var bridgeInjectionStarted = false
    private var bridgeFrameCount = 0L
    private val bridgeFrameFile: File
        get() = File(cacheDir, "bridg/obs_frame.jpg")

    /** Receives rotation / mirror / slot / zoom / scale / pan commands from FloatWindowService */
    private val controlReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val extras = intent.extras?.keySet()?.sorted()?.joinToString { key -> "$key=${intent.extras?.get(key)}" }.orEmpty()
            DiagnosticLog.info("VCamService", "Control broadcast action=${intent.action}; extras=${DiagnosticLog.sanitize(extras)}")
            when (intent.action) {
                FloatWindowService.ACTION_ROTATE -> {
                    val r = intent.getIntExtra("rotation", 0)
                    injector?.rotation = r
                    VcplaxEngine.setRotation(r)
                }
                FloatWindowService.ACTION_MIRROR -> {
                    val m = intent.getBooleanExtra("mirror", false)
                    injector?.mirror = m
                    VcplaxEngine.setMirror(m)
                }
                FloatWindowService.ACTION_SWITCH_SLOT -> {
                    val slot = intent.getIntExtra(FloatWindowService.EXTRA_SLOT, 1)
                    switchToSlot(slot)
                }
                FloatWindowService.ACTION_STOP_VCAM -> {
                    stopInjection()
                    bridgeInjectionStarted = false
                    isActive = false
                    stopFloatWindow()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
                FloatWindowService.ACTION_ZOOM_IN,
                FloatWindowService.ACTION_ZOOM_OUT -> {
                    val zoom = intent.getFloatExtra(FloatWindowService.EXTRA_ZOOM_FACTOR, 1f)
                    injector?.zoomFactor = zoom
                }
                FloatWindowService.ACTION_SCALE_UP,
                FloatWindowService.ACTION_SCALE_DOWN -> {
                    val scale = intent.getFloatExtra(FloatWindowService.EXTRA_SCALE_FACTOR, 1f)
                    injector?.frameFillScale = scale
                }
                FloatWindowService.ACTION_PAN_UP,
                FloatWindowService.ACTION_PAN_DOWN,
                FloatWindowService.ACTION_PAN_LEFT,
                FloatWindowService.ACTION_PAN_RIGHT -> {
                    injector?.panX = intent.getIntExtra(FloatWindowService.EXTRA_PAN_X, 0)
                    injector?.panY = intent.getIntExtra(FloatWindowService.EXTRA_PAN_Y, 0)
                }
                FloatWindowService.ACTION_PAN_RESET -> {
                    injector?.zoomFactor     = 1f
                    injector?.frameFillScale = 1f
                    injector?.panX           = 0
                    injector?.panY           = 0
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        DiagnosticLog.initialize(this)
        DiagnosticLog.info("VCamService", "Service created")
        CameraSystemLogCollector.start()
        createNotificationChannel()
        val filter = IntentFilter().apply {
            addAction(FloatWindowService.ACTION_ROTATE)
            addAction(FloatWindowService.ACTION_MIRROR)
            addAction(FloatWindowService.ACTION_SWITCH_SLOT)
            addAction(FloatWindowService.ACTION_STOP_VCAM)
            addAction(FloatWindowService.ACTION_ZOOM_IN)
            addAction(FloatWindowService.ACTION_ZOOM_OUT)
            addAction(FloatWindowService.ACTION_SCALE_UP)
            addAction(FloatWindowService.ACTION_SCALE_DOWN)
            addAction(FloatWindowService.ACTION_PAN_UP)
            addAction(FloatWindowService.ACTION_PAN_DOWN)
            addAction(FloatWindowService.ACTION_PAN_LEFT)
            addAction(FloatWindowService.ACTION_PAN_RIGHT)
            addAction(FloatWindowService.ACTION_PAN_RESET)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(controlReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(controlReceiver, filter)
        }

        // Start ConnectServer if link was previously enabled
        if (ConnectServer.isEnabled(this)) startConnectServer()
    }

    override fun onDestroy() {
        DiagnosticLog.info("VCamService", "Service destroyed; injectorPresent=${injector != null}; bridge=$bridgeInjectionStarted")
        isActive = false
        try { unregisterReceiver(controlReceiver) } catch (_: Exception) {}
        stopInjection()
        stopFloatWindow()
        stopConnectServer()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        DiagnosticLog.info("VCamService", "onStartCommand action=${intent?.action ?: "<null/sticky restart>"}; startId=$startId; flags=$flags")
        when (intent?.action) {
            ACTION_START -> {
                val mediaPath: String? = intent.getStringExtra(EXTRA_MEDIA_PATH)
                    ?: intent.getStringExtra(EXTRA_MEDIA_URI)?.let { uriStr ->
                        try {
                            val uri = Uri.parse(uriStr)
                            val isVideo = intent.getBooleanExtra(EXTRA_IS_VIDEO, false)
                            val tmp = copyUriToFile(uri, if (isVideo) "vcam_input.mp4" else "vcam_input.jpg")
                            tmp?.absolutePath
                        } catch (_: Exception) { null }
                    }

                if (mediaPath == null) return START_NOT_STICKY

                val targetPackage = intent.getStringExtra(EXTRA_TARGET_PACKAGE)
                val targetName    = intent.getStringExtra(EXTRA_TARGET_NAME) ?: "All Apps"
                val isVideo       = intent.getBooleanExtra(EXTRA_IS_VIDEO, false)
                val initialSlot   = intent.getIntExtra(EXTRA_SLOT, 1)
                val initialRot    = intent.getIntExtra(
                    EXTRA_ROTATION,
                    MediaSlotManager.getSlotRotation(this, initialSlot)
                )

                isActive = true
                startForegroundCompat(buildNotification(targetName, isVideo, "Setting up…"))
                serviceScope.launch { startInjection(mediaPath, targetPackage, targetName, isVideo, initialRot) }

                if (Settings.canDrawOverlays(this)) startFloatWindow(targetName, isVideo)
            }
            ACTION_STOP -> {
                stopInjection()
                bridgeInjectionStarted = false
                isActive = false
                stopFloatWindow()
                stopConnectServer()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            ACTION_ENABLE_LINK -> {
                ConnectServer.setEnabled(this, true)
                startConnectServer()
                startForegroundCompat(
                    buildNotification("OBS Bridge", false, "Waiting for Bridg frames…")
                )
            }
            ACTION_DISABLE_LINK -> {
                ConnectServer.setEnabled(this, false)
                stopConnectServer()
                if (bridgeInjectionStarted) {
                    stopInjection()
                    bridgeInjectionStarted = false
                    isActive = false
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else if (injector == null) {
                    // If Bridg was enabled but no first frame arrived yet,
                    // release the foreground service notification as well.
                    isActive = false
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
            ACTION_START_BRIDGE -> {
                // Ensure the ConnectServer is running so Bridg frames can
                // arrive, then auto-start injection on the first frame.
                ConnectServer.setEnabled(this, true)
                startConnectServer()
                isActive = true
                startForegroundCompat(
                    buildNotification("OBS Bridge", false, "Waiting for Bridg frames…")
                )
                // Ensure the bridge frame file exists so the live-stream
                // loop can start immediately; it shows nothing until the
                // first real OBS frame arrives and is written to the file.
                bridgeFrameFile.parentFile?.mkdirs()
                if (!bridgeFrameFile.exists()) bridgeFrameFile.createNewFile()
                startBridgeInjection()
                if (Settings.canDrawOverlays(this)) startFloatWindow("OBS Bridge", false, isBridge = true)
            }
        }
        return START_STICKY
    }

    // ── Injection ─────────────────────────────────────────────────────

    private fun broadcastInjectionState(active: Boolean, engine: String, error: String? = null) {
        isActive = active
        sendBroadcast(
            Intent(ACTION_INJECTION_STATE)
                .setPackage(packageName)
                .putExtra(EXTRA_STATE_ACTIVE, active)
                .putExtra(EXTRA_STATE_ENGINE, engine)
                .putExtra(EXTRA_STATE_ERROR, error)
        )
    }

    private suspend fun startInjection(
        mediaPath: String, targetPackage: String?,
        targetName: String, isVideo: Boolean,
        initialRotation: Int = 0
    ) {
        DiagnosticLog.info("VCamService", "starting injection; path=$mediaPath; target=$targetPackage; name=$targetName; video=$isVideo; rot=$initialRotation")
        try {
            injector?.stop()
            injector = CameraInjector(
                context       = this,
                mediaPath     = mediaPath,
                isVideo       = isVideo,
                targetPackage = targetPackage,
                rotation      = initialRotation,
                onStateChanged = { active, engine, error ->
                    if (active) {
                        broadcastInjectionState(true, engine, null)
                        updateNotification(
                            "VCam Active ✓ ($engine)",
                            "الحقن نشط — افتح أي تطبيق كاميرا"
                        )
                    } else {
                        broadcastInjectionState(false, engine, error)
                        stopFloatWindow()
                        updateNotification("VCam Error", error ?: "فشل تشغيل الحقن")
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            )
            injector?.start()
            DiagnosticLog.info("VCamService", "CameraInjector start submitted")
        } catch (e: Exception) {
            DiagnosticLog.error("VCamService", "startInjection threw", e)
            broadcastInjectionState(false, "error", e.message)
            updateNotification("VCam Error", e.message ?: "Unknown error")
        }
    }

    private fun switchToSlot(slot: Int) {
        val path    = MediaSlotManager.getSlotPath(this, slot) ?: return
        val isVideo = MediaSlotManager.isSlotVideo(this, slot)
        val slotRot = MediaSlotManager.getSlotRotation(this, slot)
        DiagnosticLog.info("VCamService", "slot switch requested; slot=$slot; path=$path; video=$isVideo; rot=$slotRot")
        serviceScope.launch {
            try {
                val prevMirr = injector?.mirror ?: false

                injector?.stopMonitorOnly()

                var reuseActiveVcplax = false
                // Vcplax can switch still images reliably while its Binder stream is
                // alive, but switching a video in-place leaves its native decoder at
                // the first buffer/GOP on some devices. Start video sources with a
                // clean engine so the decoder is initialized against the new file.
                // Image switching keeps the existing fast path unchanged.
                val reuseLiveSource = VcplaxEngine.isRunning && !isVideo
                if (reuseLiveSource) {
                    reuseActiveVcplax = VcplaxEngine.switchSourceStaged(path, isVideo)
                    VcplaxEngine.setRotation(slotRot)
                    DiagnosticLog.info("VCamService", "Binder switchSourceStaged stillRunning=$reuseActiveVcplax")
                } else if (isVideo && VcplaxEngine.isRunning) {
                    DiagnosticLog.info("VCamService", "video slot switch: restarting Vcplax cleanly for decoder initialization; path=$path")
                    VcplaxEngine.stopInjection()
                } else {
                    DiagnosticLog.warn("VCamService", "No active Vcplax Binder to switch; the new injector will perform a clean setup")
                }

                injector = CameraInjector(
                    context       = this@VCamService,
                    mediaPath     = path,
                    isVideo       = isVideo,
                    targetPackage = null,
                    reuseActiveVcplax = reuseActiveVcplax
                ).also {
                    it.zoomFactor     = 1f
                    it.frameFillScale = 1f
                    it.panX           = 0
                    it.panY           = 0
                    it.rotation       = slotRot
                    it.mirror         = prevMirr
                }
                injector?.start()
                updateNotification("VCam — Slot $slot Active",
                    if (isVideo) "🎬 فيديو ${slot - 4}" else "📷 صورة $slot")
            } catch (e: Exception) {
                DiagnosticLog.error("VCamService", "slot switch failed; slot=$slot; path=$path", e)
            }
        }
    }

    private fun stopInjection() {
        DiagnosticLog.info("VCamService", "stopInjection invoked; injectorPresent=${injector != null}")
        injector?.stop()
        injector = null
        DiagnosticLog.info("VCamService", "injector reference cleared")
    }

    /**
     * Start the existing root/V4L2 injection pipeline with a live source.
     * Bridg replaces this JPEG atomically for every incoming OBS frame.
     */
    private fun startBridgeInjection() {
        if (bridgeInjectionStarted || !bridgeFrameFile.exists()) return
        bridgeFrameFile.parentFile?.mkdirs()
        bridgeInjectionStarted = true
        val path = bridgeFrameFile.absolutePath
        DiagnosticLog.info("VCamService", "starting bridge injection; framePath=$path")
        serviceScope.launch {
            try {
                injector?.stop()
                injector = CameraInjector(
                    context = this@VCamService,
                    mediaPath = path,
                    isVideo = false,
                    targetPackage = null,
                    isLiveStream = true
                )
                injector?.start()
                updateNotification(
                    "OBS Bridge Active",
                    "Live OBS frames are being injected through VCam"
                )
            } catch (e: Exception) {
                DiagnosticLog.error("VCamService", "bridge injection start failed", e)
                bridgeInjectionStarted = false
                updateNotification("OBS Bridge Error", e.message ?: "Unable to start stream")
            }
        }
    }

    // ── ConnectServer (link to Windows app) ───────────────────────────

    private fun startConnectServer() {
        if (connectServer != null) return
        DiagnosticLog.info("VCamService", "starting ConnectServer on port ${ConnectServer.PORT}")
        connectServer = ConnectServer(this) { cmd, params ->
            handleRemoteCommand(cmd, params)
        }
        connectServer?.start()
    }

    private fun stopConnectServer() {
        DiagnosticLog.info("VCamService", "stopping ConnectServer; present=${connectServer != null}")
        connectServer?.stop()
        connectServer = null
    }

    /**
     * Handle commands from the Windows "conect vcam" app.
     * Changes apply to the live injector in real-time.
     */
    private fun handleRemoteCommand(cmd: String, params: JSONObject) {
        val inj = injector
        if (cmd == "frame") {
            bridgeFrameCount++
            if (bridgeFrameCount % 90L == 1L) {
                DiagnosticLog.info("VCamService", "bridge frame received; count=$bridgeFrameCount; encodedChars=${params.optString("jpeg", "").length}; payload omitted")
            }
        } else {
            DiagnosticLog.info("VCamService", "remote command=$cmd params=${DiagnosticLog.sanitize(params.toString())}")
        }
        when (cmd) {
            "frame" -> {
                val encoded = params.optString("jpeg", "")
                if (encoded.isBlank()) return
                try {
                    val bytes = Base64.decode(encoded, Base64.DEFAULT)
                    val destination = bridgeFrameFile
                    destination.parentFile?.mkdirs()
                    val temporary = File(destination.parentFile, "${destination.name}.tmp")
                    FileOutputStream(temporary).use { it.write(bytes) }
                    if (!temporary.renameTo(destination)) {
                        temporary.delete()
                    }
                    sendBroadcast(Intent(ACTION_BRIDGE_FRAME)
                        .setPackage(packageName)
                        .putExtra(EXTRA_FRAME_PATH, destination.absolutePath))
                    if (!bridgeInjectionStarted) {
                        startBridgeInjection()
                    }
                } catch (_: Exception) {
                    // A damaged frame must not interrupt the active stream.
                }
            }
            "zoom" -> {
                val v = params.optDouble("value", 1.0).toFloat().coerceIn(1f, 5f)
                inj?.zoomFactor = v
                // Also broadcast to float window to update its label
                sendBroadcast(Intent(FloatWindowService.ACTION_ZOOM_IN)
                    .setPackage(packageName)
                    .putExtra(FloatWindowService.EXTRA_ZOOM_FACTOR, v))
            }
            "scale" -> {
                val v = params.optDouble("value", 1.0).toFloat().coerceIn(0.3f, 2f)
                inj?.frameFillScale = v
                sendBroadcast(Intent(FloatWindowService.ACTION_SCALE_UP)
                    .setPackage(packageName)
                    .putExtra(FloatWindowService.EXTRA_SCALE_FACTOR, v))
            }
            "pan" -> {
                val px = params.optInt("x", 0)
                val py = params.optInt("y", 0)
                inj?.panX = px
                inj?.panY = py
                sendBroadcast(Intent(FloatWindowService.ACTION_PAN_RIGHT)
                    .setPackage(packageName)
                    .putExtra(FloatWindowService.EXTRA_PAN_X, px)
                    .putExtra(FloatWindowService.EXTRA_PAN_Y, py))
            }
            "pan_reset" -> {
                inj?.zoomFactor     = 1f
                inj?.frameFillScale = 1f
                inj?.panX           = 0
                inj?.panY           = 0
                sendBroadcast(Intent(FloatWindowService.ACTION_PAN_RESET)
                    .setPackage(packageName)
                    .putExtra(FloatWindowService.EXTRA_PAN_X, 0)
                    .putExtra(FloatWindowService.EXTRA_PAN_Y, 0)
                    .putExtra(FloatWindowService.EXTRA_ZOOM_FACTOR, 1f)
                    .putExtra(FloatWindowService.EXTRA_SCALE_FACTOR, 1f))
            }
            "rotate" -> {
                val deg = params.optInt("degrees", 0) % 360
                inj?.rotation = deg
                VcplaxEngine.setRotation(deg)
                sendBroadcast(Intent(FloatWindowService.ACTION_ROTATE)
                    .setPackage(packageName)
                    .putExtra("rotation", deg))
            }
            "mirror" -> {
                val enabled = params.optBoolean("enabled", false)
                inj?.mirror = enabled
                VcplaxEngine.setMirror(enabled)
                sendBroadcast(Intent(FloatWindowService.ACTION_MIRROR)
                    .setPackage(packageName)
                    .putExtra("mirror", enabled))
            }
            "info" -> { /* responded by ConnectServer's ok() */ }
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val hasCamera = ContextCompat.checkSelfPermission(
                    this, Manifest.permission.CAMERA
                ) == PackageManager.PERMISSION_GRANTED
                if (hasCamera) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                else ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
        } catch (e: Exception) {
            DiagnosticLog.error("VCamService", "startForegroundCompat failed; trying fallback", e)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ServiceCompat.startForeground(
                        this, NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    )
                } else {
                    startForeground(NOTIFICATION_ID, notification)
                }
            } catch (fallbackErr: Exception) {
                DiagnosticLog.error("VCamService", "startForeground fallback failed", fallbackErr)
            }
        }
    }

    // ── Float window ──────────────────────────────────────────────────

    private fun startFloatWindow(
        targetName: String,
        isVideo: Boolean,
        isBridge: Boolean = false
    ) {
        try {
            val i = Intent(this, FloatWindowService::class.java).apply {
                action = FloatWindowService.ACTION_START
                putExtra(FloatWindowService.EXTRA_TARGET_NAME, targetName)
                putExtra(FloatWindowService.EXTRA_IS_VIDEO, isVideo)
                putExtra(FloatWindowService.EXTRA_IS_BRIDGE, isBridge)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i)
            else startService(i)
        } catch (e: Exception) {
            DiagnosticLog.error("VCamService", "Failed to start FloatWindowService", e)
        }
    }

    private fun stopFloatWindow() {
        try {
            stopService(Intent(this, FloatWindowService::class.java))
        } catch (_: Exception) {}
    }

    // ── Helpers ───────────────────────────────────────────────────────

    private fun copyUriToFile(uri: Uri, name: String): java.io.File? {
        return try {
            val dest = java.io.File(filesDir, name)
            contentResolver.openInputStream(uri)?.use { ins ->
                java.io.FileOutputStream(dest).use { out -> ins.copyTo(out) }
            }
            dest
        } catch (_: Exception) { null }
    }

    // ── Notification ──────────────────────────────────────────────────

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "VCam Injection", NotificationManager.IMPORTANCE_LOW
            ).apply { description = "VCam camera injection service" }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(targetName: String, isVideo: Boolean, status: String): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stopPi = PendingIntent.getService(this, 1,
            Intent(this, VCamService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_vcam_notif)
            .setContentTitle("VCam — ${if (isVideo) "Video" else "Image"} → $targetName")
            .setContentText(status)
            .setContentIntent(pi)
            .addAction(android.R.drawable.ic_media_pause, "Stop VCam", stopPi)
            .setOngoing(true).build()
    }

    private fun updateNotification(title: String, text: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(title, false, text))
    }
}
