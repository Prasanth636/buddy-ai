package com.buddyai.assistant

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

class BuddyBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        BuddyReminderReceiver.rescheduleAllPersisted(context)

        val prefs = context.getSharedPreferences(BuddyAssistantService.PREFS_SERVICE, Context.MODE_PRIVATE)
        val wantsBackground = prefs.getBoolean(BuddyAssistantService.KEY_BG_ENABLED, false)
        val hasMic = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        // Android 14+ restricts starting microphone foreground services directly from BOOT_COMPLETED.
        if (wantsBackground && hasMic && Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                val svcIntent = Intent(context, BuddyAssistantService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(svcIntent)
                } else {
                    context.startService(svcIntent)
                }
            } catch (_: Exception) {
            }
        }
    }
}
