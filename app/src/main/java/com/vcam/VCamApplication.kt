package com.vcam

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.vcam.ui.PreviewActivity
import com.vcam.utils.DiagnosticLog

/**
 * Application entry point providing consistent cross-device compatibility:
 *  - Safe Android 15 (API 35) edge-to-edge WindowInsets handling for all full-screen activities
 *    so top bars never collide with notches/status bars and bottom content never hides behind
 *    gesture or 3-button navigation bars.
 *  - Readable dark status/navigation bar icons on light surfaces across Android 8–15.
 */
class VCamApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        DiagnosticLog.initialize(this)

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (activity is PreviewActivity) return
                configureSystemBars(activity)
            }

            override fun onActivityStarted(activity: Activity) {
                if (activity is PreviewActivity) return
                applySystemBarInsets(activity)
            }

            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    private fun configureSystemBars(activity: Activity) {
        val window = activity.window ?: return
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = true
        controller.isAppearanceLightNavigationBars = true
    }

    private fun applySystemBarInsets(activity: Activity) {
        if (activity !is AppCompatActivity) return
        val content = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        val rootView: View = content.getChildAt(0) ?: return
        if (rootView.getTag(R.id.tag_insets_applied) == true) return
        rootView.setTag(R.id.tag_insets_applied, true)

        val initialLeft = rootView.paddingLeft
        val initialTop = rootView.paddingTop
        val initialRight = rootView.paddingRight
        val initialBottom = rootView.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(rootView) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.updatePadding(
                left = initialLeft + bars.left,
                top = initialTop + bars.top,
                right = initialRight + bars.right,
                bottom = initialBottom + maxOf(bars.bottom, ime.bottom)
            )
            insets
        }
        ViewCompat.requestApplyInsets(rootView)
    }
}
