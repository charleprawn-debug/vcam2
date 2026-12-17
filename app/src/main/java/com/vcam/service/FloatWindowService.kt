package com.vcam.service

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.*
import android.view.animation.OvershootInterpolator
import android.widget.*
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.vcam.R
import com.vcam.ui.MainActivity
import com.vcam.ui.PreviewActivity
import com.vcam.utils.MediaSlotManager

class FloatWindowService : Service() {

    companion object {
        const val ACTION_START          = "com.vcam.float.START"
        const val ACTION_STOP_FLOAT     = "com.vcam.float.STOP"
        const val ACTION_UPDATE_STATUS  = "com.vcam.float.UPDATE_STATUS"
        const val EXTRA_TARGET_NAME     = "float_target_name"
        const val EXTRA_IS_VIDEO        = "float_is_video"
        const val EXTRA_IS_BRIDGE       = "float_is_bridge"
        const val ACTION_ROTATE         = "com.vcam.float.ROTATE"
        const val ACTION_MIRROR         = "com.vcam.float.MIRROR"
        const val ACTION_STOP_VCAM      = "com.vcam.float.STOP_VCAM"
        const val ACTION_SWITCH_SLOT    = "com.vcam.float.SWITCH_SLOT"
        const val EXTRA_SLOT            = "slot_number"

        // Zoom actions
        const val ACTION_ZOOM_IN        = "com.vcam.float.ZOOM_IN"
        const val ACTION_ZOOM_OUT       = "com.vcam.float.ZOOM_OUT"
        const val EXTRA_ZOOM_FACTOR     = "zoom_factor"

        // Scale actions
        const val ACTION_SCALE_UP       = "com.vcam.float.SCALE_UP"
        const val ACTION_SCALE_DOWN     = "com.vcam.float.SCALE_DOWN"
        const val EXTRA_SCALE_FACTOR    = "scale_factor"

        // Pan actions
        const val ACTION_PAN_UP         = "com.vcam.float.PAN_UP"
        const val ACTION_PAN_DOWN       = "com.vcam.float.PAN_DOWN"
        const val ACTION_PAN_LEFT       = "com.vcam.float.PAN_LEFT"
        const val ACTION_PAN_RIGHT      = "com.vcam.float.PAN_RIGHT"
        const val ACTION_PAN_RESET      = "com.vcam.float.PAN_RESET"
        const val EXTRA_PAN_X           = "pan_x"
        const val EXTRA_PAN_Y           = "pan_y"

        private const val CHANNEL_ID    = "vcam_float_channel"
        private const val NOTIF_ID      = 1002

        private const val ZOOM_STEP     = 0.25f
        private const val ZOOM_MIN      = 1.0f
        private const val ZOOM_MAX      = 5.0f
        private const val SCALE_STEP    = 0.1f
        private const val SCALE_MIN     = 0.3f
        private const val SCALE_MAX     = 2.0f
        private const val PAN_STEP      = 40   // pixels per tap
    }

    private var windowManager: WindowManager? = null
    private var floatView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var currentRotation = 0
    private var isMirrored = false
    private var activeSlot = 1
    private var isExpanded = false
    private var isExtraVisible = false
    private var currentMode = "images"  // "images" or "videos"
    private var isBridgeMode = false

    // Zoom, scale, pan state
    private var zoomFactor = 1.0f
    private var scaleFactor = 1.0f
    private var panX = 0
    private var panY = 0

