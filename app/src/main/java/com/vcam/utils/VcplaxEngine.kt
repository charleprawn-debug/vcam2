package com.vcam.utils

import android.content.Context
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.Random
import java.util.zip.ZipFile

/**
 * VcplaxEngine — manages the ShadowHook-based virtual camera injection engine.
 *
 * Hardened for Magisk / KernelSU / APatch across Android 8–15:
 *  - Ensures an active root shell (FLAG_MOUNT_MASTER) before deploying binaries
 *  - Kills any stale vcplax cleanly via pkill/killall + rm before copying (prevents ETXTBSY)
 *  - Launches vcplax detached with nohup + stdio redirection so libsu never hangs on pipes
 *  - Sets SELinux contexts (chcon) on binaries and staged media in /data/local/tmp/vcam/
 *    so cameraserver can read media files on Android 11–15 enforcing ROMs
 *  - Preserves original SELinux mode instead of blindly toggling it
 */
object VcplaxEngine {

    private const val TAG = "VcplaxEngine"

    // Destination paths in root-writable area
    private const val VC_LIB_PATH     = "/data/libvc.so"
    private const val SHADOW_LIB_PATH = "/data/libvc++.so"
    private const val VCPLAX_PATH     = "/data/vcplax"
    private const val STAGE_DIR       = "/data/local/tmp/vcam"

    // Prefs
    private const val PREFS_NAME = "vcam_engine_v2"
    private const val KEY_SVC    = "binder_svc_name"

    @Volatile private var binderName: String? = null
    @Volatile private var proxy: VcamBinderProxy? = null
    @Volatile private var initialized = false
    @Volatile private var selinuxWasEnforcing = true

    /**
     * Stage a media file into /data/local/tmp/vcam/ with world-readable permissions
     * and safe SELinux label so both vcplax and cameraserver can always read it on Android 8–15.
     */
    fun stageMediaForInjection(sourcePath: String): String {
        val src = File(sourcePath)
        if (!src.exists()) return sourcePath
        val ext = src.extension.ifBlank { "bin" }
        val stagedPath = "$STAGE_DIR/media_${System.nanoTime()}.$ext"
        val escapedSrc = sourcePath.replace("'", "'\\''")
        val ok = RootManager.runCommands(
            "mkdir -p $STAGE_DIR",
            "chmod 755 $STAGE_DIR",
            "cp '$escapedSrc' '$stagedPath'",
            "chmod 644 '$stagedPath'",
            "chcon u:object_r:shell_data_file:s0 '$stagedPath' 2>/dev/null || chcon u:object_r:system_file:s0 '$stagedPath' 2>/dev/null || true",
            "ls -1t $STAGE_DIR/media_* 2>/dev/null | tail -n +5 | xargs rm -f 2>/dev/null || true"
        )
        val verified = ok && RootManager.runCommand("test -s '$stagedPath' && echo ok").output.contains("ok")
        return if (verified) {
            DiagnosticLog.info(TAG, "staged media for injection; src=$sourcePath -> staged=$stagedPath; sourceInfo=${describeMedia(sourcePath)}; stagedSize=${File(stagedPath).length()}")
            stagedPath
        } else {
            DiagnosticLog.warn(TAG, "media staging fallback to original path=$sourcePath; sourceInfo=${describeMedia(sourcePath)}")
            sourcePath
        }
    }

