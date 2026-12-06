package com.buddyai.assistant

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.core.view.WindowCompat
import com.getcapacitor.BridgeActivity

class MainActivity : BridgeActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        registerPlugin(BuddyNativePlugin::class.java)
        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, true)
        window.statusBarColor = Color.parseColor("#08090B")
        window.navigationBarColor = Color.parseColor("#08090B")

        handleWakeIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleWakeIntent(intent)
    }

    private fun handleWakeIntent(incomingIntent: Intent?) {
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
