package com.vcam.utils

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.net.Uri
import java.io.File
import java.io.FileOutputStream

/**
 * Manages 8 media slots:
 *   - Slots 1-4: images
 *   - Slots 5-8: videos
 *
 * Files are copied to internal storage so they persist and are accessible by root.
 * Supports per-slot rotation (stored in SharedPreferences).
 */
object MediaSlotManager {

    private const val PREFS = "vcam_slots_v2"

    /** Copy URI content to internal slot file and save the path. */
    fun setSlot(context: Context, slot: Int, uri: Uri, isVideo: Boolean) {
        val ext  = if (isVideo) "mp4" else "jpg"
        val dest = slotFile(context, slot, ext)
        context.contentResolver.openInputStream(uri)?.use { ins ->
            FileOutputStream(dest).use { out -> ins.copyTo(out) }
        }
        dest.setReadable(true, false)
        prefs(context).edit()
            .putString("path_$slot", dest.absolutePath)
            .putBoolean("video_$slot", isVideo)
            .putInt("rotation_$slot", 0)   // reset rotation on new media
            .apply()
    }

    fun getSlotPath(context: Context, slot: Int): String? =
        prefs(context).getString("path_$slot", null)?.let {
            if (File(it).exists()) it else null
        }

    fun isSlotVideo(context: Context, slot: Int): Boolean =
        prefs(context).getBoolean("video_$slot", slot >= 5)

    fun isSlotSet(context: Context, slot: Int): Boolean =
        getSlotPath(context, slot) != null

    /** Returns slot 1 if populated, otherwise the first populated slot in 1..8. */
    fun getFirstSetSlot(context: Context): Int? =
        (1..8).firstOrNull { isSlotSet(context, it) }

    fun clearSlot(context: Context, slot: Int) {
        val path = prefs(context).getString("path_$slot", null)
        path?.let { File(it).delete() }
        prefs(context).edit()
            .remove("path_$slot")
            .remove("video_$slot")
            .remove("rotation_$slot")
            .apply()
    }

    // ── Rotation ─────────────────────────────────────────────────────

    /** Returns the current stored rotation for a slot (0, 90, 180, 270). */
    fun getSlotRotation(context: Context, slot: Int): Int =
        prefs(context).getInt("rotation_$slot", 0)

    /** Increments slot rotation by 90° (0→90→180→270→0) and saves it. */
    fun rotateSlot(context: Context, slot: Int): Int {
        val current = getSlotRotation(context, slot)
        val next = (current + 90) % 360
        prefs(context).edit().putInt("rotation_$slot", next).apply()
        return next
    }

    /** Set rotation to an exact value. */
    fun setSlotRotation(context: Context, slot: Int, degrees: Int) {
        prefs(context).edit().putInt("rotation_$slot", degrees % 360).apply()
    }

    // ── Thumbnail ────────────────────────────────────────────────────

    /** Get first-frame thumbnail for the slot with rotation applied, downsampled safely to avoid OOM. */
    fun getThumbnail(context: Context, slot: Int, maxDim: Int = 1080): Bitmap? {
        val path = getSlotPath(context, slot) ?: return null
        val raw: Bitmap? = if (isSlotVideo(context, slot)) {
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(path)
                mmr.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            } catch (_: Exception) {
                null
            } finally {
                try { mmr.release() } catch (_: Exception) {}
            }
        } else {
            decodeSampledBitmap(path, maxDim)
        }
        raw ?: return null
        val rotation = getSlotRotation(context, slot)
        return if (rotation != 0) {
            val m = Matrix().apply { postRotate(rotation.toFloat()) }
            try {
                Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
                    .also { if (it !== raw) raw.recycle() }
            } catch (_: OutOfMemoryError) {
                raw
            }
        } else raw
    }

    private fun decodeSampledBitmap(path: String, maxDim: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sample = 1
            while ((bounds.outWidth / (sample * 2)) >= maxDim ||
                   (bounds.outHeight / (sample * 2)) >= maxDim) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeFile(path, opts)
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    private fun slotFile(context: Context, slot: Int, ext: String): File {
        val dir = File(context.filesDir, "slots").also {
            it.mkdirs()
            it.setReadable(true, false)
            it.setExecutable(true, false)
        }
        return File(dir, "slot_$slot.$ext")
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