    /**
     * Full setup: verify root → extract binaries → deploy to /data/ with SELinux labels → launch vcplax detached.
     */
    suspend fun setup(context: Context): Boolean = withContext(Dispatchers.IO) {
        DiagnosticLog.info(TAG, "setup entered; lib=$VC_LIB_PATH shadow=$SHADOW_LIB_PATH executable=$VCPLAX_PATH")
        try {
            if (!RootManager.ensureRootSync()) {
                DiagnosticLog.error(TAG, "Root access unavailable; cannot deploy vcplax")
                return@withContext false
            }

            // 1. Detect architecture reliably (many devices lack the `file` binary)
            val fileOut = RootManager.runCommand("file /system/bin/cameraserver 2>/dev/null").output
            val is32bit = when {
                fileOut.contains("32-bit") -> true
                fileOut.contains("64-bit") -> false
                else -> Build.SUPPORTED_64_BIT_ABIS.isEmpty()
            }
            val abiDir  = if (is32bit) "lib/armeabi-v7a" else "lib/arm64-v8a"
            Log.d(TAG, "ABI: $abiDir")
            DiagnosticLog.info(TAG, "detected ABI=$abiDir; 32bit=$is32bit; abis=${Build.SUPPORTED_ABIS.joinToString()}")

            // 2. Prefer pre-extracted nativeLibraryDir (faster & split-APK safe), fallback to APK zip
            val nativeDir = context.applicationInfo.nativeLibraryDir
            val libDir: String = if (
                File(nativeDir, "vcplax.so").exists() &&
                File(nativeDir, "libvc.so").exists() &&
                File(nativeDir, "libshadowhook.so").exists()
            ) {
                DiagnosticLog.info(TAG, "using pre-extracted nativeLibraryDir=$nativeDir")
                nativeDir
            } else {
                val filesDir = context.filesDir.also { it.mkdirs() }
                val apkPath  = context.applicationInfo.sourceDir
                ZipFile(apkPath).use { zip ->
                    zip.entries().asSequence()
                        .filter { it.name.startsWith(abiDir) && it.name.endsWith(".so") }
                        .forEach { entry ->
                            val dest = File(filesDir, entry.name)
                            dest.parentFile?.mkdirs()
                            zip.getInputStream(entry).use { ins ->
                                FileOutputStream(dest).use { out -> ins.copyTo(out) }
                            }
                            Log.d(TAG, "Extracted: ${entry.name}")
                        }
                }
                "$filesDir/$abiDir"
            }

            if (!File(libDir, "vcplax.so").exists()) {
                DiagnosticLog.error(TAG, "vcplax.so not available for ABI=$abiDir in $libDir")
                return@withContext false
            }

            // 3. Kill any running vcplax cleanly (works on devices without `killall`)
            RootManager.runCommands(
                "pkill -9 -x vcplax 2>/dev/null || killall -9 vcplax 2>/dev/null || true",
                "sleep 0.25",
                "rm -f $VCPLAX_PATH $VC_LIB_PATH $SHADOW_LIB_PATH"
            )
            proxy = null
            initialized = false
            DiagnosticLog.info(TAG, "cleared stale vcplax process and Binder proxy")

            // 4. Deploy to /data/ with clean permissions and SELinux labels
            val escapedLibDir = libDir.replace("'", "'\\''")
            RootManager.runCommands(
                "cp '$escapedLibDir/libvc.so' $VC_LIB_PATH && chmod 644 $VC_LIB_PATH",
                "cp '$escapedLibDir/libshadowhook.so' $SHADOW_LIB_PATH && chmod 644 $SHADOW_LIB_PATH",
                "cp '$escapedLibDir/vcplax.so' $VCPLAX_PATH && chmod 755 $VCPLAX_PATH",
                "chcon u:object_r:system_file:s0 $VC_LIB_PATH $SHADOW_LIB_PATH $VCPLAX_PATH 2>/dev/null || true"
            )

            // Verify copy succeeded
            val vcplaxExists = RootManager.runCommand("test -x $VCPLAX_PATH && echo ok").output.contains("ok")
            if (!vcplaxExists) {
                Log.e(TAG, "vcplax binary not found after copy")
                DiagnosticLog.error(TAG, "vcplax missing or not executable at $VCPLAX_PATH; source=$libDir/vcplax.so")
                return@withContext false
            }

            // 5. Get or generate a unique Binder service name
            val svcName = getOrCreateServiceName(context)
            binderName  = svcName
            DiagnosticLog.info(TAG, "launching detached Binder service process; serviceName=$svcName")

            // 6. Record original SELinux state, temporarily set permissive, launch detached via nohup
            val enforceState = RootManager.runCommand("getenforce 2>/dev/null").output.trim()
            selinuxWasEnforcing = enforceState.equals("Enforcing", ignoreCase = true)
            RootManager.runCommands(
                "setenforce 0 2>/dev/null || true",
                "nohup $VCPLAX_PATH $svcName </dev/null >/dev/null 2>&1 &",
                "sleep 0.25"
            )

            // Verify process actually started
            val pidOut = RootManager.runCommand("pidof vcplax 2>/dev/null || pgrep -x vcplax 2>/dev/null || true").output.trim()
            if (pidOut.isBlank()) {
                DiagnosticLog.error(TAG, "vcplax exited immediately after launch; serviceName=$svcName")
                return@withContext false
            }

            Log.d(TAG, "vcplax started (pid=$pidOut), binder name: $svcName")
            DiagnosticLog.info(TAG, "vcplax running; pid=$pidOut; binder=$svcName")
            initialized = true
            true
        } catch (e: Exception) {
            Log.e(TAG, "setup failed: ${e.message}", e)
            DiagnosticLog.error(TAG, "setup failed", e)
            false
        }
    }

