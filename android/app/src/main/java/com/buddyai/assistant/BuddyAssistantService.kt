package com.buddyai.assistant

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * Foreground service enabling user-controlled "Hey Buddy" voice wake detection.
 * Uses Android SpeechRecognizer with safe backoff by default, and exposes a clean
 * PorcupineEngineHook interface to swap in an offline Picovoice Porcupine .ppn detector.
 */
class BuddyAssistantService : Service() {

    interface PorcupineEngineHook {
        fun start(context: Context, onWakeWordDetected: () -> Unit): Boolean
        fun stop()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var isListening = false
    private var shouldRun = false
    private var wakePhrase = "hey buddy"
    private var backoffMs = 800L
    private var lastWakeTriggeredAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureServiceChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            setPersistedEnabled(false)
            stopSelf()
            return START_NOT_STICKY
        }

        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            setPersistedEnabled(false)
            stopSelf()
            return START_NOT_STICKY
        }

        intent?.getStringExtra(EXTRA_WAKE_WORD)?.let {
            if (it.isNotBlank()) wakePhrase = it.trim().lowercase(Locale.US)
        }

        val notification = buildForegroundNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIF_ID, notification)
        }

        shouldRun = true
        pausedForForeground = false
        setPersistedEnabled(true)
        isServiceRunning = true
        activeInstance = this

        val porcupine = customPorcupineHook
        if (porcupine != null && porcupine.start(applicationContext) { dispatchWakeCommand("") }) {
            return START_STICKY
        }

        if (!pausedForForeground) {
            scheduleNextListen(250L)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        shouldRun = false
        isServiceRunning = false
        if (activeInstance === this) activeInstance = null
        mainHandler.removeCallbacksAndMessages(null)
        customPorcupineHook?.stop()
        destroyRecognizer()
        super.onDestroy()
    }

    private fun scheduleNextListen(delayMs: Long) {
        if (!shouldRun || pausedForForeground) return
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.postDelayed({ beginSpeechCycle() }, delayMs)
    }

    private fun beginSpeechCycle() {
        if (!shouldRun || isListening || pausedForForeground) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            scheduleNextListen(5000L)
            return
        }

        destroyRecognizer()
        val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
        ) {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
        } else {
            SpeechRecognizer.createSpeechRecognizer(this)
        }
        recognizer = rec
        rec.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                isListening = true
                backoffMs = 800L
            }

            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {
                isListening = false
            }

            override fun onError(error: Int) {
                isListening = false
                if (!shouldRun) return
                if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_CLIENT) {
                    destroyRecognizer()
                }
                backoffMs = if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                    600L
                } else {
                    (backoffMs * 2L).coerceAtMost(6000L)
                }
                scheduleNextListen(backoffMs)
            }

            override fun onResults(results: Bundle?) {
                isListening = false
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                handleHeardMatches(matches)
                if (shouldRun) scheduleNextListen(500L)
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                handleHeardMatches(matches)
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val listenIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        }
        try {
            rec.startListening(listenIntent)
        } catch (_: Exception) {
            isListening = false
            scheduleNextListen(2000L)
        }
    }

    private fun handleHeardMatches(matches: ArrayList<String>?) {
        if (matches.isNullOrEmpty()) return
        val now = System.currentTimeMillis()
        if (now - lastWakeTriggeredAt < 2500L) return

        for (raw in matches) {
            val lower = raw.lowercase(Locale.US).trim()
            val hitIndex = listOf(wakePhrase, "ok buddy", "buddy").firstNotNullOfOrNull { key ->
                val idx = lower.indexOf(key)
                if (idx >= 0) Pair(idx, key.length) else null
            } ?: continue

            lastWakeTriggeredAt = now
            val trailing = raw.substring((hitIndex.first + hitIndex.second).coerceAtMost(raw.length)).trim()
                .trimStart(',', '.', '!', '?')
                .trim()
            dispatchWakeCommand(trailing)
            break
        }
    }

    private fun dispatchWakeCommand(command: String) {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_WAKE_COMMAND, command)
        }
        try {
            startActivity(openIntent)
        } catch (_: Exception) {
        }
        try {
            val pending = PendingIntent.getActivity(
                this,
                9102,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val wakeNotif = NotificationCompat.Builder(this, CHANNEL_SERVICE)
                .setSmallIcon(R.drawable.ic_stat_buddy)
                .setContentTitle("Buddy 2.0 is listening")
                .setContentText(if (command.isNotBlank()) command else "Tap to speak with Buddy 2.0")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setAutoCancel(true)
                .setContentIntent(pending)
                .setFullScreenIntent(pending, true)
                .build()
            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            mgr.notify(9102, wakeNotif)
        } catch (_: Exception) {
        }
    }

    private fun destroyRecognizer() {
        try {
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (_: Exception) {
        }
        recognizer = null
        isListening = false
    }

    private fun ensureServiceChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (mgr.getNotificationChannel(CHANNEL_SERVICE) != null) return
        val ch = NotificationChannel(
            CHANNEL_SERVICE,
            "Buddy 2.0 Voice Listener",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Active while listening for Hey Buddy in the background"
            setShowBadge(false)
        }
        mgr.createNotificationChannel(ch)
    }

    private fun buildForegroundNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, BuddyAssistantService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val askIntent = PendingIntent.getActivity(
            this,
            2,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(EXTRA_WAKE_COMMAND, "")
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_stat_buddy)
            .setContentTitle("Buddy 2.0 Voice Active")
            .setContentText("Listening for \"Hey Buddy\" · Tap Ask Buddy or Stop")
            .setOngoing(true)
            .setContentIntent(askIntent)
            .addAction(0, "Ask Buddy", askIntent)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    private fun setPersistedEnabled(enabled: Boolean) {
        getSharedPreferences(PREFS_SERVICE, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_BG_ENABLED, enabled)
            .apply()
    }

    companion object {
        const val PREFS_SERVICE = "buddy_service_prefs"
        const val KEY_BG_ENABLED = "bg_wake_enabled"
        const val CHANNEL_SERVICE = "buddy_wake_service_v1"
        const val EXTRA_WAKE_WORD = "wake_word"
        const val EXTRA_WAKE_COMMAND = "buddy_wake_command"
        const val ACTION_STOP = "com.buddyai.assistant.ACTION_STOP_WAKE"
        private const val NOTIF_ID = 2042

        @Volatile
        var isServiceRunning: Boolean = false

        @Volatile
        var pausedForForeground: Boolean = false

        @Volatile
        private var activeInstance: BuddyAssistantService? = null

        @Volatile
        var customPorcupineHook: PorcupineEngineHook? = null

        fun setForegroundMicHold(paused: Boolean) {
            pausedForForeground = paused
            val svc = activeInstance ?: return
            svc.mainHandler.post {
                if (paused) {
                    svc.mainHandler.removeCallbacksAndMessages(null)
                    svc.destroyRecognizer()
                } else if (svc.shouldRun) {
                    svc.scheduleNextListen(350L)
                }
            }
        }
    }
}
