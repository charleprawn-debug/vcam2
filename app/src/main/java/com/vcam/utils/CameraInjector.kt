package com.vcam.utils

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * CameraInjector — system-wide virtual camera injection.
 *
 * Primary strategy: VcplaxEngine (ShadowHook-based inline hooking via vcplax binary)
 * Fallback strategy: legacy LD_PRELOAD + v4l2loopback
 *
 * Zoom/scale/pan/rotation/mirror changes apply in real-time (within ~80ms).
 */
class CameraInjector(
    private val context: Context,
    private val mediaPath: String,
    private val isVideo: Boolean,
    private val targetPackage: String?,
    private val isLiveStream: Boolean = false,
    private val reuseActiveVcplax: Boolean = false,
    @Volatile var rotation: Int = 0,
    @Volatile var mirror: Boolean = false,
    @Volatile var zoomFactor: Float = 1f,
    @Volatile var frameFillScale: Float = 1f,
    @Volatile var panX: Int = 0,
    @Volatile var panY: Int = 0,
    private val onStateChanged: ((active: Boolean, engine: String, error: String?) -> Unit)? = null
) {
    companion object {
        private const val TAG      = "CameraInjector"
        private const val VCAM_DIR = "/data/local/tmp/vcam"
        private const val INJECT_LIB = "/data/local/tmp/libvcam_inject.so"
        private const val FRAME_FILE = "$VCAM_DIR/frame.yuyv"
        private const val META_FILE  = "$VCAM_DIR/frame_info"

        const val TARGET_W = 1280
        const val TARGET_H = 720

        // Re-render poll interval for image mode (fast response)
        private const val RENDER_POLL_MS = 25L

        init {
            try { System.loadLibrary("vcam_native") }
            catch (e: UnsatisfiedLinkError) { Log.w(TAG, "vcam_native: ${e.message}") }
        }

        @JvmStatic external fun nativeStartFrameLoop(width: Int, height: Int, videoDevice: String): Boolean
        @JvmStatic external fun nativeUpdateYUYVFrame(yuyvData: ByteArray, width: Int, height: Int)
        @JvmStatic external fun nativeStopInjection()
        @JvmStatic external fun nativeCheckDevice(videoDevice: String): Boolean
        @JvmStatic external fun nativeInjectImage(imagePath: String, videoDevice: String): Int
        @JvmStatic external fun nativeInjectVideo(videoPath: String, videoDevice: String): Int
    }

    private val scope = CoroutineScope(Dispatchers.IO + Job())
    @Volatile private var running = false
    private var injectionJob: Job? = null
    @Volatile private var usingVcplax = false

    // Track last rendered transform state for real-time detection
    @Volatile private var lastRenderedZoom     = Float.MIN_VALUE
    @Volatile private var lastRenderedScale    = Float.MIN_VALUE
    @Volatile private var lastRenderedPanX     = Int.MIN_VALUE
    @Volatile private var lastRenderedPanY     = Int.MIN_VALUE
    @Volatile private var lastRenderedRotation = Int.MIN_VALUE
    @Volatile private var lastRenderedMirror   = false

    // ── Public API ──────────────────────────────────────────────────────────

    fun start() {
        DiagnosticLog.info(TAG, "start requested; mediaPath=$mediaPath; isVideo=$isVideo; live=$isLiveStream; target=$targetPackage")
        running = true
        injectionJob = scope.launch { performInjection() }
    }

    fun stop() {
        DiagnosticLog.info(TAG, "stop requested; usingVcplax=$usingVcplax; mediaPath=$mediaPath")
        running = false
        injectionJob?.cancel()

        if (usingVcplax) {
            VcplaxEngine.stopInjection()
            usingVcplax = false
        } else {
            cleanupAllWrapProps()
            try { nativeStopInjection() } catch (_: Exception) {}
            RootManager.runCommands(
                "pkill -f ffmpeg 2>/dev/null || true",
                "pkill -f v4l2  2>/dev/null || true"
            )
            RootManager.runCommand("setprop ctl.restart cameraserver")
        }
        DiagnosticLog.info(TAG, "stop completed")
        Log.d(TAG, "VCam stopped")
    }

    /**
     * Stop only the monitor loop but keep vcplax running.
     * Used when switching slots so the new CameraInjector can reuse the
     * already-running vcplax process instead of restarting it.
     */
    fun stopMonitorOnly() {
        DiagnosticLog.info(TAG, "stopMonitorOnly requested; keeping Vcplax process for source switch")
        running = false
        injectionJob?.cancel()
        usingVcplax = false
        DiagnosticLog.info(TAG, "monitor stopped; Binder process intentionally retained")
        Log.d(TAG, "Monitor stopped (vcplax kept alive)")
    }

    // ── Core injection pipeline ─────────────────────────────────────────────

    private suspend fun performInjection() {
        Log.d(TAG, "performInjection: isVideo=$isVideo target=$targetPackage")
        DiagnosticLog.info(TAG, "injection pipeline entered; path=$mediaPath; video=$isVideo; live=$isLiveStream")

        // Ensure an active root shell before touching /data/ or camera HAL
        if (!RootManager.ensureRootSync()) {
            DiagnosticLog.error(TAG, "Root access denied; aborting injection")
            onStateChanged?.invoke(false, "none", "صلاحية الروت غير ممنوحة — يرجى منح صلاحية الروت (Magisk / KernelSU)")
            return
        }

        // Bridg supplies a new JPEG roughly every 33 ms. It intentionally
        // bypasses the static-file Vcplax path and uses the existing native
        // V4L2/shared-frame injection path, so the original local workflow
        // remains unchanged.
        if (isLiveStream) {
            DiagnosticLog.info(TAG, "live stream selected: legacy V4L2/shared-file pipeline")
            onStateChanged?.invoke(true, "OBS Bridge", null)
            legacyInject()
            return
        }

        if (reuseActiveVcplax && VcplaxEngine.isRunning) {
            usingVcplax = true
            DiagnosticLog.info(TAG, "reusing active Vcplax Binder stream; skipping setup/start so it is not killed or restarted")
            onStateChanged?.invoke(true, "Vcplax", null)
            monitorVcplaxTransforms()
            return
        }

        // ── PRIMARY: VcplaxEngine ──────────────────────────────────────────────
        try {
            val engineReady = VcplaxEngine.setup(context)
            DiagnosticLog.info(TAG, "Vcplax setup result=$engineReady")
            if (engineReady) {
                val started = VcplaxEngine.startInjection(mediaPath, loop = isVideo)
                DiagnosticLog.info(TAG, "Vcplax startInjection result=$started")
                if (started) {
                    usingVcplax = true
                    Log.d(TAG, "VcplaxEngine injection active ✓")

                    if (rotation != 0) VcplaxEngine.setRotation(rotation)
                    if (mirror)        VcplaxEngine.setMirror(true)

                    onStateChanged?.invoke(true, "Vcplax", null)

                    // For vcplax path: monitor transform changes and auto-recover if vcplax dies
                    monitorVcplaxTransforms()
                    return
                }
            }
        } catch (e: CancellationException) {
            // stopMonitorOnly() cancels this monitor intentionally during a source switch.
            // Do not treat that normal cancellation as a Vcplax failure and start the
            // legacy pipeline with the old mediaPath (which can break video switching).
            DiagnosticLog.info(TAG, "Injection monitor cancelled normally; skipping legacy fallback")
            return
        } catch (e: Exception) {
            Log.w(TAG, "VcplaxEngine failed: ${e.message}")
            DiagnosticLog.error(TAG, "VcplaxEngine exception", e)
        }

        // ── FALLBACK: Legacy HAL1 + v4l2loopback ──────────────────────────────
        DiagnosticLog.warn(TAG, "Vcplax unavailable or start failed; switching to legacy injection")
        Log.w(TAG, "VcplaxEngine unavailable — falling back to legacy injection")
        onStateChanged?.invoke(true, "Legacy V4L2", null)
        legacyInject()
    }

    /**
     * For the VcplaxEngine path: monitor transform changes and apply in real-time.
     *
     * For images: rotation/mirror are applied via Binder (instant, no re-render).
     * Spatial transforms (zoom, scale, pan) trigger a re-render of the cached
     * bitmap → temp file → switchSource. The raw bitmap is loaded ONCE and reused.
     *
     * For video: rotation/mirror applied via Binder; spatial transforms skipped
     * (vcplax handles the video stream directly).
     *
     * IMPORTANT: Never restarts injection from here — that would break the running proxy.
     */
    private suspend fun monitorVcplaxTransforms() = withContext(Dispatchers.IO) {
        resetLastRendered()

        // Cache the raw bitmap for image mode so zoom/scale/pan don't reload from disk
        val cachedBitmap: Bitmap? = if (!isVideo) loadBitmapForInjection(mediaPath) else null

        // Force an initial render so the first frame is correct
        var firstRender = true
        var usingTransformedSource = false
        var lastHealthCheckMs = System.currentTimeMillis()
        var recoveryAttempts = 0
        var nextVideoRestartMs = if (isVideo) {
            System.currentTimeMillis() + mediaDurationMs(mediaPath) + 250L
        } else 0L

        try {
        while (running) {
            val nowMs = System.currentTimeMillis()
            if (isVideo && nowMs >= nextVideoRestartMs) {
                val durationMs = mediaDurationMs(mediaPath)
                val restarted = VcplaxEngine.restartVideoPlayback(mediaPath)
                DiagnosticLog.info(TAG, "video duration restart; restarted=$restarted; durationMs=$durationMs")
                nextVideoRestartMs = nowMs + durationMs + 250L
            }
            // Lightweight watchdog every 2s: if vcplax died unexpectedly, auto-recover seamlessly
            if (nowMs - lastHealthCheckMs >= 2000L) {
                lastHealthCheckMs = nowMs
                val engineRunning = VcplaxEngine.isRunning
                val engineStatus = VcplaxEngine.getStatus()
                if (isVideo) {
                    DiagnosticLog.info(TAG, "video watchdog; path=$mediaPath; loop=true; binderRunning=$engineRunning; binderStatus=$engineStatus; recoveryAttempts=$recoveryAttempts")
                }
                if (!engineRunning && recoveryAttempts < 3) {
                    recoveryAttempts++
                    DiagnosticLog.warn(TAG, "vcplax watchdog detected dead process; auto-recovering (attempt $recoveryAttempts)")
                    val recovered = VcplaxEngine.setup(context) &&
                        VcplaxEngine.startInjection(mediaPath, loop = isVideo)
                    if (recovered) {
                        recoveryAttempts = 0
                        firstRender = true
                        usingTransformedSource = false
                        DiagnosticLog.info(TAG, "vcplax auto-recovery succeeded")
                    }
                }
            }

            val z  = zoomFactor;  val s  = frameFillScale
            val px = panX;        val py = panY
            val r  = rotation;    val m  = mirror

            if (firstRender || !transformsMatch(z, s, px, py, r, m)) {
                if (!isVideo) {
                    // Apply rotation/mirror via Binder (instant, no re-render needed)
                    if (firstRender || r != lastRenderedRotation) {
                        VcplaxEngine.setRotation(r)
                    }
                    if (firstRender || m != lastRenderedMirror) {
                        VcplaxEngine.setMirror(m)
                    }

                    // Re-render via staged switchSource for spatial transforms (zoom/scale/pan),
                    // and restore original source cleanly when reset back to default.
                    val needsSpatial = (z != 1f || s != 1f || px != 0 || py != 0)
                    if (needsSpatial && cachedBitmap != null) {
                        val transformed = applyTransformsWithValues(cachedBitmap, 0, false, z, s, px, py)
                        val tp = writeTempBitmap(transformed)
                        if (transformed !== cachedBitmap) transformed.recycle()
                        if (tp != null) {
                            if (VcplaxEngine.switchSourceStaged(tp, isVideo = false)) {
                                usingTransformedSource = true
                            }
                        }
                    } else if (!needsSpatial && usingTransformedSource) {
                        if (VcplaxEngine.switchSourceStaged(mediaPath, isVideo = false)) {
                            usingTransformedSource = false
                        }
                    }
                } else {
                    // For video: apply rotation/mirror via Binder
                    VcplaxEngine.setRotation(r)
                    VcplaxEngine.setMirror(m)
                }

                firstRender = false
                updateLastRendered(z, s, px, py, r, m)
            }

            delay(RENDER_POLL_MS)
        }
        } finally {
            cachedBitmap?.recycle()
        }
    }

    private fun mediaDurationMs(path: String): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(path)
            (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 1000L).coerceIn(100L, 24L * 60L * 60L * 1000L)
        } catch (_: Exception) {
            1000L
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }

    // ── Legacy injection ────────────────────────────────────────────────────

    private suspend fun legacyInject() {
        DiagnosticLog.info(TAG, "legacy pipeline setup; mediaPath=$mediaPath")
        setupInjectLib()
        tryLoadV4L2Module()
        val devices = RootManager.getVideoDevices()
        DiagnosticLog.info(TAG, "video devices discovered=${devices.joinToString(", ")}; count=${devices.size}")
        setupLdPreload()

        if (devices.isNotEmpty()) {
            val device = devices.last()
            DiagnosticLog.info(TAG, "attempting V4L2 frame loop on $device")
            val started = tryStartV4L2(device)
            DiagnosticLog.info(TAG, "native V4L2 frame loop start result=$started")
            if (started) { streamFramesToV4L2(device); return }
        }
        DiagnosticLog.warn(TAG, "V4L2 device/start unavailable; falling back to shared frame file")
        streamFramesToSharedFile()
    }

    private fun setupInjectLib() {
        val nativeDir = context.applicationInfo.nativeLibraryDir
        val srcLib    = File(nativeDir, "libvcam_inject.so")

        RootManager.runCommands("mkdir -p $VCAM_DIR", "chmod 777 $VCAM_DIR")

        if (srcLib.exists()) {
            RootManager.runCommands(
                "cp '${srcLib.absolutePath}' $INJECT_LIB",
                "chmod 755 $INJECT_LIB",
                "chown root:root $INJECT_LIB 2>/dev/null || true"
            )
        }
    }

    private fun setupLdPreload() {
        val propVal = "LD_PRELOAD=$INJECT_LIB"
        RootManager.runCommand("setenforce 0 2>/dev/null || true")

        listOf(
            "wrap.cameraserver",
            "wrap.android.hardware.camera.provider@2.4-service",
            "wrap.android.hardware.camera.provider@2.5-service",
            "wrap.android.hardware.camera.provider@2.6-service",
            "vendor.camera.hal.vendor"
        ).forEach { prop ->
            RootManager.runCommand("setprop '$prop' '$propVal'")
            RootManager.runCommand("resetprop '$prop' '$propVal' 2>/dev/null || true")
        }

        if (!targetPackage.isNullOrBlank()) {
            val wrapProp = "wrap.$targetPackage"
            RootManager.runCommand("setprop '$wrapProp' '$propVal'")
            RootManager.runCommand("resetprop '$wrapProp' '$propVal' 2>/dev/null || true")
        }

        RootManager.runCommands("setprop ctl.restart cameraserver", "sleep 1")
        if (!targetPackage.isNullOrBlank()) {
            RootManager.runCommand("am force-stop '$targetPackage'")
        }
    }

    private fun cleanupAllWrapProps() {
        listOf(
            "wrap.cameraserver",
            "wrap.android.hardware.camera.provider@2.4-service",
            "wrap.android.hardware.camera.provider@2.5-service",
            "wrap.android.hardware.camera.provider@2.6-service",
            "vendor.camera.hal.vendor"
        ).forEach { prop ->
            RootManager.runCommand("setprop '$prop' '' 2>/dev/null || true")
            RootManager.runCommand("resetprop --delete '$prop' 2>/dev/null || true")
        }
        if (!targetPackage.isNullOrBlank()) {
            RootManager.runCommand("setprop 'wrap.$targetPackage' '' 2>/dev/null || true")
            RootManager.runCommand("resetprop --delete 'wrap.$targetPackage' 2>/dev/null || true")
        }
    }

    private fun tryLoadV4L2Module() {
        RootManager.runCommands(
            "modprobe v4l2loopback devices=1 video_nr=10 card_label=VCam exclusive_caps=1 2>/dev/null || true",
            "insmod /vendor/lib/modules/v4l2loopback.ko   devices=1 2>/dev/null || true",
            "insmod /system/lib/modules/v4l2loopback.ko   devices=1 2>/dev/null || true",
            "insmod /system/lib64/modules/v4l2loopback.ko devices=1 2>/dev/null || true"
        )
    }

    private fun tryStartV4L2(device: String): Boolean {
        return try { nativeStartFrameLoop(TARGET_W, TARGET_H, device) }
        catch (e: Exception) { Log.e(TAG, "v4l2 start: ${e.message}"); false }
    }

    private suspend fun streamFramesToV4L2(device: String) {
        if (isVideo) streamVideo() else if (isLiveStream) streamLiveImage() else streamImage()
    }

    private suspend fun streamFramesToSharedFile() {
        if (isVideo) streamVideo() else if (isLiveStream) streamLiveImage() else streamImage()
    }

    /**
     * Decode the latest atomically-written OBS JPEG and feed it into the same
     * native frame pump used by local image injection. The short wait keeps
     * startup safe when the first frame arrives just after the service starts.
     */
    private suspend fun streamLiveImage() = withContext(Dispatchers.IO) {
        resetLastRendered()
        var submittedFrames = 0L
        var missingFrameLogged = false
        try {
            while (running) {
                val current = loadBitmapForInjection(mediaPath)
                if (current != null) {
                    val transformed = applyTransforms(current)
                    val yuyv = bitmapToYUYV(transformed, TARGET_W, TARGET_H)
                    if (transformed !== current) transformed.recycle()
                    current.recycle()
                    nativeUpdateYUYVFrame(yuyv, TARGET_W, TARGET_H)
                    submittedFrames++
                    if (submittedFrames == 1L || submittedFrames % 90L == 0L) {
                        DiagnosticLog.info(TAG, "live frame submitted; count=$submittedFrames; path=$mediaPath; bytes=${File(mediaPath).length()}")
                    }
                    missingFrameLogged = false
                } else if (!missingFrameLogged) {
                    DiagnosticLog.warn(TAG, "live source is not decodable yet; waiting for frame at $mediaPath")
                    missingFrameLogged = true
                }
                delay(33L)
            }
        } finally {}
    }

    /**
     * Real-time image streaming: re-renders whenever any transform parameter changes.
     * Polls every RENDER_POLL_MS ms — changes apply within ~25ms.
     *
     * The raw bitmap is loaded ONCE at startup (at a safe sample size),
     * then re-transformed in the loop on every change — no repeated disk I/O.
     */
    private suspend fun streamImage() = withContext(Dispatchers.IO) {
        val rawBitmap = loadBitmapForInjection(mediaPath)
        if (rawBitmap == null) {
            DiagnosticLog.error(TAG, "Cannot load image source: $mediaPath")
            Log.e(TAG, "Cannot load image: $mediaPath"); return@withContext
        }

        resetLastRendered()
        var firstRender = true
        var submittedFrames = 0L

        try {
            while (running) {
                val z  = zoomFactor; val s  = frameFillScale
                val px = panX;       val py = panY
                val r  = rotation;   val m  = mirror

                if (firstRender || !transformsMatch(z, s, px, py, r, m)) {
                    firstRender = false
                    updateLastRendered(z, s, px, py, r, m)
                    val transformed = applyTransformsWithValues(rawBitmap, r, m, z, s, px, py)
                    val yuyv = bitmapToYUYV(transformed, TARGET_W, TARGET_H)
                    if (transformed !== rawBitmap) transformed.recycle()
                    nativeUpdateYUYVFrame(yuyv, TARGET_W, TARGET_H)
                    submittedFrames++
                    DiagnosticLog.info(TAG, "image frame submitted; count=$submittedFrames; source=$mediaPath; size=${yuyv.size} bytes")
                }

                delay(RENDER_POLL_MS)
            }
        } finally {
            rawBitmap.recycle()
        }
    }

    private suspend fun streamVideo() = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(mediaPath)
            val durationMs = (retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION
            )?.toLongOrNull() ?: 5000L).coerceAtLeast(100L)

            val frameIntervalMs = 33L
            val startWallMs = System.currentTimeMillis()
            var submittedFrames = 0L

            while (running) {
                val frameStartMs = System.currentTimeMillis()
                val posMs = (frameStartMs - startWallMs) % durationMs
                val frameBitmap = try {
                    retriever.getFrameAtTime(
                        posMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                    )
                } catch (_: Exception) {
                    null
                }
                if (frameBitmap != null) {
                    val transformed = applyTransforms(frameBitmap)
                    val yuyv = bitmapToYUYV(transformed, TARGET_W, TARGET_H)
                    if (transformed !== frameBitmap) transformed.recycle()
                    frameBitmap.recycle()
                    nativeUpdateYUYVFrame(yuyv, TARGET_W, TARGET_H)
                    submittedFrames++
                    if (submittedFrames == 1L || submittedFrames % 90L == 0L) {
                        DiagnosticLog.info(TAG, "video frame submitted; count=$submittedFrames; path=$mediaPath; posMs=$posMs/$durationMs; size=${yuyv.size} bytes")
                    }
                }
                val elapsedMs = System.currentTimeMillis() - frameStartMs
                val sleepMs = (frameIntervalMs - elapsedMs).coerceAtLeast(1L)
                delay(sleepMs)
            }
        } catch (e: Exception) {
            DiagnosticLog.error(TAG, "streamVideo failed for $mediaPath", e)
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }

    // ── Transform helpers ───────────────────────────────────────────────────

    private fun resetLastRendered() {
        lastRenderedZoom     = Float.MIN_VALUE
        lastRenderedScale    = Float.MIN_VALUE
        lastRenderedPanX     = Int.MIN_VALUE
        lastRenderedPanY     = Int.MIN_VALUE
        lastRenderedRotation = Int.MIN_VALUE
        lastRenderedMirror   = !mirror // force first render
    }

    private fun transformsMatch(z: Float, s: Float, px: Int, py: Int, r: Int, m: Boolean): Boolean =
        z == lastRenderedZoom && s == lastRenderedScale &&
        px == lastRenderedPanX && py == lastRenderedPanY &&
        r == lastRenderedRotation && m == lastRenderedMirror

    private fun updateLastRendered(z: Float, s: Float, px: Int, py: Int, r: Int, m: Boolean) {
        lastRenderedZoom     = z;  lastRenderedScale    = s
        lastRenderedPanX     = px; lastRenderedPanY     = py
        lastRenderedRotation = r;  lastRenderedMirror   = m
    }

    // ── Bitmap loaders ──────────────────────────────────────────────────────

    /**
     * Load bitmap at the minimum sample size that still gives >= TARGET_W x TARGET_H pixels.
     * This avoids OOM on high-resolution source images while maximising quality
     * for the 1280×720 camera output.
     *
     * If the image is already smaller than the target (e.g., a low-res placeholder),
     * it is loaded at inSampleSize=1 (full resolution).
     */
    private fun loadBitmapForInjection(path: String): Bitmap? {
        return try {
            // Step 1: decode bounds only (no pixel allocation)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)

            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                Log.e(TAG, "Cannot determine image dimensions: $path")
                return null
            }

            // Step 2: find smallest power-of-2 sample that keeps >= TARGET dimensions
            var sample = 1
            while ((bounds.outWidth  / (sample * 2)) >= TARGET_W &&
                   (bounds.outHeight / (sample * 2)) >= TARGET_H) {
                sample *= 2
            }

            // Step 3: decode at chosen sample size
            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inSampleSize = sample
            }
            Log.d(TAG, "loadBitmapForInjection: ${bounds.outWidth}x${bounds.outHeight} → sample=$sample")
            if (!isLiveStream) {
                DiagnosticLog.info(TAG, "image decoded; path=$path; dimensions=${bounds.outWidth}x${bounds.outHeight}; sample=$sample")
            }
            BitmapFactory.decodeFile(path, opts)
        } catch (e: Exception) {
            DiagnosticLog.error(TAG, "loadBitmapForInjection failed for $path", e)
            Log.e(TAG, "loadBitmapForInjection failed: ${e.message}")
            null
        }
    }

    private fun writeTempBitmap(bmp: Bitmap): String? {
        return try {
            // Ensure the bitmap is opaque (no alpha) — JPEG doesn't support alpha,
            // and transparent pixels would render as white. Convert to RGB_565
            // which is always opaque and matches the camera frame format.
            val opaque = if (bmp.hasAlpha()) {
                val out = Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.RGB_565)
                Canvas(out).apply {
                    drawARGB(255, 0, 0, 0)
                    drawBitmap(bmp, 0f, 0f, null)
                }
                out
            } else bmp

            val dir = File(context.cacheDir, "vcam_tmp").also {
                it.mkdirs()
                it.setReadable(true, false)
                it.setExecutable(true, false)
            }
            // Use a unique filename per render so vcplax doesn't cache stale content
            val f   = File(dir, "transformed_frame_${System.nanoTime()}.jpg")
            java.io.FileOutputStream(f).use { out ->
                opaque.compress(Bitmap.CompressFormat.JPEG, 95, out)
            }
            f.setReadable(true, false)
            if (opaque !== bmp) opaque.recycle()
            // Clean up old temp files (keep only the latest 3)
            try {
                dir.listFiles()
                    ?.filter { it.name.startsWith("transformed_frame_") && it.name != f.name }
                    ?.sortedByDescending { it.lastModified() }
                    ?.drop(3)
                    ?.forEach { it.delete() }
            } catch (_: Exception) {}
            f.absolutePath
        } catch (e: Exception) {
            Log.e(TAG, "writeTempBitmap failed: ${e.message}")
            null
        }
    }

    // ── Core transform pipeline ─────────────────────────────────────────────

    private fun loadAndTransformBitmap(path: String): Bitmap? {
        val raw = loadBitmapForInjection(path) ?: return null
        return applyTransforms(raw)
    }

    /**
     * Apply current transforms (reads @Volatile fields).
     */
    private fun applyTransforms(src: Bitmap): Bitmap =
        applyTransformsWithValues(src, rotation, mirror, zoomFactor, frameFillScale, panX, panY)

    /**
     * Apply explicit transform values — used for real-time updates where params
     * are captured before the loop body so they're consistent within one frame.
     *
     * Pipeline:
     *   1. Rotation + mirror  → stage1
     *   2. Digital zoom + pan → stage2
     *   3. Frame-fill scale   → stage3  (output = TARGET_W × TARGET_H canvas)
     */
    private fun applyTransformsWithValues(
        src: Bitmap,
        rot: Int, mir: Boolean,
        zoom: Float, fillScale: Float,
        pX: Int, pY: Int
    ): Bitmap {
        // Stage 1: rotation + mirror
        val stage1: Bitmap = if (rot != 0 || mir) {
            val m = Matrix()
            if (rot != 0) m.postRotate(rot.toFloat())
            if (mir) m.postScale(-1f, 1f, src.width / 2f, src.height / 2f)
            Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        } else src

        // Stage 2: digital zoom (crop only — pan is handled in stage 3)
        val z  = zoom.coerceIn(1f, 5f)
        val stage2: Bitmap = if (z != 1f) {
            val cropW   = (stage1.width  / z).toInt().coerceAtLeast(1)
            val cropH   = (stage1.height / z).toInt().coerceAtLeast(1)
            val left = ((stage1.width  - cropW) / 2).coerceIn(0, (stage1.width  - cropW).coerceAtLeast(0))
            val top  = ((stage1.height - cropH) / 2).coerceIn(0, (stage1.height - cropH).coerceAtLeast(0))
            val cropped = Bitmap.createBitmap(stage1, left, top, cropW, cropH)
            if (stage1 !== src) stage1.recycle()
            cropped
        } else stage1

        // Stage 3: frame-fill scale + free pan (letterbox / pillarbox)
        // The image is scaled and drawn on a black canvas at a position offset by pan.
        // Pan is NOT clamped — the image can move freely beyond the camera frame,
        // and areas outside show as black (empty space is fine).
        val scale  = fillScale.coerceIn(0.1f, 2f)
        val stage3: Bitmap = if (scale != 1f || pX != 0 || pY != 0) {
            val scaledW = (TARGET_W * scale).toInt().coerceAtLeast(1)
            val scaledH = (TARGET_H * scale).toInt().coerceAtLeast(1)
            val scaled  = Bitmap.createScaledBitmap(stage2, scaledW, scaledH, true)
            if (stage2 !== src) stage2.recycle()

            // Base center position + pan offset (free movement, not clamped)
            val drawX = (TARGET_W  - scaledW) / 2f + pX
            val drawY = (TARGET_H  - scaledH) / 2f + pY

            val canvas = Bitmap.createBitmap(TARGET_W, TARGET_H, Bitmap.Config.RGB_565)
            Canvas(canvas).apply {
                drawARGB(255, 0, 0, 0)
                drawBitmap(scaled, drawX, drawY, null)
            }
            scaled.recycle()
            canvas
        } else stage2

        return stage3
    }

    // Reusable frame conversion buffers to avoid per-frame GC stutter during streaming
    private var pixelBuffer: IntArray? = null
    private var yuyvBuffer: ByteArray? = null

    private fun bitmapToYUYV(src: Bitmap, outW: Int, outH: Int): ByteArray {
        val bmp = if (src.width != outW || src.height != outH)
                      Bitmap.createScaledBitmap(src, outW, outH, true) else src
        val pixelCount = outW * outH
        val pixels = pixelBuffer?.takeIf { it.size == pixelCount }
            ?: IntArray(pixelCount).also { pixelBuffer = it }
        bmp.getPixels(pixels, 0, outW, 0, 0, outW, outH)
        if (bmp !== src) bmp.recycle()

        val yuyv = yuyvBuffer?.takeIf { it.size == pixelCount * 2 }
            ?: ByteArray(pixelCount * 2).also { yuyvBuffer = it }
        var idx = 0; var pi = 0
        while (pi < pixels.size - 1) {
            val p0 = pixels[pi]; val p1 = pixels[pi + 1]
            val r0 = (p0 shr 16) and 0xff; val g0 = (p0 shr 8) and 0xff; val b0 = p0 and 0xff
            val r1 = (p1 shr 16) and 0xff; val g1 = (p1 shr 8) and 0xff; val b1 = p1 and 0xff
            val y0 = ((66*r0+129*g0+25*b0+128) shr 8)+16
            val y1 = ((66*r1+129*g1+25*b1+128) shr 8)+16
            val u  = ((-38*r0-74*g0+112*b0+128) shr 8)+128
            val v  = ((112*r0-94*g0-18*b0+128) shr 8)+128
            yuyv[idx++] = y0.coerceIn(16,235).toByte()
            yuyv[idx++] = u.coerceIn(16,240).toByte()
            yuyv[idx++] = y1.coerceIn(16,235).toByte()
            yuyv[idx++] = v.coerceIn(16,240).toByte()
            pi += 2
        }
        return yuyv
    }
}
