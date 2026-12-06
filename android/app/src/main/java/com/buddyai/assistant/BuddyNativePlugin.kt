package com.buddyai.assistant

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.getcapacitor.JSObject
import com.getcapacitor.PermissionState
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import com.getcapacitor.annotation.Permission
import com.getcapacitor.annotation.PermissionCallback

@CapacitorPlugin(
    name = "BuddyNative",
    permissions = [
        Permission(alias = "microphone", strings = [Manifest.permission.RECORD_AUDIO]),
        Permission(alias = "notifications", strings = [Manifest.permission.POST_NOTIFICATIONS])
    ]
)
class BuddyNativePlugin : Plugin() {

    @PluginMethod
    fun openApp(call: PluginCall) {
        val packageName = call.getString("packageName", "")?.trim().orEmpty()
        val action = call.getString("action", "")?.trim().orEmpty()
        val playStoreUrl = call.getString("playStoreUrl", "")?.trim().orEmpty()
        val webUrl = call.getString("webUrl", "")?.trim().orEmpty()

        val result = JSObject()
        val pm = context.packageManager

        if (action.isNotEmpty()) {
            try {
                val actionIntent = Intent(action).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (actionIntent.resolveActivity(pm) != null) {
                    context.startActivity(actionIntent)
                    result.put("opened", true)
                    result.put("method", "system_action")
                    call.resolve(result)
                    return
                }
            } catch (_: Exception) {
            }
        }

        if (packageName.isNotEmpty()) {
            val launchIntent = pm.getLaunchIntentForPackage(packageName)
            if (launchIntent != null) {
                try {
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(launchIntent)
                    result.put("opened", true)
                    result.put("method", "package")
                    call.resolve(result)
                    return
                } catch (_: Exception) {
                }
            }

            val openedPlay = launchPlayStoreUri(packageName, playStoreUrl)
            result.put("opened", false)
            result.put("openedPlayStore", openedPlay)
            call.resolve(result)
            return
        }

        if (webUrl.startsWith("https://")) {
            val openedWeb = openBrowserUri(webUrl)
            result.put("opened", openedWeb)
            result.put("method", "web")
            call.resolve(result)
            return
        }

        val openedStoreSearch = if (playStoreUrl.startsWith("https://")) openBrowserUri(playStoreUrl) else false
        result.put("opened", false)
        result.put("openedPlayStore", openedStoreSearch)
        call.resolve(result)
    }

    @PluginMethod
    fun openPlayStore(call: PluginCall) {
        val packageName = call.getString("packageName", "")?.trim().orEmpty()
        val playStoreUrl = call.getString("playStoreUrl", "")?.trim().orEmpty()
        val result = JSObject()

        if (packageName.isNotEmpty() && isPackageInstalled(packageName)) {
            result.put("alreadyInstalled", true)
            result.put("openedPlayStore", false)
            call.resolve(result)
            return
        }

        val opened = launchPlayStoreUri(packageName, playStoreUrl)
        result.put("alreadyInstalled", false)
        result.put("openedPlayStore", opened)
        call.resolve(result)
    }

    @PluginMethod
    fun scheduleNotification(call: PluginCall) {
        val id = call.getString("id", "")?.trim().orEmpty()
        val title = call.getString("title", "Buddy 2.0 Reminder") ?: "Buddy 2.0 Reminder"
        val body = call.getString("body", "Scheduled reminder") ?: "Scheduled reminder"
        val triggerAtMs = call.getDouble("triggerAtMs")?.toLong() ?: 0L

        if (id.isEmpty() || triggerAtMs <= System.currentTimeMillis()) {
            call.resolve(JSObject().put("scheduled", false))
            return
        }

        BuddyReminderReceiver.scheduleAlarm(context, id, title, body, triggerAtMs, persist = true)
        call.resolve(JSObject().put("scheduled", true))
    }

    @PluginMethod
    fun cancelNotification(call: PluginCall) {
        val id = call.getString("id", "")?.trim().orEmpty()
        if (id.isNotEmpty()) {
            BuddyReminderReceiver.cancelAlarm(context, id)
        }
        call.resolve(JSObject().put("cancelled", true))
    }

