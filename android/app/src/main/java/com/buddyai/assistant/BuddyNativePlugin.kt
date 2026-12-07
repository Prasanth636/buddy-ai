package com.buddyai.assistant

import android.Manifest
import android.app.Activity
import android.app.DownloadManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.SearchManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.telephony.SmsManager
import android.telephony.TelephonyManager
import android.telecom.TelecomManager
import android.util.Base64
import android.util.Log
import android.view.KeyEvent
import androidx.activity.result.ActivityResult
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.getcapacitor.JSObject
import com.getcapacitor.PermissionState
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.ActivityCallback
import com.getcapacitor.annotation.CapacitorPlugin
import com.getcapacitor.annotation.Permission
import com.getcapacitor.annotation.PermissionCallback
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@CapacitorPlugin(
    name = "BuddyNative",
    permissions = [
        Permission(alias = "microphone", strings = [Manifest.permission.RECORD_AUDIO]),
        Permission(alias = "notifications", strings = [Manifest.permission.POST_NOTIFICATIONS]),
        Permission(alias = "camera", strings = [Manifest.permission.CAMERA]),
        Permission(alias = "contacts", strings = [Manifest.permission.READ_CONTACTS]),
        Permission(alias = "call", strings = [Manifest.permission.CALL_PHONE]),
        Permission(alias = "sms", strings = [Manifest.permission.SEND_SMS]),
        Permission(alias = "phone_state", strings = [Manifest.permission.READ_PHONE_STATE]),
        Permission(alias = "answer_calls", strings = [Manifest.permission.ANSWER_PHONE_CALLS])
    ]
)
class BuddyNativePlugin : Plugin() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private var speechActive = false
    private var speechSessionId = 0L

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pendingTtsText: String? = null
    private var pendingTtsId: String? = null
    private var pendingTtsRate: Float = 1.04f
    private val downloadNotifSeq = AtomicInteger(9200)

    @Volatile private var liveAudioRunning = false
    @Volatile private var liveAudioMuted = false
    private val livePlayEpoch = AtomicLong(0L)
    private var liveAudioRecord: AudioRecord? = null
    private var liveAudioTrack: AudioTrack? = null
    private var liveAec: AcousticEchoCanceler? = null
    private var liveNs: NoiseSuppressor? = null
    private var liveCaptureThread: Thread? = null
    private val livePlayExecutor = Executors.newSingleThreadExecutor()

    private var torchEnabled = false
    private var pendingCameraFile: File? = null

    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            torchEnabled = enabled
        }
    }

    override fun load() {
        super.load()
        try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            cm.registerTorchCallback(torchCallback, mainHandler)
        } catch (_: Exception) {
        }
    }

    override fun handleOnDestroy() {
        try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            cm.unregisterTorchCallback(torchCallback)
        } catch (_: Exception) {
        }
        destroySpeechRecognizer()
        stopLiveAudioInternal()
        try {
            livePlayExecutor.shutdownNow()
        } catch (_: Exception) {
        }
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
        ttsReady = false
        super.handleOnDestroy()
    }

    private fun emitJsEvent(eventName: String, detailJson: String = "{}") {
        mainHandler.post {
            bridge?.webView?.evaluateJavascript(
                "window.dispatchEvent(new CustomEvent('$eventName', { detail: $detailJson }));",
                null
            )
        }
    }

    @PluginMethod
    fun openApp(call: PluginCall) {
        val appName = call.getString("appName", "")?.trim().orEmpty().lowercase(Locale.US)
        val packageName = call.getString("packageName", "")?.trim().orEmpty()
        val action = call.getString("action", "")?.trim().orEmpty()
        val playStoreUrl = call.getString("playStoreUrl", "")?.trim().orEmpty()
        val webUrl = call.getString("webUrl", "")?.trim().orEmpty()
        val query = call.getString("query", "")?.trim().orEmpty()

        val result = JSObject()
        val pm = context.packageManager

        if (query.isNotEmpty()) {
            val encoded = Uri.encode(query)
            if (packageName == "com.google.android.youtube" || appName.contains("youtube")) {
                val ytUrl = "https://www.youtube.com/results?search_query=$encoded"
                if (launchPackageUri("com.google.android.youtube", ytUrl) || launchExternalIntent(ytUrl)) {
                    result.put("opened", true).put("method", "youtube_search")
                    call.resolve(result)
                    return
                }
            }
            if (packageName == "com.google.android.googlequicksearchbox" ||
                packageName == "com.android.chrome" ||
                appName.contains("google") ||
                appName.contains("chrome")
            ) {
                try {
                    val searchIntent = Intent(Intent.ACTION_WEB_SEARCH).apply {
                        putExtra(SearchManager.QUERY, query)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    if (searchIntent.resolveActivity(pm) != null) {
                        context.startActivity(searchIntent)
                        result.put("opened", true).put("method", "web_search")
                        call.resolve(result)
                        return
                    }
                } catch (_: Exception) {
                }
                if (launchExternalIntent("https://www.google.com/search?q=$encoded")) {
                    result.put("opened", true).put("method", "google_search_url")
                    call.resolve(result)
                    return
                }
            }
            if (packageName == "com.whatsapp" || appName.contains("whatsapp")) {
                val callMatch = Regex("^(?:video\\s+call|voice\\s+call|call)\\s+(.+)$", RegexOption.IGNORE_CASE).find(query)
                val phoneMatch = if (callMatch == null) Regex("^(\\+?\\d{7,15})\\s*[:\\-]\\s*(.+)$").find(query) else null
                val nameMatch = if (callMatch == null && phoneMatch == null) Regex("^([^:\\-]{2,40})\\s*[:\\-]\\s*(.+)$").find(query) else null
                val waUrl = if (callMatch != null) {
                    val target = callMatch.groupValues[1].trim()
                    val digitsOnly = target.replace(Regex("[^\\d]"), "")
                    val resolved = if (digitsOnly.length >= 7 && !target.any { it.isLetter() }) {
                        normalizePhoneForWhatsApp(digitsOnly)
                    } else {
                        val hit = findContactPhone(target)
                        if (hit != null) normalizePhoneForWhatsApp(hit.second) else ""
                    }
                    if (resolved.isNotEmpty()) "https://api.whatsapp.com/send?phone=$resolved" else "https://api.whatsapp.com/send"
                } else if (phoneMatch != null) {
                    val digits = normalizePhoneForWhatsApp(phoneMatch.groupValues[1])
                    val msg = Uri.encode(phoneMatch.groupValues[2].trim())
                    "https://api.whatsapp.com/send?phone=$digits&text=$msg"
                } else if (nameMatch != null) {
                    val rawTarget = nameMatch.groupValues[1].trim().replace(Regex("^(?:to|for)\\s+", RegexOption.IGNORE_CASE), "")
                    val contactHit = findContactPhone(rawTarget)
                    val msgText = nameMatch.groupValues[2].trim()
                    val digits = if (contactHit != null) normalizePhoneForWhatsApp(contactHit.second) else ""
                    if (digits.length >= 7) {
                        "https://api.whatsapp.com/send?phone=$digits&text=${Uri.encode(msgText)}"
                    } else {
                        "https://api.whatsapp.com/send?text=${Uri.encode(msgText)}"
                    }
                } else {
                    "https://api.whatsapp.com/send?text=$encoded"
                }
                if (launchPackageUri("com.whatsapp", waUrl) ||
                    launchPackageUri("com.whatsapp.w4b", waUrl) ||
                    launchExternalIntent(waUrl)
                ) {
                    val autoArmed = if (callMatch == null && BuddyAccessibilityService.isEnabled(context)) {
                        BuddyAccessibilityService.armAutoSend(15000L)
                        true
                    } else false
                    result.put("opened", true).put("method", "whatsapp_prefill").put("autoSendArmed", autoArmed)
                    call.resolve(result)
                    return
                }
            }
            if (packageName == "com.google.android.apps.maps" || appName.contains("maps")) {
                if (launchExternalIntent("geo:0,0?q=$encoded")) {
                    result.put("opened", true).put("method", "maps_search")
                    call.resolve(result)
                    return
                }
            }
            if (packageName == "com.spotify.music" || appName.contains("spotify")) {
                if (launchExternalIntent("spotify:search:$encoded") ||
                    launchExternalIntent("https://open.spotify.com/search/$encoded")
                ) {
                    result.put("opened", true).put("method", "spotify_search")
                    call.resolve(result)
                    return
                }
            }
            if (packageName == "com.android.vending" || appName.contains("play store")) {
                if (launchExternalIntent("market://search?q=$encoded&c=apps")) {
                    result.put("opened", true).put("method", "playstore_search")
                    call.resolve(result)
                    return
                }
            }
        }

        if (packageName == "com.google.android.contacts" || appName.contains("contact")) {
            try {
                val contactsIntent = Intent(Intent.ACTION_VIEW, ContactsContract.Contacts.CONTENT_URI).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (contactsIntent.resolveActivity(pm) != null) {
                    context.startActivity(contactsIntent)
                    result.put("opened", true).put("method", "contacts_view")
                    call.resolve(result)
                    return
                }
            } catch (_: Exception) {
            }
        }

        if (action.isNotEmpty()) {
            try {
                val actionIntent = Intent(action).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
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

        if (packageName.isNotEmpty() && appName.isEmpty()) {
            val launchIntent = pm.getLaunchIntentForPackage(packageName)
            if (launchIntent != null) {
                try {
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(launchIntent)
                    logAction("openApp", appName, packageName, "OPENED", "direct_package")
                    result.put("opened", true).put("status", "OPENED").put("method", "package").put("packageName", packageName)
                    call.resolve(result)
                    return
                } catch (_: Exception) {
                }
            }
        }

        if (appName.isNotEmpty()) {
            val resolution = resolveInstalledAppMatches(appName, packageName)
            if (resolution.ambiguousCandidates.size > 1) {
                val arr = org.json.JSONArray()
                resolution.ambiguousCandidates.forEach { arr.put(JSObject().put("name", it.first).put("packageName", it.second)) }
                logAction("openApp", appName, "", "NEEDS_USER_ACTION", "ambiguous=" + resolution.ambiguousCandidates.size)
                result.put("opened", false)
                    .put("status", "NEEDS_USER_ACTION")
                    .put("ambiguous", true)
                    .put("candidates", arr)
                call.resolve(result)
                return
            }
            val matchedPkg = resolution.exactPackage
            if (!matchedPkg.isNullOrEmpty()) {
                val dynIntent = pm.getLaunchIntentForPackage(matchedPkg)
                if (dynIntent != null) {
                    try {
                        dynIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(dynIntent)
                        logAction("openApp", appName, matchedPkg, "OPENED", resolution.matchTier)
                        result.put("opened", true)
                            .put("status", "OPENED")
                            .put("method", resolution.matchTier)
                            .put("packageName", matchedPkg)
                            .put("resolvedName", resolution.exactLabel ?: appName)
                        call.resolve(result)
                        return
                    } catch (ex: Exception) {
                        logAction("openApp", appName, matchedPkg, "EXECUTION_FAILED", ex.message ?: "launch_err")
                    }
                }
            }
            logAction("openApp", appName, packageName, "APP_NOT_INSTALLED", "no_installed_match")
            result.put("opened", false)
                .put("status", "APP_NOT_INSTALLED")
                .put("openedPlayStore", false)
            call.resolve(result)
            return
        }

        if (packageName.isNotEmpty()) {
            val openedPlay = launchPlayStoreUri(packageName, playStoreUrl)
            logAction("openApp", appName, packageName, "APP_NOT_INSTALLED", "play_store=" + openedPlay)
            result.put("opened", false).put("status", "APP_NOT_INSTALLED").put("openedPlayStore", openedPlay)
            call.resolve(result)
            return
        }

        if (webUrl.startsWith("https://")) {
            val openedWeb = launchExternalIntent(webUrl)
            result.put("opened", openedWeb).put("status", if (openedWeb) "OPENED" else "EXECUTION_FAILED").put("method", "web")
            call.resolve(result)
            return
        }

        val openedStoreSearch = if (playStoreUrl.startsWith("https://")) launchExternalIntent(playStoreUrl) else false
        result.put("opened", false).put("status", "APP_NOT_INSTALLED").put("openedPlayStore", openedStoreSearch)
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
    fun toggleFlashlight(call: PluginCall) {
        val requested = call.getString("state", "toggle")?.lowercase(Locale.US) ?: "toggle"
        try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            var flashCamId: String? = null
            for (id in cm.cameraIdList) {
                val chars = cm.getCameraCharacteristics(id)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val lens = chars.get(CameraCharacteristics.LENS_FACING)
                if (hasFlash && (lens == CameraCharacteristics.LENS_FACING_BACK || flashCamId == null)) {
                    flashCamId = id
                    if (lens == CameraCharacteristics.LENS_FACING_BACK) break
                }
            }
            if (flashCamId == null) {
                call.resolve(JSObject().put("ok", false).put("error", "No flashlight hardware found on this device."))
                return
            }
            val next = when (requested) {
                "on", "true", "enable" -> true
                "off", "false", "disable" -> false
                else -> !torchEnabled
            }
            cm.setTorchMode(flashCamId, next)
            torchEnabled = next
            call.resolve(JSObject().put("ok", true).put("state", if (next) "on" else "off"))
        } catch (ex: Exception) {
            call.resolve(JSObject().put("ok", false).put("error", ex.message ?: "Flashlight unavailable."))
        }
    }

    @PluginMethod
    fun controlCamera(call: PluginCall) {
        val mode = call.getString("mode", "open")?.lowercase(Locale.US) ?: "open"
        if (getPermissionState("camera") != PermissionState.GRANTED) {
            requestPermissionForAlias("camera", call, "onCameraPermissionResult")
            return
        }
        executeCameraAction(call, mode)
    }

    @PermissionCallback
    private fun onCameraPermissionResult(call: PluginCall) {
        val mode = call.getString("mode", "open")?.lowercase(Locale.US) ?: "open"
        if (getPermissionState("camera") != PermissionState.GRANTED && mode == "capture_chat") {
            call.resolve(JSObject().put("ok", false).put("error", "Camera permission denied."))
            return
        }
        executeCameraAction(call, mode)
    }

    private fun executeCameraAction(call: PluginCall, mode: String) {
        try {
            if (mode == "capture_chat") {
                val dir = File(context.cacheDir, "camera").apply { mkdirs() }
                val photoFile = File(dir, "buddy_cam_${System.currentTimeMillis()}.jpg")
                pendingCameraFile = photoFile
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", photoFile)
                val captureIntent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                    putExtra(MediaStore.EXTRA_OUTPUT, uri)
                    addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivityForResult(call, captureIntent, "onCameraCaptureResult")
                return
            }

            val camIntent = when (mode) {
                "video" -> Intent(MediaStore.INTENT_ACTION_VIDEO_CAMERA)
                "photo" -> Intent(MediaStore.ACTION_IMAGE_CAPTURE)
                "selfie" -> Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).apply {
                    putExtra("android.intent.extras.CAMERA_FACING", 1)
                    putExtra("android.intent.extras.LENS_FACING_FRONT", 1)
                    putExtra("com.google.assistant.extra.USE_FRONT_CAMERA", true)
                }
                else -> Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
            }.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }

            if (camIntent.resolveActivity(context.packageManager) != null) {
                context.startActivity(camIntent)
                call.resolve(JSObject().put("ok", true).put("mode", mode))
            } else {
                val fallback = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                context.startActivity(fallback)
                call.resolve(JSObject().put("ok", true).put("mode", mode))
            }
        } catch (ex: Exception) {
            call.resolve(JSObject().put("ok", false).put("error", ex.message ?: "Could not open camera."))
        }
    }

    @ActivityCallback
    private fun onCameraCaptureResult(call: PluginCall?, result: ActivityResult) {
        if (call == null) return
        val file = pendingCameraFile
        pendingCameraFile = null
        if (result.resultCode != Activity.RESULT_OK || file == null || !file.exists()) {
            call.resolve(JSObject().put("ok", false).put("cancelled", true))
            return
        }
        try {
            val raw = BitmapFactory.decodeFile(file.absolutePath)
            if (raw == null) {
                call.resolve(JSObject().put("ok", false).put("error", "Could not read captured photo."))
                return
            }
            val maxDim = 1280
            val scale = minOf(maxDim.toFloat() / raw.width, maxDim.toFloat() / raw.height, 1f)
            val scaled = if (scale < 1f) {
                Bitmap.createScaledBitmap(raw, (raw.width * scale).toInt(), (raw.height * scale).toInt(), true)
            } else {
                raw
            }
            val baos = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 82, baos)
            val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            if (scaled !== raw) raw.recycle()
            scaled.recycle()
            file.delete()
            call.resolve(
                JSObject()
                    .put("ok", true)
                    .put("captured", true)
                    .put("mimeType", "image/jpeg")
                    .put("imageBase64", b64)
            )
        } catch (ex: Exception) {
            call.resolve(JSObject().put("ok", false).put("error", ex.message ?: "Photo processing error."))
        }
    }

    @PluginMethod
    fun controlDevice(call: PluginCall) {
        val action = call.getString("action", "")?.lowercase(Locale.US)?.trim().orEmpty()
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        try {
            when (action) {
                "volume_up" -> {
                    audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                    call.resolve(JSObject().put("ok", true).put("action", action))
                }
                "volume_down" -> {
                    audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                    call.resolve(JSObject().put("ok", true).put("action", action))
                }
                "volume_mute" -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                    } else {
                        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 0, AudioManager.FLAG_SHOW_UI)
                    }
                    call.resolve(JSObject().put("ok", true).put("action", action))
                }
                "volume_max" -> {
                    val maxVol = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, maxVol, AudioManager.FLAG_SHOW_UI)
                    call.resolve(JSObject().put("ok", true).put("action", action))
                }
                "media_play_pause" -> {
                    sendMediaKey(audio, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                    call.resolve(JSObject().put("ok", true).put("action", action))
                }
                "media_next" -> {
                    sendMediaKey(audio, KeyEvent.KEYCODE_MEDIA_NEXT)
                    call.resolve(JSObject().put("ok", true).put("action", action))
                }
                "media_prev" -> {
                    sendMediaKey(audio, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                    call.resolve(JSObject().put("ok", true).put("action", action))
                }
                "wifi_panel" -> {
                    val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
                    } else {
                        Intent(Settings.ACTION_WIFI_SETTINGS)
                    }
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                    call.resolve(JSObject().put("ok", true).put("action", action))
                }
                "bluetooth_settings" -> {
                    context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
                    call.resolve(JSObject().put("ok", true).put("action", action))
                }
                "brightness_settings" -> {
                    context.startActivity(Intent(Settings.ACTION_DISPLAY_SETTINGS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
                    call.resolve(JSObject().put("ok", true).put("action", action))
                }
                "dnd_settings" -> {
                    val dndAction = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        Settings.ACTION_ZEN_MODE_PRIORITY_SETTINGS
                    } else {
                        Settings.ACTION_SOUND_SETTINGS
                    }
                    try {
                        context.startActivity(Intent(dndAction).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
                    } catch (_: Exception) {
                        context.startActivity(Intent(Settings.ACTION_SOUND_SETTINGS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
                    }
                    call.resolve(JSObject().put("ok", true).put("action", action))
                }
                "battery_settings" -> {
                    context.startActivity(Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
                    call.resolve(JSObject().put("ok", true).put("action", action))
                }
                "set_alarm" -> {
                    val hour = call.getInt("hour", 7) ?: 7
                    val minute = call.getInt("minute", 0) ?: 0
                    val label = call.getString("label", "Buddy 2.0 Alarm") ?: "Buddy 2.0 Alarm"
                    val alarmIntent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                        putExtra(AlarmClock.EXTRA_HOUR, hour.coerceIn(0, 23))
                        putExtra(AlarmClock.EXTRA_MINUTES, minute.coerceIn(0, 59))
                        putExtra(AlarmClock.EXTRA_MESSAGE, label)
                        putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    try {
                        context.startActivity(alarmIntent)
                        call.resolve(JSObject().put("ok", true).put("action", action))
                    } catch (_: Exception) {
                        val showAlarms = Intent(AlarmClock.ACTION_SHOW_ALARMS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                        context.startActivity(showAlarms)
                        call.resolve(JSObject().put("ok", true).put("action", action).put("fallback", true))
                    }
                }
                "dial" -> {
                    val rawPhone = call.getString("phone", "")?.trim().orEmpty()
                    if (rawPhone.isNotEmpty() && getPermissionState("call") != PermissionState.GRANTED) {
                        requestPermissionForAlias("call", call, "onDialCallPermResult")
                        return
                    }
                    executeDialOrCall(call, rawPhone)
                }
                "speaker_on", "speaker_off" -> {
                    val wantSpeaker = action == "speaker_on"
                    if (!isCellularCallActive(audio)) {
                        logAction("controlDevice", action, "", "EXECUTION_FAILED", "no_active_call")
                        call.resolve(JSObject().put("ok", false).put("status", "EXECUTION_FAILED").put("action", action).put("error", "No active call detected."))
                        return
                    }
                    val applied = setCallSpeakerState(audio, wantSpeaker)
                    val st = if (applied == wantSpeaker) "SUCCESS" else "EXECUTION_FAILED"
                    logAction("controlDevice", action, "", st, "speaker=$applied")
                    call.resolve(JSObject().put("ok", applied == wantSpeaker).put("status", st).put("action", action).put("speakerOn", applied))
                }
                "mute", "unmute" -> {
                    val wantMute = action == "mute"
                    if (!isCellularCallActive(audio)) {
                        logAction("controlDevice", action, "", "EXECUTION_FAILED", "no_active_call")
                        call.resolve(JSObject().put("ok", false).put("status", "EXECUTION_FAILED").put("action", action).put("error", "No active call detected."))
                        return
                    }
                    audio.isMicrophoneMute = wantMute
                    val actualMute = audio.isMicrophoneMute
                    val st = if (actualMute == wantMute) "SUCCESS" else "EXECUTION_FAILED"
                    logAction("controlDevice", action, "", st, "muted=$actualMute")
                    call.resolve(JSObject().put("ok", actualMute == wantMute).put("status", st).put("action", action).put("micMuted", actualMute))
                }
                "end_call" -> {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                        logAction("controlDevice", action, "", "UNSUPPORTED_ACTION", "sdk_lt_28")
                        call.resolve(JSObject().put("ok", false).put("status", "UNSUPPORTED_ACTION").put("action", action).put("error", "Ending calls requires Android 9 or newer."))
                        return
                    }
                    if (getPermissionState("answer_calls") != PermissionState.GRANTED) {
                        requestPermissionForAlias("answer_calls", call, "onEndCallPermResult")
                        return
                    }
                    executeEndCall(call)
                }
                else -> call.resolve(JSObject().put("ok", false).put("status", "UNSUPPORTED_ACTION").put("error", "Unsupported device action."))
            }
        } catch (ex: Exception) {
            logAction("controlDevice", action, "", "EXECUTION_FAILED", ex.message ?: "err")
            call.resolve(JSObject().put("ok", false).put("status", "EXECUTION_FAILED").put("error", ex.message ?: "Device action failed."))
        }
    }

    @PermissionCallback
    private fun onEndCallPermResult(call: PluginCall) {
        if (getPermissionState("answer_calls") != PermissionState.GRANTED) {
            logAction("controlDevice", "end_call", "", "PERMISSION_REQUIRED", "answer_calls_denied")
            call.resolve(JSObject().put("ok", false).put("status", "PERMISSION_REQUIRED").put("action", "end_call").put("error", "Phone call management permission is required to end calls."))
            return
        }
        executeEndCall(call)
    }

    private fun executeEndCall(call: PluginCall) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            call.resolve(JSObject().put("ok", false).put("status", "UNSUPPORTED_ACTION").put("action", "end_call"))
            return
        }
        try {
            val tm = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
            val hasPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED
            if (tm != null && hasPerm) {
                @Suppress("DEPRECATION")
                val ended = tm.endCall()
                val st = if (ended) "SUCCESS" else "EXECUTION_FAILED"
                logAction("controlDevice", "end_call", "", st, "ended=$ended")
                call.resolve(JSObject().put("ok", ended).put("status", st).put("action", "end_call"))
                return
            }
        } catch (_: Exception) {
        }
        logAction("controlDevice", "end_call", "", "EXECUTION_FAILED", "telecom_failed")
        call.resolve(JSObject().put("ok", false).put("status", "EXECUTION_FAILED").put("action", "end_call").put("error", "Could not end active call."))
    }

    private fun isCellularCallActive(audio: AudioManager): Boolean {
        val mode = audio.mode
        if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION) return true
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
            try {
                val tel = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                @Suppress("DEPRECATION")
                if (tel != null && tel.callState != TelephonyManager.CALL_STATE_IDLE) return true
            } catch (_: Exception) {
            }
        }
        return false
    }

    private fun setCallSpeakerState(audio: AudioManager, enable: Boolean): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                if (enable) {
                    val speaker = audio.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    if (speaker != null) {
                        audio.setCommunicationDevice(speaker)
                        return audio.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    }
                } else {
                    audio.clearCommunicationDevice()
                    return audio.communicationDevice?.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                }
            } catch (_: Exception) {
            }
        }
        @Suppress("DEPRECATION")
        audio.isSpeakerphoneOn = enable
        @Suppress("DEPRECATION")
        return audio.isSpeakerphoneOn
    }

    @PermissionCallback
    private fun onDialCallPermResult(call: PluginCall) {
        val rawPhone = call.getString("phone", "")?.trim().orEmpty()
        executeDialOrCall(call, rawPhone)
    }

    private fun executeDialOrCall(call: PluginCall, rawPhone: String) {
        try {
            val resolvedPhone = if (rawPhone.isNotEmpty() && rawPhone.any { it.isLetter() }) {
                findContactPhone(rawPhone)?.second ?: ""
            } else {
                rawPhone
            }
            val uri = if (resolvedPhone.isNotEmpty()) Uri.parse("tel:${Uri.encode(resolvedPhone)}") else Uri.parse("tel:")
            val hasCallPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
            val intentAction = if (hasCallPerm && resolvedPhone.isNotEmpty()) Intent.ACTION_CALL else Intent.ACTION_DIAL
            context.startActivity(Intent(intentAction, uri).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
            call.resolve(
                JSObject()
                    .put("ok", true)
                    .put("action", "dial")
                    .put("phone", resolvedPhone)
                    .put("placedDirectCall", intentAction == Intent.ACTION_CALL)
            )
        } catch (ex: Exception) {
            call.resolve(JSObject().put("ok", false).put("error", ex.message ?: "Call failed."))
        }
    }

    private fun sendMediaKey(audio: AudioManager, keyCode: Int) {
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    }

    @PluginMethod
    fun startSpeechInput(call: PluginCall) {
        if (getPermissionState("microphone") != PermissionState.GRANTED) {
            requestPermissionForAlias("microphone", call, "onSpeechMicPermissionResult")
            return
        }
        startNativeSpeechInternal(call)
    }

    @PermissionCallback
    private fun onSpeechMicPermissionResult(call: PluginCall) {
        if (getPermissionState("microphone") != PermissionState.GRANTED) {
            call.resolve(JSObject().put("started", false).put("error", "not-allowed"))
            return
        }
        startNativeSpeechInternal(call)
    }

    private fun startNativeSpeechInternal(call: PluginCall) {
        val lang = call.getString("lang", "")?.trim().orEmpty()
        BuddyAssistantService.setForegroundMicHold(true)
        mainHandler.post {
            destroySpeechRecognizer()
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                BuddyAssistantService.setForegroundMicHold(false)
                call.resolve(JSObject().put("started", false).put("error", "unavailable"))
                return@post
            }

            val myId = ++speechSessionId
            val rec = SpeechRecognizer.createSpeechRecognizer(context)
            speechRecognizer = rec
            speechActive = true
            var emittedResult = false

            rec.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    if (myId == speechSessionId) emitJsEvent("buddySpeechReady")
                }

                override fun onBeginningOfSpeech() {}

                override fun onRmsChanged(rmsdB: Float) {
                    if (myId != speechSessionId) return
                    val norm = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                    emitJsEvent("buddySpeechRms", JSONObject().put("rms", norm.toDouble()).toString())
                }

                override fun onBufferReceived(buffer: ByteArray?) {}

                override fun onEndOfSpeech() {
                    if (myId == speechSessionId) {
                        speechActive = false
                    }
                }

                override fun onError(error: Int) {
                    if (myId != speechSessionId) return
                    speechActive = false
                    BuddyAssistantService.setForegroundMicHold(false)
                    val code = when (error) {
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "not-allowed"
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "no-speech"
                        SpeechRecognizer.ERROR_AUDIO -> "audio-capture"
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "network"
                        else -> "error-$error"
                    }
                    emitJsEvent(
                        "buddySpeechError",
                        JSONObject().put("error", code).toString()
                    )
                    emitJsEvent("buddySpeechEnd", JSONObject().put("hadResult", emittedResult).toString())
                }

                override fun onResults(results: Bundle?) {
                    if (myId != speechSessionId) return
                    speechActive = false
                    BuddyAssistantService.setForegroundMicHold(false)
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                    if (text.isNotEmpty()) {
                        emittedResult = true
                        emitJsEvent("buddySpeechResult", JSONObject().put("text", text).toString())
                    }
                    emitJsEvent("buddySpeechEnd", JSONObject().put("hadResult", emittedResult).toString())
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    if (myId != speechSessionId) return
                    val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                    if (text.isNotEmpty()) {
                        emitJsEvent("buddySpeechPartial", JSONObject().put("text", text).toString())
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                if (lang.isNotEmpty()) putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            }
            try {
                rec.startListening(intent)
                call.resolve(JSObject().put("started", true))
            } catch (ex: Exception) {
                speechActive = false
                BuddyAssistantService.setForegroundMicHold(false)
                call.resolve(JSObject().put("started", false).put("error", ex.message ?: "start-failed"))
            }
        }
    }

    @PluginMethod
    fun stopSpeechInput(call: PluginCall) {
        val abort = call.getBoolean("abort", false) ?: false
        mainHandler.post {
            if (abort) {
                speechSessionId++
                destroySpeechRecognizer()
                BuddyAssistantService.setForegroundMicHold(false)
                emitJsEvent("buddySpeechEnd", JSONObject().put("hadResult", false).toString())
            } else {
                try {
                    speechRecognizer?.stopListening()
                } catch (_: Exception) {
                    destroySpeechRecognizer()
                    BuddyAssistantService.setForegroundMicHold(false)
                }
            }
            call.resolve(JSObject().put("stopped", true))
        }
    }

    private fun destroySpeechRecognizer() {
        speechActive = false
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (_: Exception) {
        }
        speechRecognizer = null
    }

    @PluginMethod
    fun speakText(call: PluginCall) {
        val text = call.getString("text", "")?.trim().orEmpty()
        val utteranceId = call.getString("id", "utt_${System.currentTimeMillis()}") ?: "utt"
        val rate = (call.getDouble("rate")?.toFloat() ?: 1.04f).coerceIn(0.6f, 2.0f)
        val langTag = call.getString("lang", "")?.trim().orEmpty()
        if (text.isEmpty()) {
            call.resolve(JSObject().put("spoken", false))
            return
        }
        ensureTts {
            if (!ttsReady) {
                emitJsEvent("buddyTtsEnd", JSONObject().put("id", utteranceId).toString())
                return@ensureTts
            }
            tts?.stop()
            if (langTag.isNotEmpty()) {
                try { tts?.language = Locale.forLanguageTag(langTag) } catch (_: Exception) {}
            }
            tts?.setSpeechRate(rate)
            tts?.setPitch(1.0f)
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        }
        if (!ttsReady) {
            pendingTtsText = text
            pendingTtsId = utteranceId
            pendingTtsRate = rate
        }
        call.resolve(JSObject().put("spoken", true).put("id", utteranceId))
    }

    @PluginMethod
    fun shareText(call: PluginCall) {
        val text = call.getString("text", "")?.trim().orEmpty()
        val title = call.getString("title", "Buddy 2.0")?.trim().orEmpty().ifEmpty { "Buddy 2.0" }
        if (text.isEmpty()) {
            call.resolve(JSObject().put("shared", false).put("error", "Empty text"))
            return
        }
        try {
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, title)
                putExtra(Intent.EXTRA_TEXT, text)
            }
            val chooser = Intent.createChooser(sendIntent, "Share via").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
            call.resolve(JSObject().put("shared", true))
        } catch (ex: Exception) {
            call.resolve(JSObject().put("shared", false).put("error", ex.message ?: "Share failed"))
        }
    }

    @PluginMethod
    fun startLiveAudioStream(call: PluginCall) {
        if (getPermissionState("microphone") != PermissionState.GRANTED) {
            requestPermissionForAlias("microphone", call, "onLiveAudioMicPermissionResult")
            return
        }
        startLiveAudioInternal(call)
    }

    @PermissionCallback
    private fun onLiveAudioMicPermissionResult(call: PluginCall) {
        if (getPermissionState("microphone") != PermissionState.GRANTED) {
            call.resolve(JSObject().put("started", false).put("error", "not-allowed"))
            return
        }
        startLiveAudioInternal(call)
    }

    private fun startLiveAudioInternal(call: PluginCall) {
        stopLiveAudioInternal()
        BuddyAssistantService.setForegroundMicHold(true)
        liveAudioMuted = false
        livePlayEpoch.incrementAndGet()

        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        try {
            audioManager?.mode = AudioManager.MODE_IN_COMMUNICATION
            @Suppress("DEPRECATION")
            audioManager?.isSpeakerphoneOn = true
        } catch (_: Exception) {
        }

        val inSampleRate = 16000
        val minRecBuf = AudioRecord.getMinBufferSize(
            inSampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3840)

        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                inSampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minRecBuf * 2
            )
        } catch (ex: Exception) {
            BuddyAssistantService.setForegroundMicHold(false)
            call.resolve(JSObject().put("started", false).put("error", ex.message ?: "recorder-init-failed"))
            return
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            try { recorder.release() } catch (_: Exception) {}
            BuddyAssistantService.setForegroundMicHold(false)
            call.resolve(JSObject().put("started", false).put("error", "audio-capture"))
            return
        }

        try {
            if (AcousticEchoCanceler.isAvailable()) {
                liveAec = AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true }
            }
            if (NoiseSuppressor.isAvailable()) {
                liveNs = NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true }
            }
        } catch (_: Exception) {
        }

        val outSampleRate = 24000
        val minPlayBuf = AudioTrack.getMinBufferSize(
            outSampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4800)

        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(outSampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minPlayBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (_: Exception) {
            null
        }

        liveAudioRecord = recorder
        liveAudioTrack = track
        liveAudioRunning = true
        try { track?.play() } catch (_: Exception) {}

        try {
            recorder.startRecording()
        } catch (ex: Exception) {
            stopLiveAudioInternal()
            call.resolve(JSObject().put("started", false).put("error", ex.message ?: "start-recording-failed"))
            return
        }

        val captureThread = Thread({
            val frameBytes = ByteArray(1280) // 40ms @ 16kHz 16-bit mono
            while (liveAudioRunning) {
                val readCount = try {
                    recorder.read(frameBytes, 0, frameBytes.size)
                } catch (_: Exception) {
                    -1
                }
                if (readCount <= 0) continue
                if (liveAudioMuted) continue

                var sumSq = 0.0
                val sampleCount = readCount / 2
                var i = 0
                while (i + 1 < readCount) {
                    val lo = frameBytes[i].toInt() and 0xFF
                    val hi = frameBytes[i + 1].toInt()
                    val sample = ((hi shl 8) or lo).toShort().toDouble() / 32768.0
                    sumSq += sample * sample
                    i += 2
                }
                val rms = if (sampleCount > 0) kotlin.math.sqrt(sumSq / sampleCount).coerceIn(0.0, 1.0) else 0.0
                val b64 = Base64.encodeToString(frameBytes, 0, readCount, Base64.NO_WRAP)
                val detail = JSONObject()
                    .put("data", b64)
                    .put("rms", rms)
                    .toString()
                emitJsEvent("buddyLivePcmChunk", detail)
            }
        }, "BuddyLivePcmCapture")
        captureThread.priority = Thread.MAX_PRIORITY
        liveCaptureThread = captureThread
        captureThread.start()

        call.resolve(JSObject().put("started", true).put("aec", liveAec != null).put("sampleRate", 16000))
    }

    @PluginMethod
    fun setLiveAudioMuted(call: PluginCall) {
        liveAudioMuted = call.getBoolean("muted", false) ?: false
        call.resolve(JSObject().put("muted", liveAudioMuted))
    }

    @PluginMethod
    fun playLiveAudioChunk(call: PluginCall) {
        val b64 = call.getString("data", "") ?: ""
        if (b64.isEmpty() || !liveAudioRunning) {
            call.resolve(JSObject().put("queued", false))
            return
        }
        val expectedEpoch = livePlayEpoch.get()
        livePlayExecutor.execute {
            if (!liveAudioRunning || livePlayEpoch.get() != expectedEpoch) return@execute
            val track = liveAudioTrack ?: return@execute
            try {
                val pcmBytes = Base64.decode(b64, Base64.DEFAULT)
                if (pcmBytes.isNotEmpty() && liveAudioRunning && livePlayEpoch.get() == expectedEpoch) {
                    if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        track.play()
                    }
                    track.write(pcmBytes, 0, pcmBytes.size)
                }
            } catch (_: Exception) {
            }
        }
        call.resolve(JSObject().put("queued", true))
    }

    @PluginMethod
    fun interruptLiveAudioPlayback(call: PluginCall) {
        livePlayEpoch.incrementAndGet()
        val track = liveAudioTrack
        livePlayExecutor.execute {
            try {
                track?.pause()
                track?.flush()
                track?.play()
            } catch (_: Exception) {
            }
        }
        call.resolve(JSObject().put("interrupted", true))
    }

    @PluginMethod
    fun stopLiveAudioStream(call: PluginCall) {
        stopLiveAudioInternal()
        call.resolve(JSObject().put("stopped", true))
    }

    private fun stopLiveAudioInternal() {
        liveAudioRunning = false
        liveAudioMuted = false
        livePlayEpoch.incrementAndGet()
        try { liveCaptureThread?.interrupt() } catch (_: Exception) {}
        liveCaptureThread = null
        try { liveAudioRecord?.stop() } catch (_: Exception) {}
        try { liveAudioRecord?.release() } catch (_: Exception) {}
        liveAudioRecord = null
        try { liveAec?.release() } catch (_: Exception) {}
        liveAec = null
        try { liveNs?.release() } catch (_: Exception) {}
        liveNs = null
        try { liveAudioTrack?.pause() } catch (_: Exception) {}
        try { liveAudioTrack?.flush() } catch (_: Exception) {}
        try { liveAudioTrack?.release() } catch (_: Exception) {}
        liveAudioTrack = null
        BuddyAssistantService.setForegroundMicHold(false)
        try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (audioManager != null && audioManager.mode == AudioManager.MODE_IN_COMMUNICATION) {
                audioManager.mode = AudioManager.MODE_NORMAL
            }
        } catch (_: Exception) {
        }
    }

    @PluginMethod
    fun stopSpeaking(call: PluginCall) {
        pendingTtsText = null
        pendingTtsId = null
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
        call.resolve(JSObject().put("stopped", true))
    }

    private fun ensureTts(onReady: () -> Unit) {
        if (tts != null) {
            if (ttsReady) onReady()
            return
        }
        tts = TextToSpeech(context.applicationContext) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) {
                tts?.language = Locale.getDefault()
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        emitJsEvent("buddyTtsStart", JSONObject().put("id", utteranceId ?: "").toString())
                    }

                    override fun onDone(utteranceId: String?) {
                        emitJsEvent("buddyTtsEnd", JSONObject().put("id", utteranceId ?: "").toString())
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        emitJsEvent("buddyTtsEnd", JSONObject().put("id", utteranceId ?: "").toString())
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        emitJsEvent("buddyTtsEnd", JSONObject().put("id", utteranceId ?: "").toString())
                    }
                })
                val queuedText = pendingTtsText
                val queuedId = pendingTtsId
                pendingTtsText = null
                pendingTtsId = null
                if (!queuedText.isNullOrEmpty() && !queuedId.isNullOrEmpty()) {
                    tts?.setSpeechRate(pendingTtsRate)
                    tts?.speak(queuedText, TextToSpeech.QUEUE_FLUSH, null, queuedId)
                } else {
                    onReady()
                }
            } else {
                onReady()
            }
        }
    }

    @PluginMethod
    fun lookupContact(call: PluginCall) {
        val nameQuery = call.getString("name", "")?.trim().orEmpty()
        if (nameQuery.isEmpty()) {
            call.resolve(JSObject().put("found", false).put("error", "Missing contact name."))
            return
        }
        if (getPermissionState("contacts") != PermissionState.GRANTED) {
            requestPermissionForAlias("contacts", call, "onContactsPermResult")
            return
        }
        val hit = findContactPhone(nameQuery)
        if (hit != null) {
            call.resolve(JSObject().put("found", true).put("name", hit.first).put("phone", hit.second))
        } else {
            call.resolve(JSObject().put("found", false))
        }
    }

    @PermissionCallback
    private fun onContactsPermResult(call: PluginCall) {
        if (getPermissionState("contacts") != PermissionState.GRANTED) {
            call.resolve(JSObject().put("found", false).put("permissionDenied", true))
            return
        }
        val nameQuery = call.getString("name", "")?.trim().orEmpty()
        val hit = if (nameQuery.isNotEmpty()) findContactPhone(nameQuery) else null
        if (hit != null) {
            call.resolve(JSObject().put("found", true).put("name", hit.first).put("phone", hit.second))
        } else {
            call.resolve(JSObject().put("found", false))
        }
    }

    private fun normalizePhoneForWhatsApp(rawNumber: String): String {
        return normalizePhoneDetailed(rawNumber).whatsappDigits
    }

    private fun findContactPhone(nameQuery: String): Pair<String, String>? {
        val hasPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm || nameQuery.isBlank()) return null
        val target = nameQuery.trim().lowercase(Locale.US)
        val candidates = mutableListOf(target)
        target.split(Regex("\\s+")).filter { it.length >= 2 }.forEach { tok ->
            if (!candidates.contains(tok)) candidates.add(tok)
        }
        for (q in candidates) {
            try {
                val cursor = context.contentResolver.query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    arrayOf(
                        ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                        ContactsContract.CommonDataKinds.Phone.NUMBER
                    ),
                    "LOWER(${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME}) LIKE ?",
                    arrayOf("%$q%"),
                    null
                )
                cursor?.use {
                    if (it.moveToFirst()) {
                        val dName = it.getString(0)?.trim().orEmpty()
                        val num = it.getString(1)?.trim().orEmpty()
                        if (num.isNotEmpty()) return Pair(dName.ifEmpty { nameQuery }, num)
                    }
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    @PluginMethod
    fun requestStartupPermissions(call: PluginCall) {
        val aliases = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            getPermissionState("notifications") != PermissionState.GRANTED
        ) aliases.add("notifications")
        if (getPermissionState("contacts") != PermissionState.GRANTED) aliases.add("contacts")
        if (getPermissionState("call") != PermissionState.GRANTED) aliases.add("call")
        if (aliases.isEmpty()) {
            call.resolve(JSObject().put("ok", true))
            return
        }
        requestPermissionForAliases(aliases.toTypedArray(), call, "onStartupPermsResult")
    }

    @PermissionCallback
    private fun onStartupPermsResult(call: PluginCall) {
        val hasNotif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getPermissionState("notifications") == PermissionState.GRANTED
        } else true
        call.resolve(
            JSObject()
                .put("ok", true)
                .put("notifications", hasNotif)
                .put("contacts", getPermissionState("contacts") == PermissionState.GRANTED)
                .put("call", getPermissionState("call") == PermissionState.GRANTED)
        )
    }

    @PluginMethod
    fun sendSms(call: PluginCall) {
        val toRaw = call.getString("to", "")?.trim().orEmpty()
        val message = call.getString("message", "")?.trim().orEmpty()
        if (toRaw.isEmpty() || message.isEmpty()) {
            call.resolve(JSObject().put("sent", false).put("error", "Missing recipient or message."))
            return
        }
        if (getPermissionState("sms") != PermissionState.GRANTED) {
            requestPermissionForAlias("sms", call, "onSmsPermResult")
            return
        }
        executeSendSms(call, toRaw, message)
    }

    @PermissionCallback
    private fun onSmsPermResult(call: PluginCall) {
        if (getPermissionState("sms") != PermissionState.GRANTED) {
            call.resolve(JSObject().put("sent", false).put("error", "SMS permission denied."))
            return
        }
        val toRaw = call.getString("to", "")?.trim().orEmpty()
        val message = call.getString("message", "")?.trim().orEmpty()
        executeSendSms(call, toRaw, message)
    }

    private fun executeSendSms(call: PluginCall, toRaw: String, message: String) {
        try {
            val resolved = if (toRaw.any { it.isLetter() }) {
                findContactPhone(toRaw)?.second ?: ""
            } else {
                toRaw
            }
            if (resolved.isEmpty()) {
                call.resolve(JSObject().put("sent", false).put("error", "Contact phone number not found."))
                return
            }
            val smsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            }
            if (message.length > 160) {
                val parts = smsManager.divideMessage(message)
                smsManager.sendMultipartTextMessage(resolved, null, parts, null, null)
            } else {
                smsManager.sendTextMessage(resolved, null, message, null, null)
            }
            call.resolve(JSObject().put("sent", true).put("to", resolved))
        } catch (ex: Exception) {
            call.resolve(JSObject().put("sent", false).put("error", ex.message ?: "Failed to send SMS."))
        }
    }

    @PluginMethod
    fun openAccessibilitySettings(call: PluginCall) {
        try {
            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
            call.resolve(JSObject().put("opened", true))
        } catch (_: Exception) {
            call.resolve(JSObject().put("opened", false))
        }
    }

    @PluginMethod
    fun downloadUpdateApk(call: PluginCall) {
        val url = call.getString("url", "")?.trim().orEmpty()
        val versionName = call.getString("versionName", "latest")?.trim().orEmpty()
        if (!url.startsWith("https://")) {
            call.resolve(JSObject().put("started", false))
            return
        }
        try {
            val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val req = DownloadManager.Request(Uri.parse(url))
                .setTitle("Buddy 2.0 v$versionName")
                .setDescription("Downloading Buddy 2.0 update APK...")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "Buddy-2.0-$versionName.apk")
                .setAllowedOverMetered(true)
                .setAllowedOverRoaming(true)
            dm.enqueue(req)
            call.resolve(JSObject().put("started", true).put("method", "download_manager"))
            return
        } catch (_: Exception) {
        }
        val opened = launchExternalIntent(url)
        call.resolve(JSObject().put("started", opened).put("method", "browser"))
    }

    @PluginMethod
    fun openExternalUrl(call: PluginCall) {
        val url = call.getString("url", "")?.trim().orEmpty()
        val allowed = url.startsWith("https://") || url.startsWith("http://") || url.startsWith("mailto:") || url.startsWith("tel:")
        if (!allowed) {
            call.resolve(JSObject().put("opened", false))
            return
        }
        call.resolve(JSObject().put("opened", launchExternalIntent(url)))
    }

    private fun ensureDownloadsChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (mgr.getNotificationChannel("buddy_downloads_v1") != null) return
        val ch = NotificationChannel(
            "buddy_downloads_v1",
            "Document & PDF Downloads",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Download progress and completion alerts for Buddy 2.0 documents"
            enableVibration(true)
        }
        mgr.createNotificationChannel(ch)
    }

    private fun canPostNotifications(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    private fun postDownloadProgressNotif(notifId: Int, filename: String, progress: Int) {
        if (!canPostNotifications()) return
        ensureDownloadsChannel()
        val notif = NotificationCompat.Builder(context, "buddy_downloads_v1")
            .setSmallIcon(R.drawable.ic_stat_buddy)
            .setContentTitle("Downloading $filename")
            .setContentText("Saving to Downloads ($progress%)")
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, progress, false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        NotificationManagerCompat.from(context).notify(notifId, notif)
    }

    private fun postDownloadCompleteNotif(notifId: Int, filename: String, openUri: Uri?, mimeType: String) {
        if (!canPostNotifications()) return
        ensureDownloadsChannel()
        val tapIntent = if (openUri != null) {
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(openUri, mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
        }
        val tapPending = PendingIntent.getActivity(
            context,
            notifId,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(context, "buddy_downloads_v1")
            .setSmallIcon(R.drawable.ic_stat_buddy)
            .setContentTitle("Download Complete")
            .setContentText("$filename · Tap to open")
            .setOngoing(false)
            .setAutoCancel(true)
            .setProgress(0, 0, false)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(tapPending)
            .build()
        NotificationManagerCompat.from(context).notify(notifId, notif)
    }

    private fun postDownloadErrorNotif(notifId: Int, filename: String, reason: String) {
        if (!canPostNotifications()) return
        ensureDownloadsChannel()
        val notif = NotificationCompat.Builder(context, "buddy_downloads_v1")
            .setSmallIcon(R.drawable.ic_stat_buddy)
            .setContentTitle("Download Failed")
            .setContentText("$filename: $reason")
            .setOngoing(false)
            .setAutoCancel(true)
            .setProgress(0, 0, false)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        NotificationManagerCompat.from(context).notify(notifId, notif)
    }

    @PluginMethod
    fun saveFileToDownloads(call: PluginCall) {
        val filename = call.getString("filename", "buddy-document.pdf")?.replace(Regex("[^a-zA-Z0-9._-]"), "_") ?: "buddy-document.pdf"
        val content = call.getString("content", "") ?: ""
        val base64Data = call.getString("base64Data", "")?.trim().orEmpty()
        val mimeType = call.getString("mimeType", "application/pdf") ?: "application/pdf"
        val notifId = downloadNotifSeq.incrementAndGet()
        val notifAllowed = canPostNotifications()
        val bytes = try {
            if (base64Data.isNotEmpty()) Base64.decode(base64Data, Base64.DEFAULT)
            else content.toByteArray(Charsets.UTF_8)
        } catch (ex: Exception) {
            postDownloadErrorNotif(notifId, filename, "Invalid file data")
            call.resolve(JSObject().put("saved", false).put("notificationShown", notifAllowed).put("error", "Invalid file data."))
            return
        }
        postDownloadProgressNotif(notifId, filename, 20)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, filename)
                    put(MediaStore.Downloads.MIME_TYPE, mimeType)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    postDownloadProgressNotif(notifId, filename, 65)
                    resolver.openOutputStream(uri)?.use { it.write(bytes) }
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    postDownloadCompleteNotif(notifId, filename, uri, mimeType)
                    logAction("saveFileToDownloads", filename, context.packageName, "SUCCESS", "notif=$notifAllowed")
                    call.resolve(JSObject().put("saved", true).put("filename", filename).put("notificationShown", notifAllowed).put("notificationId", notifId))
                    return
                }
            } else {
                val dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (!dlDir.exists()) dlDir.mkdirs()
                val outFile = File(dlDir, filename)
                postDownloadProgressNotif(notifId, filename, 65)
                outFile.writeBytes(bytes)
                val openUri = try {
                    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
                } catch (_: Exception) { Uri.fromFile(outFile) }
                postDownloadCompleteNotif(notifId, filename, openUri, mimeType)
                logAction("saveFileToDownloads", filename, context.packageName, "SUCCESS", "notif=$notifAllowed")
                call.resolve(JSObject().put("saved", true).put("filename", filename).put("notificationShown", notifAllowed).put("notificationId", notifId))
                return
            }
        } catch (ex: Exception) {
            postDownloadErrorNotif(notifId, filename, ex.message ?: "Write error")
            logAction("saveFileToDownloads", filename, context.packageName, "EXECUTION_FAILED", ex.message ?: "err")
            call.resolve(JSObject().put("saved", false).put("notificationShown", notifAllowed).put("error", ex.message ?: "Could not save download."))
            return
        }
        postDownloadErrorNotif(notifId, filename, "MediaStore unavailable")
        call.resolve(JSObject().put("saved", false).put("notificationShown", notifAllowed).put("error", "Could not create file in Downloads."))
    }

    @PluginMethod
    fun whatsappCall(call: PluginCall) {
        val recipient = call.getString("recipient", "")?.trim().orEmpty()
        val callType = if ((call.getString("callType", "voice") ?: "voice").lowercase(Locale.US).contains("video")) "video" else "voice"
        val waPkg = when {
            isPackageInstalled("com.whatsapp") -> "com.whatsapp"
            isPackageInstalled("com.whatsapp.w4b") -> "com.whatsapp.w4b"
            else -> ""
        }
        if (waPkg.isEmpty()) {
            logAction("whatsappCall", callType, "", "APP_NOT_INSTALLED", "no_whatsapp")
            call.resolve(JSObject().put("ok", false).put("status", "APP_NOT_INSTALLED").put("error", "WhatsApp is not installed on this device."))
            return
        }
        if (recipient.isEmpty()) {
            call.resolve(JSObject().put("ok", false).put("status", "INVALID_RECIPIENT").put("error", "Please specify a contact name or phone number."))
            return
        }
        if (recipient.any { it.isLetter() } && getPermissionState("contacts") != PermissionState.GRANTED) {
            requestPermissionForAlias("contacts", call, "onWaCallContactsPerm")
            return
        }
        executeWhatsAppCallPrep(call, recipient, callType, waPkg)
    }

    @PermissionCallback
    private fun onWaCallContactsPerm(call: PluginCall) {
        val recipient = call.getString("recipient", "")?.trim().orEmpty()
        val callType = if ((call.getString("callType", "voice") ?: "voice").lowercase(Locale.US).contains("video")) "video" else "voice"
        val waPkg = if (isPackageInstalled("com.whatsapp")) "com.whatsapp" else "com.whatsapp.w4b"
        if (getPermissionState("contacts") != PermissionState.GRANTED) {
            call.resolve(JSObject().put("ok", false).put("status", "PERMISSION_REQUIRED").put("error", "Contacts permission is required to find the recipient."))
            return
        }
        executeWhatsAppCallPrep(call, recipient, callType, waPkg)
    }

    private fun executeWhatsAppCallPrep(call: PluginCall, recipient: String, callType: String, waPkg: String) {
        var resolvedName = recipient
        val rawNumber = if (recipient.any { it.isLetter() }) {
            val hit = findContactPhone(recipient)
            if (hit == null) {
                logAction("whatsappCall", callType, waPkg, "CONTACT_NOT_FOUND", "not_found")
                call.resolve(JSObject().put("ok", false).put("status", "CONTACT_NOT_FOUND").put("error", "Could not find a contact matching $recipient."))
                return
            }
            resolvedName = hit.first
            hit.second
        } else {
            recipient
        }
        val norm = normalizePhoneDetailed(rawNumber)
        if (!norm.valid) {
            logAction("whatsappCall", callType, waPkg, "INVALID_RECIPIENT", norm.reason)
            call.resolve(JSObject().put("ok", false).put("status", "INVALID_RECIPIENT").put("error", "Invalid phone number format."))
            return
        }
        val waUrl = "https://api.whatsapp.com/send?phone=${norm.whatsappDigits}"
        val opened = launchPackageUri(waPkg, waUrl) || launchExternalIntent(waUrl)
        val st = if (opened) "NEEDS_USER_ACTION" else "EXECUTION_FAILED"
        logAction("whatsappCall", callType, waPkg, st, "tail=${norm.whatsappDigits.takeLast(4)}")
        call.resolve(
            JSObject()
                .put("ok", opened)
                .put("status", st)
                .put("actionState", "WHATSAPP_CHAT_OPENED_FOR_CALL")
                .put("callType", callType)
                .put("recipientName", resolvedName)
                .put("packageName", waPkg)
                .put("message", if (opened) "Opened $resolvedName's WhatsApp chat. Tap the $callType call icon at the top to start the call." else "Could not open WhatsApp chat.")
        )
    }

    @PluginMethod
    fun sendDocumentToApp(call: PluginCall) {
        val filename = call.getString("filename", "document.pdf")?.replace(Regex("[^a-zA-Z0-9._-]"), "_") ?: "document.pdf"
        val content = call.getString("content", "") ?: ""
        val base64Data = call.getString("base64Data", "")?.trim().orEmpty()
        val mimeType = call.getString("mimeType", "application/pdf") ?: "application/pdf"
        val targetApp = call.getString("targetApp", "whatsapp")?.lowercase(Locale.US)?.trim() ?: "whatsapp"
        val bytes = try {
            if (base64Data.isNotEmpty()) Base64.decode(base64Data, Base64.DEFAULT)
            else content.toByteArray(Charsets.UTF_8)
        } catch (_: Exception) {
            call.resolve(JSObject().put("ok", false).put("status", "EXECUTION_FAILED").put("error", "Invalid document data."))
            return
        }
        val targetPkg = when {
            targetApp.contains("business") -> if (isPackageInstalled("com.whatsapp.w4b")) "com.whatsapp.w4b" else ""
            targetApp.contains("whatsapp") -> when {
                isPackageInstalled("com.whatsapp") -> "com.whatsapp"
                isPackageInstalled("com.whatsapp.w4b") -> "com.whatsapp.w4b"
                else -> ""
            }
            else -> ""
        }
        if (targetApp.contains("whatsapp") && targetPkg.isEmpty()) {
            logAction("sendDocumentToApp", targetApp, "", "APP_NOT_INSTALLED", "no_whatsapp")
            call.resolve(JSObject().put("ok", false).put("status", "APP_NOT_INSTALLED").put("error", "WhatsApp is not installed on this device."))
            return
        }
        try {
            val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
            val outFile = File(exportDir, filename)
            outFile.writeBytes(bytes)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (targetPkg.isNotEmpty()) setPackage(targetPkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (targetPkg.isNotEmpty()) {
                context.startActivity(shareIntent)
            } else {
                context.startActivity(Intent.createChooser(shareIntent, "Send $filename").apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
            }
            logAction("sendDocumentToApp", targetApp, targetPkg, "PREPARED", "mime=$mimeType")
            call.resolve(JSObject().put("ok", true).put("status", "PREPARED").put("filename", filename).put("mimeType", mimeType).put("packageName", targetPkg))
        } catch (ex: Exception) {
            logAction("sendDocumentToApp", targetApp, targetPkg, "EXECUTION_FAILED", ex.message ?: "err")
            call.resolve(JSObject().put("ok", false).put("status", "EXECUTION_FAILED").put("error", ex.message ?: "Could not attach document."))
        }
    }

    @PluginMethod
    fun shareOrExportFile(call: PluginCall) {
        val filename = call.getString("filename", "buddy-export.json")?.replace(Regex("[^a-zA-Z0-9._-]"), "_") ?: "buddy-export.json"
        val content = call.getString("content", "") ?: ""
        val base64Data = call.getString("base64Data", "")?.trim().orEmpty()
        val mimeType = call.getString("mimeType", "application/json") ?: "application/json"
        try {
            val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
            val outFile = File(exportDir, filename)
            if (base64Data.isNotEmpty()) {
                outFile.writeBytes(Base64.decode(base64Data, Base64.DEFAULT))
            } else {
                outFile.writeText(content, Charsets.UTF_8)
            }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, filename)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(shareIntent, "Save or Share $filename").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
            call.resolve(JSObject().put("shared", true))
        } catch (ex: Exception) {
            call.resolve(JSObject().put("shared", false).put("error", ex.message ?: "Export failed"))
        }
    }

    @PluginMethod
    fun setSystemBarTheme(call: PluginCall) {
        val dark = call.getBoolean("dark", true) ?: true
        mainHandler.post {
            (activity as? MainActivity)?.applySystemBars(dark)
        }
        call.resolve(JSObject().put("ok", true))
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
        if (id.isNotEmpty()) BuddyReminderReceiver.cancelAlarm(context, id)
        call.resolve(JSObject().put("cancelled", true))
    }

    @PluginMethod
    fun showNotificationNow(call: PluginCall) {
        val id = call.getString("id", "notif_${System.currentTimeMillis()}") ?: "notif"
        val title = call.getString("title", "Buddy 2.0 Reminder") ?: "Buddy 2.0 Reminder"
        val body = call.getString("body", "Scheduled reminder") ?: "Scheduled reminder"
        val shown = BuddyReminderReceiver.showInstantNotification(context, id, title, body)
        call.resolve(JSObject().put("shown", shown))
    }

    @PluginMethod
    fun requestNotificationPermission(call: PluginCall) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            getPermissionState("notifications") != PermissionState.GRANTED
        ) {
            requestPermissionForAlias("notifications", call, "onNotificationPermResult")
            return
        }
        val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true
        call.resolve(JSObject().put("granted", granted))
    }

    @PermissionCallback
    private fun onNotificationPermResult(call: PluginCall) {
        val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true
        call.resolve(JSObject().put("granted", granted))
    }

    @PluginMethod
    fun navigateToLocation(call: PluginCall) {
        val dest = call.getString("destination", "")?.trim().orEmpty()
        if (dest.isEmpty()) {
            call.resolve(JSObject().put("ok", false).put("error", "Missing destination."))
            return
        }
        val encoded = Uri.encode(dest)
        val navIntent = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=$encoded")).apply {
            setPackage("com.google.android.apps.maps")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (tryStartActivity(navIntent)) {
            call.resolve(JSObject().put("ok", true).put("destination", dest).put("method", "google_maps_nav"))
            return
        }
        val geoIntent = Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=$encoded")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (tryStartActivity(geoIntent)) {
            call.resolve(JSObject().put("ok", true).put("destination", dest).put("method", "geo_maps"))
            return
        }
        val webOk = launchExternalIntent("https://www.google.com/maps/dir/?api=1&destination=$encoded")
        call.resolve(JSObject().put("ok", webOk).put("destination", dest).put("method", "web_maps"))
    }

    private fun tryStartActivity(intent: Intent): Boolean {
        return try {
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    @PluginMethod
    fun startBackgroundAssistant(call: PluginCall) {
        val hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            call.reject("Microphone permission is required.")
            return
        }
        val wakeWord = call.getString("wakeWord", "hey buddy") ?: "hey buddy"
        val svcIntent = Intent(context, BuddyAssistantService::class.java).apply {
            putExtra(BuddyAssistantService.EXTRA_WAKE_WORD, wakeWord)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(svcIntent)
            else context.startService(svcIntent)
            call.resolve(JSObject().put("running", true))
        } catch (ex: Exception) {
            call.reject("Could not start background service: ${ex.message}")
        }
    }

    @PluginMethod
    fun stopBackgroundAssistant(call: PluginCall) {
        context.stopService(Intent(context, BuddyAssistantService::class.java))
        context.getSharedPreferences(BuddyAssistantService.PREFS_SERVICE, 0)
            .edit().putBoolean(BuddyAssistantService.KEY_BG_ENABLED, false).apply()
        call.resolve(JSObject().put("running", false))
    }

    @PluginMethod
    fun getAssistantStatus(call: PluginCall) {
        val hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val hasNotif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true
        val hasCam = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        call.resolve(
            JSObject()
                .put("running", BuddyAssistantService.isServiceRunning)
                .put("microphone", hasMic)
                .put("notifications", hasNotif)
                .put("camera", hasCam)
                .put("torch", torchEnabled)
        )
    }

    @PluginMethod
    fun requestAssistantPermissions(call: PluginCall) {
        val aliases = mutableListOf<String>()
        if (getPermissionState("microphone") != PermissionState.GRANTED) aliases.add("microphone")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            getPermissionState("notifications") != PermissionState.GRANTED
        ) aliases.add("notifications")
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
            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
            call.resolve(JSObject().put("opened", true))
        } catch (_: Exception) {
            context.startActivity(Intent(Settings.ACTION_SETTINGS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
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

    @PluginMethod
    fun playVoiceOnChime(call: PluginCall) {
        playRawResource(R.raw.buddy_voice_on)
        call.resolve(JSObject().put("played", true))
    }

    @PluginMethod
    fun playVoiceSendChime(call: PluginCall) {
        playRawResource(R.raw.buddy_voice_send)
        call.resolve(JSObject().put("played", true))
    }

    @PluginMethod
    fun getAppInfo(call: PluginCall) {
        try {
            val pInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pInfo.longVersionCode else @Suppress("DEPRECATION") pInfo.versionCode.toLong()
            call.resolve(
                JSObject()
                    .put("versionName", pInfo.versionName ?: "2.4.0")
                    .put("versionCode", code)
                    .put("packageName", context.packageName)
            )
        } catch (ex: Exception) {
            call.resolve(JSObject().put("versionName", "2.4.0").put("versionCode", 20400))
        }
    }

    private fun resolvePermissionStatus(call: PluginCall) {
        val hasMic = getPermissionState("microphone") == PermissionState.GRANTED
        val hasNotif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getPermissionState("notifications") == PermissionState.GRANTED
        } else true
        call.resolve(JSObject().put("microphone", hasMic).put("notifications", hasNotif))
    }

    private data class AppResolutionResult(
        val exactPackage: String?,
        val exactLabel: String?,
        val matchTier: String,
        val ambiguousCandidates: List<Pair<String, String>>
    )

    private fun logAction(fn: String, appOrAction: String, pkg: String, status: String, detail: String) {
        try {
            Log.d("BuddyNative", "fn=$fn target=$appOrAction pkg=$pkg status=$status detail=$detail")
        } catch (_: Exception) {
        }
    }

    private data class PhoneNormResult(val valid: Boolean, val e164: String, val whatsappDigits: String, val reason: String)

    private fun normalizePhoneDetailed(rawNumber: String): PhoneNormResult {
        val trimmed = rawNumber.trim()
        if (trimmed.isEmpty()) return PhoneNormResult(false, "", "", "empty")
        var digits = trimmed.replace(Regex("[^\\d]"), "")
        if (digits.startsWith("00")) digits = digits.substring(2)
        if (digits.length == 11 && digits.startsWith("0")) digits = digits.substring(1)
        if (digits.length !in 7..15) return PhoneNormResult(false, "", "", "digit_length_${digits.length}")
        val hadPlus = trimmed.startsWith("+")
        val waDigits = if (digits.length == 10 && !hadPlus) {
            val country = Locale.getDefault().country.uppercase(Locale.US)
            val dialCode = when (country) {
                "IN" -> "91"
                "US", "CA" -> "1"
                "GB" -> "44"
                "AU" -> "61"
                "AE" -> "971"
                "SG" -> "65"
                else -> if (digits[0] in '6'..'9') "91" else "1"
            }
            dialCode + digits
        } else digits
        return PhoneNormResult(true, "+$waDigits", waDigits, "ok")
    }

    private fun resolveInstalledAppMatches(appNameQuery: String, preferredPkg: String): AppResolutionResult {
        val cleanRaw = appNameQuery.trim().lowercase(Locale.US)
            .replace(Regex("^(?:the\\s+)?(?:installed\\s+)?(?:app(?:lication)?\\s+)?(?:named\\s+)?"), "")
            .replace(Regex("\\s+(?:app|application)$"), "")
            .replace(Regex("[.!?]+$"), "")
            .trim()
        if (cleanRaw.isEmpty()) return AppResolutionResult(null, null, "empty", emptyList())

        val aliasMap = mapOf(
            "yt" to "youtube",
            "ig" to "instagram",
            "insta" to "instagram",
            "wa" to "whatsapp",
            "whats app" to "whatsapp",
            "tg" to "telegram",
            "fb" to "facebook",
            "mail" to "gmail",
            "browser" to "chrome",
            "google chrome" to "chrome",
            "play store" to "google play store",
            "playstore" to "google play store"
        )
        val norm = aliasMap[cleanRaw] ?: cleanRaw

        try {
            val pm = context.packageManager
            val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(mainIntent, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(mainIntent, 0)
            }
            val apps = mutableListOf<Pair<String, String>>()
            val seenPkgs = HashSet<String>()
            for (ri in resolved) {
                val pkg = ri.activityInfo?.packageName ?: continue
                if (!seenPkgs.add(pkg)) continue
                val label = ri.loadLabel(pm)?.toString()?.trim().orEmpty()
                if (label.isNotEmpty()) apps.add(Pair(label, pkg))
            }

            // Tier 1: Exact label match
            val exactMatches = apps.filter { it.first.lowercase(Locale.US) == norm }
            if (exactMatches.size == 1) {
                return AppResolutionResult(exactMatches[0].second, exactMatches[0].first, "exact_label", emptyList())
            } else if (exactMatches.size > 1) {
                return AppResolutionResult(null, null, "ambiguous_exact", exactMatches.take(5))
            }

            // Tier 2: Preferred package if actually installed & launchable
            if (preferredPkg.isNotEmpty() && seenPkgs.contains(preferredPkg)) {
                val lbl = apps.firstOrNull { it.second == preferredPkg }?.first ?: appNameQuery
                return AppResolutionResult(preferredPkg, lbl, "preferred_package", emptyList())
            }

            // Tier 3: Word-boundary or prefix match (never loose substring)
            val wbRegex = Regex("\\b" + Regex.escape(norm) + "\\b", RegexOption.IGNORE_CASE)
            val wordMatches = apps.filter {
                val low = it.first.lowercase(Locale.US)
                low.startsWith(norm) || wbRegex.containsMatchIn(low)
            }
            if (wordMatches.size == 1) {
                return AppResolutionResult(wordMatches[0].second, wordMatches[0].first, "word_match", emptyList())
            } else if (wordMatches.size > 1) {
                return AppResolutionResult(null, null, "ambiguous_word", wordMatches.take(5))
            }
        } catch (_: Exception) {
        }
        return AppResolutionResult(null, null, "not_found", emptyList())
    }

    private fun findInstalledLauncherPackage(appNameQuery: String): String? {
        return resolveInstalledAppMatches(appNameQuery, "").exactPackage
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
                ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                context.startActivity(marketIntent)
                return true
            } catch (_: Exception) {
            }
        }
        return if (webFallback.startsWith("https://")) launchExternalIntent(webFallback) else false
    }

    private fun launchPackageUri(pkg: String, url: String): Boolean {
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                setPackage(pkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun launchExternalIntent(url: String): Boolean {
        return try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun playRawResource(resId: Int) {
        try {
            val mp = MediaPlayer.create(context, resId) ?: return
            mp.setOnCompletionListener { player -> try { player.release() } catch (_: Exception) {} }
            mp.setOnErrorListener { player, _, _ -> try { player.release() } catch (_: Exception) {}; true }
            mp.start()
        } catch (_: Exception) {
        }
    }
}
