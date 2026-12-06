package com.buddyai.assistant

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.getcapacitor.BridgeActivity

class MainActivity : BridgeActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        registerPlugin(BuddyNativePlugin::class.java)
        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        applySystemBars(darkTheme = true)

        val contentRoot = findViewById<View>(android.R.id.content)
        ViewCompat.setOnApplyWindowInsetsListener(contentRoot) { view, insets ->
            val sysBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(sysBars.left, sysBars.top, sysBars.right, maxOf(sysBars.bottom, ime.bottom))
            WindowInsetsCompat.CONSUMED
        }

        bridge?.webView?.apply {
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            settings.mediaPlaybackRequiresUserGesture = false
            settings.cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
        }
        handleWakeIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleWakeIntent(intent)
    }

    fun applySystemBars(darkTheme: Boolean) {
        val bg = Color.parseColor(if (darkTheme) "#08090B" else "#F4F7FB")
        window.statusBarColor = bg
        window.navigationBarColor = bg
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = !darkTheme
        controller.isAppearanceLightNavigationBars = !darkTheme
    }

    private fun handleWakeIntent(incomingIntent: Intent?) {
        val dataUri = incomingIntent?.data
        if (incomingIntent?.action == Intent.ACTION_VIEW &&
            dataUri != null &&
            dataUri.scheme == "com.buddyai.assistant" &&
            dataUri.host == "auth"
        ) {
            val authToken = dataUri.getQueryParameter("token")?.trim().orEmpty()
            incomingIntent.data = null
            if (authToken.isNotEmpty()) {
                val safeTok = authToken.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "")
                bridge?.webView?.post {
                    bridge?.webView?.evaluateJavascript(
                        "window.__buddyPendingGoogleToken='$safeTok';window.dispatchEvent(new CustomEvent('buddyGoogleAuthToken',{detail:{token:'$safeTok'}}));",
                        null
                    )
                }
            }
        }
        val wakeCommand = incomingIntent?.getStringExtra(BuddyAssistantService.EXTRA_WAKE_COMMAND) ?: return
        incomingIntent.removeExtra(BuddyAssistantService.EXTRA_WAKE_COMMAND)
        val escaped = wakeCommand.replace("\\", "\\\\").replace("'", "\\'").replace("\n", " ")
        bridge?.webView?.post {
            bridge?.webView?.evaluateJavascript(
                "window.dispatchEvent(new CustomEvent('buddyWakeCommand', { detail: { command: '$escaped' } }));",
                null
            )
        }
    }
}