    @PluginMethod
    fun startBackgroundAssistant(call: PluginCall) {
        val hasMic = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            call.reject("Microphone permission is required.")
            return
        }

        val wakeWord = call.getString("wakeWord", "hey buddy") ?: "hey buddy"
        val svcIntent = Intent(context, BuddyAssistantService::class.java).apply {
            putExtra(BuddyAssistantService.EXTRA_WAKE_WORD, wakeWord)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(svcIntent)
            } else {
                context.startService(svcIntent)
            }
            call.resolve(JSObject().put("running", true))
        } catch (ex: Exception) {
            call.reject("Could not start background service: ${ex.message}")
        }
    }

    @PluginMethod
    fun stopBackgroundAssistant(call: PluginCall) {
        context.stopService(Intent(context, BuddyAssistantService::class.java))
        context.getSharedPreferences(BuddyAssistantService.PREFS_SERVICE, 0)
            .edit()
            .putBoolean(BuddyAssistantService.KEY_BG_ENABLED, false)
            .apply()
        call.resolve(JSObject().put("running", false))
    }

    @PluginMethod
    fun getAssistantStatus(call: PluginCall) {
        val hasMic = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val hasNotif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        call.resolve(
            JSObject()
                .put("running", BuddyAssistantService.isServiceRunning)
                .put("microphone", hasMic)
                .put("notifications", hasNotif)
        )
    }

    @PluginMethod
    fun requestAssistantPermissions(call: PluginCall) {
        val aliases = mutableListOf<String>()
        if (getPermissionState("microphone") != PermissionState.GRANTED) {
            aliases.add("microphone")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            getPermissionState("notifications") != PermissionState.GRANTED
        ) {
            aliases.add("notifications")
        }
        if (aliases.isEmpty()) {
            resolvePermissionStatus(call)
            return
        }
        requestPermissionForAliases(aliases.toTypedArray(), call, "onAssistantPermissionsResult")
    }

    @PermissionCallback
    private fun onAssistantPermissionsResult(call: PluginCall) {
        resolvePermissionStatus(call)
    }

    @PluginMethod
    fun openBatteryOptimizationSettings(call: PluginCall) {
        try {
            val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            call.resolve(JSObject().put("opened", true))
        } catch (_: Exception) {
            val fallback = Intent(Settings.ACTION_SETTINGS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            context.startActivity(fallback)
            call.resolve(JSObject().put("opened", true))
        }
    }

    @PluginMethod
    fun playStartupChime(call: PluginCall) {
        playRawResource(R.raw.buddy_startup)
        call.resolve(JSObject().put("played", true))
    }

    @PluginMethod
    fun playNotificationChime(call: PluginCall) {
        playRawResource(R.raw.buddy_notify)
        call.resolve(JSObject().put("played", true))
    }

    private fun resolvePermissionStatus(call: PluginCall) {
        val hasMic = getPermissionState("microphone") == PermissionState.GRANTED
        val hasNotif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getPermissionState("notifications") == PermissionState.GRANTED
        } else {
            true
        }
        call.resolve(JSObject().put("microphone", hasMic).put("notifications", hasNotif))
    }

    private fun isPackageInstalled(pkg: String): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(pkg, 0)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun launchPlayStoreUri(packageName: String, webFallback: String): Boolean {
        if (packageName.isNotEmpty()) {
            try {
                val marketIntent = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("market://details?id=${Uri.encode(packageName)}")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(marketIntent)
                return true
            } catch (_: Exception) {
            }
        }
        return if (webFallback.startsWith("https://")) openBrowserUri(webFallback) else false
    }

    private fun openBrowserUri(url: String): Boolean {
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun playRawResource(resId: Int) {
        try {
            val mp = MediaPlayer.create(context, resId) ?: return
            mp.setOnCompletionListener { player ->
                try { player.release() } catch (_: Exception) {}
            }
            mp.setOnErrorListener { player, _, _ ->
                try { player.release() } catch (_: Exception) {}
                true
            }
            mp.start()
        } catch (_: Exception) {
        }
    }
}
