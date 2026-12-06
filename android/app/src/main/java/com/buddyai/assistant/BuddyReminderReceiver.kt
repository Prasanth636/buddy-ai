package com.buddyai.assistant

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject

class BuddyReminderReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val remId = intent.getStringExtra(EXTRA_REMINDER_ID) ?: return
        val title = intent.getStringExtra(EXTRA_TITLE) ?: "Buddy 2.0 Reminder"
        val body = intent.getStringExtra(EXTRA_BODY) ?: "Scheduled reminder"

        removePersistedReminder(context, remId)
        showInstantNotification(context, remId, title, body)
    }

    companion object {
        const val CHANNEL_REMINDERS = "buddy_reminders_v2"
        const val EXTRA_REMINDER_ID = "rem_id"
        const val EXTRA_TITLE = "rem_title"
        const val EXTRA_BODY = "rem_body"
        private const val PREFS_NAME = "buddy_alarms_prefs"
        private const val KEY_ALARMS = "pending_alarms"

        fun ensureReminderChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val mgr = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (mgr.getNotificationChannel(CHANNEL_REMINDERS) != null) return

            val soundUri = Uri.parse("android.resource://${context.packageName}/${R.raw.buddy_notify}")
            val attrs = AudioAttributes.Builder()
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .build()

            val channel = NotificationChannel(
                CHANNEL_REMINDERS,
                "Buddy 2.0 Reminders & Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Scheduled reminders and alerts from Buddy 2.0"
                setSound(soundUri, attrs)
                enableVibration(true)
                enableLights(true)
            }
            mgr.createNotificationChannel(channel)
        }

        fun showInstantNotification(context: Context, id: String, title: String, body: String): Boolean {
            ensureReminderChannel(context)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) return false
            }

            val launchIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val tapPending = PendingIntent.getActivity(
                context,
                id.hashCode(),
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = NotificationCompat.Builder(context, CHANNEL_REMINDERS)
                .setSmallIcon(R.drawable.ic_stat_buddy)
                .setContentTitle(title.ifBlank { "Buddy 2.0 Reminder" })
                .setContentText(body.ifBlank { "Scheduled reminder" })
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .setAutoCancel(true)
                .setContentIntent(tapPending)
                .build()

            NotificationManagerCompat.from(context).notify(id.hashCode(), notification)
            return true
        }

        fun scheduleAlarm(context: Context, id: String, title: String, body: String, triggerAtMs: Long, persist: Boolean = true) {
            if (triggerAtMs <= System.currentTimeMillis()) return
            ensureReminderChannel(context)
            if (persist) {
                savePersistedReminder(context, id, title, body, triggerAtMs)
            }
            val alarmIntent = Intent(context, BuddyReminderReceiver::class.java).apply {
                putExtra(EXTRA_REMINDER_ID, id)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_BODY, body)
            }
            val pending = PendingIntent.getBroadcast(
                context,
                id.hashCode(),
                alarmIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    if (am.canScheduleExactAlarms()) {
                        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pending)
                    } else {
                        val openAppIntent = Intent(context, MainActivity::class.java)
                        val showPending = PendingIntent.getActivity(
                            context,
                            id.hashCode(),
                            openAppIntent,
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                        )
                        am.setAlarmClock(AlarmManager.AlarmClockInfo(triggerAtMs, showPending), pending)
                    }
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pending)
                } else {
                    am.setExact(AlarmManager.RTC_WAKEUP, triggerAtMs, pending)
                }
            } catch (_: Exception) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pending)
            }
        }

        fun cancelAlarm(context: Context, id: String) {
            removePersistedReminder(context, id)
            val alarmIntent = Intent(context, BuddyReminderReceiver::class.java)
            val pending = PendingIntent.getBroadcast(
                context,
                id.hashCode(),
                alarmIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.cancel(pending)
        }

        fun rescheduleAllPersisted(context: Context) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val arr = try { JSONArray(prefs.getString(KEY_ALARMS, "[]")) } catch (_: Exception) { JSONArray() }
            val kept = JSONArray()
            val now = System.currentTimeMillis()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val triggerAt = obj.optLong("triggerAtMs", 0L)
                if (triggerAt > now) {
                    scheduleAlarm(
                        context,
                        obj.optString("id"),
                        obj.optString("title", "Buddy 2.0 Reminder"),
                        obj.optString("body", "Reminder"),
                        triggerAt,
                        persist = false
                    )
                    kept.put(obj)
                }
            }
            prefs.edit().putString(KEY_ALARMS, kept.toString()).apply()
        }

        private fun savePersistedReminder(context: Context, id: String, title: String, body: String, triggerAtMs: Long) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val arr = try { JSONArray(prefs.getString(KEY_ALARMS, "[]")) } catch (_: Exception) { JSONArray() }
            val next = JSONArray()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("id") != id) next.put(obj)
            }
            next.put(JSONObject().apply {
                put("id", id)
                put("title", title)
                put("body", body)
                put("triggerAtMs", triggerAtMs)
            })
            prefs.edit().putString(KEY_ALARMS, next.toString()).apply()
        }

        private fun removePersistedReminder(context: Context, id: String) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val arr = try { JSONArray(prefs.getString(KEY_ALARMS, "[]")) } catch (_: Exception) { JSONArray() }
            val next = JSONArray()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("id") != id) next.put(obj)
            }
            prefs.edit().putString(KEY_ALARMS, next.toString()).apply()
        }
    }
}