    private val slotBtnIds = listOf(
        R.id.btn_slot_1, R.id.btn_slot_2, R.id.btn_slot_3, R.id.btn_slot_4
    )

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val targetName = intent.getStringExtra(EXTRA_TARGET_NAME) ?: "All Apps"
                val isVideo    = intent.getBooleanExtra(EXTRA_IS_VIDEO, false)
                isBridgeMode   = intent.getBooleanExtra(EXTRA_IS_BRIDGE, false)
                startForegroundCompat(buildNotification(targetName, isVideo))
                if (Settings.canDrawOverlays(this)) {
                    showFloatWindow(targetName, isVideo)
                }
            }
            ACTION_STOP_FLOAT -> {
                removeFloatWindow()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundCompat(notification: Notification) {
        try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIF_ID, notification, type)
        } catch (_: Exception) {
            try { startForeground(NOTIF_ID, notification) } catch (_: Exception) {}
        }
    }

    private fun sendControlBroadcast(intent: Intent) {
        sendBroadcast(intent.setPackage(packageName))
    }

    override fun onDestroy() { removeFloatWindow(); super.onDestroy() }

    // ── Float window ──────────────────────────────────────────────────

    private fun showFloatWindow(targetName: String, isVideo: Boolean) {
        if (floatView != null) return

        val view = LayoutInflater.from(this).inflate(R.layout.float_window, null)

        // Status labels
        view.findViewById<TextView>(R.id.tv_float_target)?.text =
            if (targetName.length > 18) targetName.take(16) + "…" else targetName
        if (isBridgeMode) {
            // OBS frames are the only source in this session. Hide local slots
            // and retain only non-source controls such as rotate, mirror and stop.
            view.findViewById<View>(R.id.float_source_tabs)?.visibility = View.GONE
            view.findViewById<View>(R.id.float_source_slots)?.visibility = View.GONE
            view.findViewById<View>(R.id.float_source_divider)?.visibility = View.GONE
            view.findViewById<TextView>(R.id.tv_float_type)?.text =
                getString(R.string.float_obs_live)
            view.findViewById<TextView>(R.id.tv_float_slot)?.text =
                getString(R.string.float_obs_live)
        } else {
            updateTypeLabel(view, activeSlot)
        }

        // ── Mode tabs (Images / Videos) ──
        val tabImages = view.findViewById<TextView>(R.id.btn_tab_images)
        val tabVideos = view.findViewById<TextView>(R.id.btn_tab_videos)

        tabImages?.setOnClickListener {
            if (currentMode != "images") {
                currentMode = "images"
                activeSlot = 1
                updateModeTabs(view)
                updateSlotButtonVisuals(view, activeSlot)
                updateTypeLabel(view, activeSlot)
                sendControlBroadcast(Intent(ACTION_SWITCH_SLOT).putExtra(EXTRA_SLOT, activeSlot))
            }
        }

        tabVideos?.setOnClickListener {
            if (currentMode != "videos") {
                currentMode = "videos"
                activeSlot = 5
                updateModeTabs(view)
                updateSlotButtonVisuals(view, activeSlot)
                updateTypeLabel(view, activeSlot)
                sendControlBroadcast(Intent(ACTION_SWITCH_SLOT).putExtra(EXTRA_SLOT, activeSlot))
            }
        }

        // ── Slot buttons (1-4 map to images 1-4 or videos 5-8) ──
        slotBtnIds.forEachIndexed { idx, btnId ->
            val slot = idx + 1
            view.findViewById<TextView>(btnId)?.setOnClickListener {
                val actualSlot = if (currentMode == "videos") slot + 4 else slot
                switchToSlot(view, actualSlot)
            }
        }
        updateModeTabs(view)
        updateSlotButtonVisuals(view, activeSlot)

        // ── FAB main bubble — toggle expand/collapse ──
        val fabMain = view.findViewById<ImageView>(R.id.float_fab_main)
        val panel   = view.findViewById<View>(R.id.float_expanded_panel)

        fabMain?.setOnClickListener {
            if (isExpanded) collapsePanel(fabMain, panel)
            else            expandPanel(fabMain, panel)
        }

        // ── Expand/collapse arrow button (toggles extra controls) ──
        view.findViewById<Button>(R.id.btn_float_expand)?.setOnClickListener {
            val extra = view.findViewById<View>(R.id.float_extra_controls)
            if (extra != null) {
                isExtraVisible = !isExtraVisible
                extra.visibility = if (isExtraVisible) View.VISIBLE else View.GONE
                val btn = it as Button
                btn.text = if (isExtraVisible) "▲ إخفاء الأزرار" else "▼ المزيد من الأزرار"
                animateBounce(it)
            }
        }

        // ── Preview ──
        view.findViewById<ImageButton>(R.id.btn_float_preview)?.setOnClickListener {
            openPreview(activeSlot)
        }

        // ── Rotate ──
        view.findViewById<ImageButton>(R.id.btn_float_rotate)?.setOnClickListener {
            currentRotation = (currentRotation + 90) % 360
            MediaSlotManager.setSlotRotation(this, activeSlot, currentRotation)
            sendControlBroadcast(Intent(ACTION_ROTATE).putExtra("rotation", currentRotation))
            view.findViewById<TextView>(R.id.tv_rotate_label)?.text = "${currentRotation}°"
            animateBounce(it)
        }

        // ── Mirror ──
        view.findViewById<ImageButton>(R.id.btn_float_mirror)?.let { btn ->
            btn.setOnClickListener {
                isMirrored = !isMirrored
                btn.alpha = if (isMirrored) 1f else 0.45f
                view.findViewById<TextView>(R.id.tv_mirror_label)?.apply {
                    text = if (isMirrored) "عكس ✓" else "عكس"
                    setTextColor(if (isMirrored) 0xFF4F8EF7.toInt() else 0xFF888888.toInt())
                }
                view.findViewById<TextView>(R.id.tv_float_mirror)?.text =
                    getString(if (isMirrored) R.string.mirror_on else R.string.mirror_off)
                sendControlBroadcast(Intent(ACTION_MIRROR).putExtra("mirror", isMirrored))
                animateBounce(it)
            }
        }

        // ── Stop ──
        view.findViewById<ImageButton>(R.id.btn_float_stop)?.setOnClickListener {
            sendControlBroadcast(Intent(ACTION_STOP_VCAM))
            removeFloatWindow()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }

        // ── ZOOM IN ──
        view.findViewById<android.widget.Button>(R.id.btn_float_zoom_in)?.setOnClickListener {
            zoomFactor = (zoomFactor + ZOOM_STEP).coerceAtMost(ZOOM_MAX)
            updateZoomLabel(view)
            sendControlBroadcast(Intent(ACTION_ZOOM_IN).putExtra(EXTRA_ZOOM_FACTOR, zoomFactor))
            animateBounce(it)
        }

        // ── ZOOM OUT ──
        view.findViewById<android.widget.Button>(R.id.btn_float_zoom_out)?.setOnClickListener {
            zoomFactor = (zoomFactor - ZOOM_STEP).coerceAtLeast(ZOOM_MIN)
            updateZoomLabel(view)
            sendControlBroadcast(Intent(ACTION_ZOOM_OUT).putExtra(EXTRA_ZOOM_FACTOR, zoomFactor))
            animateBounce(it)
        }

        // ── SCALE UP ──
        view.findViewById<android.widget.Button>(R.id.btn_float_scale_up)?.setOnClickListener {
            scaleFactor = (scaleFactor + SCALE_STEP).coerceAtMost(SCALE_MAX)
            updateScaleLabel(view)
            sendControlBroadcast(Intent(ACTION_SCALE_UP).putExtra(EXTRA_SCALE_FACTOR, scaleFactor))
            animateBounce(it)
        }

        // ── SCALE DOWN ──
        view.findViewById<android.widget.Button>(R.id.btn_float_scale_down)?.setOnClickListener {
            scaleFactor = (scaleFactor - SCALE_STEP).coerceAtLeast(SCALE_MIN)
            updateScaleLabel(view)
            sendControlBroadcast(Intent(ACTION_SCALE_DOWN).putExtra(EXTRA_SCALE_FACTOR, scaleFactor))
            animateBounce(it)
        }

        // ── PAN UP ──
        view.findViewById<android.widget.Button>(R.id.btn_float_pan_up)?.setOnClickListener {
            panY -= PAN_STEP
            sendControlBroadcast(Intent(ACTION_PAN_UP).putExtra(EXTRA_PAN_X, panX).putExtra(EXTRA_PAN_Y, panY))
            animateBounce(it)
        }

        // ── PAN DOWN ──
        view.findViewById<android.widget.Button>(R.id.btn_float_pan_down)?.setOnClickListener {
            panY += PAN_STEP
            sendControlBroadcast(Intent(ACTION_PAN_DOWN).putExtra(EXTRA_PAN_X, panX).putExtra(EXTRA_PAN_Y, panY))
            animateBounce(it)
        }

        // ── PAN LEFT ──
        view.findViewById<android.widget.Button>(R.id.btn_float_pan_left)?.setOnClickListener {
            panX -= PAN_STEP
            sendControlBroadcast(Intent(ACTION_PAN_LEFT).putExtra(EXTRA_PAN_X, panX).putExtra(EXTRA_PAN_Y, panY))
            animateBounce(it)
        }

        // ── PAN RIGHT ──
        view.findViewById<android.widget.Button>(R.id.btn_float_pan_right)?.setOnClickListener {
            panX += PAN_STEP
            sendControlBroadcast(Intent(ACTION_PAN_RIGHT).putExtra(EXTRA_PAN_X, panX).putExtra(EXTRA_PAN_Y, panY))
            animateBounce(it)
        }

        // ── PAN RESET ──
        view.findViewById<android.widget.Button>(R.id.btn_float_pan_reset)?.setOnClickListener {
            panX = 0; panY = 0
            zoomFactor = 1.0f; scaleFactor = 1.0f
            updateZoomLabel(view)
            updateScaleLabel(view)
            sendControlBroadcast(Intent(ACTION_PAN_RESET)
                .putExtra(EXTRA_PAN_X, 0)
                .putExtra(EXTRA_PAN_Y, 0)
                .putExtra(EXTRA_ZOOM_FACTOR, 1.0f)
                .putExtra(EXTRA_SCALE_FACTOR, 1.0f))
            animateBounce(it)
        }

        // Window params
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; x = 24; y = 200 }

        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        windowManager = wm; layoutParams = lp; floatView = view

        // Drag on FAB bubble
        fabMain?.setOnTouchListener(DragTouchListener(view, wm, lp) {
            // onClick after drag — toggle
            if (isExpanded) collapsePanel(fabMain, panel)
            else            expandPanel(fabMain, panel)
        })

        try {
            wm.addView(view, lp)
            // Pulse animation on the FAB to attract attention
            pulseFab(fabMain)
        } catch (_: Exception) {
            floatView = null
        }
    }

    // ── Label helpers ─────────────────────────────────────────────────

    private fun updateZoomLabel(view: View) {
        view.findViewById<TextView>(R.id.tv_float_zoom_label)?.text =
            String.format("%.1f×", zoomFactor)
    }

    private fun updateScaleLabel(view: View) {
        view.findViewById<TextView>(R.id.tv_float_scale_label)?.text =
            "${(scaleFactor * 100).toInt()}%"
    }

    private fun updateModeTabs(view: View) {
        val tabImages = view.findViewById<TextView>(R.id.btn_tab_images)
        val tabVideos = view.findViewById<TextView>(R.id.btn_tab_videos)
        if (currentMode == "images") {
            tabImages?.setTextColor(0xFFFFFFFF.toInt())
            tabImages?.setBackgroundResource(R.drawable.bg_slot_btn_active)
            tabVideos?.setTextColor(0xFFAAAAAA.toInt())
            tabVideos?.setBackgroundResource(R.drawable.bg_slot_btn_inactive)
        } else {
            tabVideos?.setTextColor(0xFFFFFFFF.toInt())
            tabVideos?.setBackgroundResource(R.drawable.bg_slot_btn_video_active)
            tabImages?.setTextColor(0xFFAAAAAA.toInt())
            tabImages?.setBackgroundResource(R.drawable.bg_slot_btn_inactive)
        }
    }

    // ── Expand / Collapse animations ──────────────────────────────────

    private fun expandPanel(fab: ImageView?, panel: View?) {
        panel ?: return; fab ?: return
        isExpanded = true
        panel.visibility = View.VISIBLE
        panel.alpha = 0f
        panel.scaleX = 0.8f
        panel.scaleY = 0.8f
        panel.animate()
            .alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(220)
            .setInterpolator(OvershootInterpolator(1.2f))
            .start()
        // Rotate FAB icon 45° to indicate "open"
        fab.animate().rotation(45f).setDuration(200).start()
    }

    private fun collapsePanel(fab: ImageView?, panel: View?) {
        panel ?: return; fab ?: return
        isExpanded = false
        isExtraVisible = false
        panel.animate()
            .alpha(0f).scaleX(0.8f).scaleY(0.8f)
            .setDuration(160)
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    panel.visibility = View.GONE
                    panel.animate().setListener(null)
                }
            }).start()
        fab.animate().rotation(0f).setDuration(180).start()
    }

    private fun pulseFab(fab: ImageView?) {
        fab ?: return
        val pulse = ObjectAnimator.ofFloat(fab, "scaleX", 1f, 1.15f, 1f).apply {
            duration = 700; repeatCount = 2
        }
        val pulseY = ObjectAnimator.ofFloat(fab, "scaleY", 1f, 1.15f, 1f).apply {
            duration = 700; repeatCount = 2
        }
        pulse.start(); pulseY.start()
    }

    private fun animateBounce(v: View) {
        v.animate().scaleX(0.85f).scaleY(0.85f).setDuration(40)
            .withEndAction { v.animate().scaleX(1f).scaleY(1f).setDuration(60).start() }
            .start()
    }

    // ── Slot switching ────────────────────────────────────────────────

    private fun switchToSlot(view: View, slot: Int) {
        if (isBridgeMode) {
            Toast.makeText(this, getString(R.string.bridge_source_locked), Toast.LENGTH_SHORT).show()
            return
        }
        if (!MediaSlotManager.isSlotSet(this, slot)) {
            Toast.makeText(this, getString(R.string.slot_not_set, slot), Toast.LENGTH_SHORT).show()
            return
        }
        activeSlot = slot

        // Sync rotation from stored slot rotation
        currentRotation = MediaSlotManager.getSlotRotation(this, slot)
        view.findViewById<TextView>(R.id.tv_rotate_label)?.text = "${currentRotation}°"

        // Reset zoom/scale/pan for the new slot
        zoomFactor = 1.0f
        scaleFactor = 1.0f
        panX = 0
        panY = 0
        updateZoomLabel(view)
        updateScaleLabel(view)

        updateSlotButtonVisuals(view, slot)
        updateTypeLabel(view, slot)
        sendControlBroadcast(Intent(ACTION_SWITCH_SLOT).putExtra(EXTRA_SLOT, slot))

        // Broadcast current rotation so VCamService applies it to the new slot
        sendControlBroadcast(Intent(ACTION_ROTATE).putExtra("rotation", currentRotation))
        // Broadcast reset zoom/scale/pan
        sendControlBroadcast(Intent(ACTION_PAN_RESET)
            .putExtra(EXTRA_PAN_X, 0)
            .putExtra(EXTRA_PAN_Y, 0)
            .putExtra(EXTRA_ZOOM_FACTOR, 1.0f)
            .putExtra(EXTRA_SCALE_FACTOR, 1.0f))

        Toast.makeText(this, getString(R.string.slot_switched, slot), Toast.LENGTH_SHORT).show()
    }

    private fun updateSlotButtonVisuals(view: View, active: Int) {
        slotBtnIds.forEachIndexed { idx, btnId ->
            val slot = idx + 1
            val actualSlot = if (currentMode == "videos") slot + 4 else slot
            val tv = view.findViewById<TextView>(btnId) ?: return@forEachIndexed
            val isActive = actualSlot == active
            tv.setTextColor(if (isActive) 0xFFFFFFFF.toInt() else 0xFFAAAAAA.toInt())
            tv.setBackgroundResource(
                if (isActive && currentMode == "videos") R.drawable.bg_slot_btn_video_active
                else if (isActive) R.drawable.bg_slot_btn_active
                else R.drawable.bg_slot_btn_inactive
            )
        }
    }

    private fun updateTypeLabel(view: View, slot: Int) {
        view.findViewById<TextView>(R.id.tv_float_type)?.text =
            if (isBridgeMode) getString(R.string.float_obs_live)
            else if (slot >= 5) "🎬 ${slot - 4}" else "📷 $slot"
        view.findViewById<TextView>(R.id.tv_float_slot)?.text =
            if (isBridgeMode) getString(R.string.float_obs_live)
            else "حقل $slot"
    }

    // ── Preview ───────────────────────────────────────────────────────

    private fun openPreview(slot: Int) {
        val intent = Intent(this, PreviewActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
            putExtra(PreviewActivity.EXTRA_SLOT, slot)
        }
        startActivity(intent)
    }

    private fun removeFloatWindow() {
        try { floatView?.let { windowManager?.removeView(it) } } catch (_: Exception) {}
        floatView = null
    }

    // ── Drag listener ─────────────────────────────────────────────────

    private inner class DragTouchListener(
        private val view: View,
        private val wm: WindowManager,
        private val lp: WindowManager.LayoutParams,
        private val onClick: () -> Unit
    ) : View.OnTouchListener {
        private var initX = 0; private var initY = 0
        private var touchX = 0f; private var touchY = 0f
        private var hasMoved = false
        private val touchSlop = ViewConfiguration.get(this@FloatWindowService).scaledTouchSlop

        private fun screenBounds(): Pair<Int, Int> {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val b = wm.currentWindowMetrics.bounds
                b.width() to b.height()
            } else {
                val dm = resources.displayMetrics
                dm.widthPixels to dm.heightPixels
            }
        }

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = lp.x; initY = lp.y
                    touchX = event.rawX; touchY = event.rawY
                    hasMoved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (hasMoved || Math.abs(dx) > touchSlop || Math.abs(dy) > touchSlop) {
                        hasMoved = true
                        val (sw, sh) = screenBounds()
                        val maxX = (sw - view.width).coerceAtLeast(0)
                        val maxY = (sh - view.height).coerceAtLeast(0)
                        lp.x = (initX + dx).coerceIn(0, maxX)
                        lp.y = (initY + dy).coerceIn(0, maxY)
                        try { wm.updateViewLayout(view, lp) } catch (_: Exception) {}
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (!hasMoved) onClick()
                }
            }
            return true
        }
    }

    // ── Notification ──────────────────────────────────────────────────

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel(CHANNEL_ID, "VCam Float Window", NotificationManager.IMPORTANCE_MIN).let {
                getSystemService(NotificationManager::class.java)?.createNotificationChannel(it)
            }
        }
    }

    private fun buildNotification(targetName: String, isVideo: Boolean): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_vcam_notif)
            .setContentTitle("VCam Float — Active")
            .setContentText("Injecting ${if (isVideo) "video" else "image"} → $targetName")
            .setContentIntent(pi).setPriority(NotificationCompat.PRIORITY_MIN).setOngoing(true).build()
    }
}