    /**
     * Connect to the running vcplax Binder service.
     * Fast-polls every 250ms for up to 5 seconds.
     */
    suspend fun connect(): VcamBinderProxy? = withContext(Dispatchers.IO) {
        val name = binderName ?: return@withContext null

        repeat(20) { attempt ->
            try {
                val iBinder = Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String::class.java)
                    .invoke(null, name) as? IBinder

                if (iBinder != null && iBinder.isBinderAlive) {
                    val p = VcamBinderProxy(iBinder)
                    proxy = p
                    Log.d(TAG, "Connected to vcplax Binder (attempt ${attempt + 1})")
                    DiagnosticLog.info(TAG, "Binder connected; service=$name; attempt=${attempt + 1}")
                    return@withContext p
                }
            } catch (e: Exception) {
                if (attempt == 0 || attempt == 19) {
                    Log.w(TAG, "connect attempt ${attempt + 1} failed: ${e.message}")
                    DiagnosticLog.warn(TAG, "Binder connection attempt ${attempt + 1} failed: ${e.message}")
                }
            }
            delay(250)
        }
        Log.e(TAG, "Could not connect to vcplax Binder service")
        DiagnosticLog.error(TAG, "Could not connect to Binder service=$name after retries")
        null
    }

    /**
     * Start camera injection with the given media file.
     * Automatically stages the file in /data/local/tmp/vcam/ for universal readability.
     */
    suspend fun startInjection(mediaPath: String, loop: Boolean = true): Boolean =
        withContext(Dispatchers.IO) {
            val stagedPath = stageMediaForInjection(mediaPath)
            DiagnosticLog.info(TAG, "startInjection requested; path=$stagedPath; loop=$loop; mediaInfo=${describeMedia(mediaPath)}; binder=$binderName")
            val svc = proxy?.takeIf { it.asBinder().isBinderAlive } ?: connect() ?: return@withContext false
            return@withContext try {
                // Vcplax applies its default playback range while handling START. On
                // some devices that default is only the first GOP, even though the
                // Binder status becomes 5. Start video without looping, explicitly
                // select the complete media duration, then enable looping. Images
                // retain the original one-shot START path unchanged.
                val isVideo = File(mediaPath).extension.equals("mp4", ignoreCase = true) ||
                    File(mediaPath).extension.equals("mkv", ignoreCase = true) ||
                    File(mediaPath).extension.equals("webm", ignoreCase = true) ||
                    File(mediaPath).extension.equals("3gp", ignoreCase = true)
                val startLoop = if (isVideo) false else loop
                val result = svc.start(stagedPath, autoRotate = false, loop = startLoop)
                Log.d(TAG, "start() returned: $result")
                DiagnosticLog.info(TAG, "Binder start returned=$result; requestedLoop=$loop; startLoop=$startLoop; isVideo=$isVideo")
                if (isVideo) {
                    val durationMs = readDurationMs(mediaPath)
                    val rangeResult = svc.setRange(0L, durationMs * 1000L)
                    DiagnosticLog.info(TAG, "Binder setRange returned=$rangeResult; startUs=0; endUs=${durationMs * 1000L}; durationMs=$durationMs")
                    val loopResult = svc.setLoop(loop)
                    DiagnosticLog.info(TAG, "Binder setLoop returned=$loopResult; requestedLoop=$loop; sequence=start(no-loop)->range(full)->loop")
                }
                // Poll swiftly for injection to become active (up to 4 seconds)
                var retries = 0
                while (retries < 16 && !svc.isRunning) {
                    delay(250); retries++
                }
                val running = svc.isRunning
                Log.d(TAG, "Injection active: $running")
                DiagnosticLog.info(TAG, "injection status=$running; binderStatus=${try { svc.getStatus() } catch (e: Exception) { "error:${e.message}" }}; retries=$retries")
                // Restore SELinux only if it was originally enforcing
                if (running && selinuxWasEnforcing) {
                    RootManager.runCommand("setenforce 1 2>/dev/null || true")
                }
                running
            } catch (e: Exception) {
                Log.e(TAG, "startInjection failed: ${e.message}", e)
                DiagnosticLog.error(TAG, "startInjection failed for $stagedPath", e)
                false
            }
        }

    /** Switch active source via live Binder using a universally readable staged copy. */
    fun switchSourceStaged(mediaPath: String, isVideo: Boolean): Boolean {
        val svc = proxy?.takeIf { it.asBinder().isBinderAlive } ?: return false
        return try {
            val stagedPath = stageMediaForInjection(mediaPath)
            val beforeStatus = try { svc.getStatus() } catch (_: Exception) { -1 }
            DiagnosticLog.info(TAG, "switchSource begin; path=$stagedPath; isVideo=$isVideo; mediaInfo=${describeMedia(mediaPath)}; statusBefore=$beforeStatus")
            val res = svc.switchSource(stagedPath, if (isVideo) 2 else 1)
            val loopResult = try { svc.setLoop(isVideo) } catch (e: Exception) {
                DiagnosticLog.error(TAG, "setLoop failed; requested=$isVideo", e)
                Int.MIN_VALUE
            }
            val afterStatus = try { svc.getStatus() } catch (_: Exception) { -1 }
            val running = svc.isRunning
            DiagnosticLog.info(TAG, "switchSource end; switchResult=$res; loopRequested=$isVideo; loopResult=$loopResult; statusAfter=$afterStatus; running=$running; path=$stagedPath")
            running
        } catch (e: Exception) {
            DiagnosticLog.error(TAG, "switchSourceStaged failed", e)
            false
        }
    }

    /** Stop injection and restore normal camera behaviour. */
    fun stopInjection() {
        DiagnosticLog.info(TAG, "stopInjection requested; binder=$binderName; hasProxy=${proxy != null}")
        try { proxy?.stop() } catch (_: Exception) {}
        RootManager.runCommands(
            "pkill -9 -x vcplax 2>/dev/null || killall -9 vcplax 2>/dev/null || true",
            "rm -f $STAGE_DIR/media_* 2>/dev/null || true"
        )
        if (selinuxWasEnforcing) {
            RootManager.runCommand("setenforce 1 2>/dev/null || true")
        }
        proxy       = null
        initialized = false
        DiagnosticLog.info(TAG, "stopInjection completed; vcplax killed and SELinux restored")
    }

    fun setRotation(degrees: Int) {
        try { proxy?.setRotation(degrees) } catch (_: Exception) {}
    }

    fun setMirror(enabled: Boolean) {
        try { proxy?.setMirror(enabled) } catch (_: Exception) {}
    }

    fun getStatus(): Int = try { proxy?.getStatus() ?: -1 } catch (_: Exception) { -1 }

    val isRunning: Boolean
        get() = try {
            val p = proxy
            p != null && p.asBinder().isBinderAlive && p.isRunning
        } catch (_: Exception) {
            false
        }

    fun getProxy(): VcamBinderProxy? = proxy

    /**
     * Read media metadata without decoding frames. This is diagnostic-only and
     * deliberately reports the original app-private file, not the staged copy.
     */
    private fun describeMedia(path: String): String {
        val file = File(path)
        if (!file.exists()) return "exists=false;path=$path"
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(path)
            val get = { key: Int -> retriever.extractMetadata(key) ?: "?" }
            "exists=true;size=${file.length()};ext=${file.extension.ifBlank { "?" }};mime=${get(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)};durationMs=${get(MediaMetadataRetriever.METADATA_KEY_DURATION)};width=${get(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)};height=${get(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)};fps=${get(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)};bitrate=${get(MediaMetadataRetriever.METADATA_KEY_BITRATE)};rotation=${get(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)};frames=${get(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)}"
        } catch (e: Exception) {
            "exists=true;size=${file.length()};ext=${file.extension.ifBlank { "?" }};metadataError=${e.javaClass.simpleName}:${e.message}"
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }

    private fun readDurationMs(path: String): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(path)
            (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L).coerceAtLeast(1L)
        } catch (_: Exception) {
            1L
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private fun getOrCreateServiceName(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        var name  = prefs.getString(KEY_SVC, null)
        if (!name.isNullOrEmpty()) return name

        // Blend in with existing system services
        name = try {
            val services = Class.forName("android.os.ServiceManager")
                .getMethod("listServices")
                .invoke(null) as? Array<*>
            if (!services.isNullOrEmpty()) {
                val base = services[Random().nextInt(services.size)] as? String ?: ""
                base + randomString(1, 3)
            } else {
                randomString(6, 12)
            }
        } catch (_: Exception) {
            randomString(6, 12)
        }

        prefs.edit().putString(KEY_SVC, name).apply()
        return name
    }

    private fun randomString(min: Int, max: Int): String {
        val len = Random().nextInt(max - min + 1) + min
        return (1..len).map { ('a'..'z').random() }.joinToString("")
    }
}
