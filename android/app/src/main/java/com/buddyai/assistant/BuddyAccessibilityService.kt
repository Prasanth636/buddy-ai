package com.buddyai.assistant

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class BuddyAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val now = System.currentTimeMillis()
        if (now > pendingWhatsAppSendUntilMs) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg != "com.whatsapp" && pkg != "com.whatsapp.w4b") return

        if (!tryClickWhatsAppSend(pkg)) {
            mainHandler.postDelayed({ tryClickWhatsAppSend(pkg) }, 400L)
            mainHandler.postDelayed({ tryClickWhatsAppSend(pkg) }, 950L)
        }
    }

    private fun tryClickWhatsAppSend(pkg: String): Boolean {
        if (System.currentTimeMillis() > pendingWhatsAppSendUntilMs) return false
        val root = rootInActiveWindow ?: return false
        val sendIds = listOf("$pkg:id/send", "com.whatsapp:id/send", "com.whatsapp.w4b:id/send")
        for (id in sendIds) {
            if (clickFirstClickable(root.findAccessibilityNodeInfosByViewId(id))) {
                pendingWhatsAppSendUntilMs = 0L
                return true
            }
        }
        if (clickFirstSendDesc(root.findAccessibilityNodeInfosByText("Send")) || findSendRecursive(root)) {
            pendingWhatsAppSendUntilMs = 0L
            return true
        }
        return false
    }

    private fun findSendRecursive(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false
        val desc = node.contentDescription?.toString()?.trim()?.lowercase() ?: ""
        if ((desc == "send" || desc == "send message") && node.isClickable && node.isEnabled) {
            if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        }
        for (i in 0 until node.childCount) {
            if (findSendRecursive(node.getChild(i))) return true
        }
        return false
    }

    override fun onInterrupt() {
    }

    private fun clickFirstClickable(nodes: List<AccessibilityNodeInfo>?): Boolean {
        if (nodes.isNullOrEmpty()) return false
        for (node in nodes) {
            if (node.isClickable && node.isEnabled) {
                if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            }
            var parent = node.parent
            while (parent != null) {
                if (parent.isClickable && parent.isEnabled) {
                    if (parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                }
                parent = parent.parent
            }
        }
        return false
    }

    private fun clickFirstSendDesc(nodes: List<AccessibilityNodeInfo>?): Boolean {
        if (nodes.isNullOrEmpty()) return false
        for (node in nodes) {
            val desc = node.contentDescription?.toString()?.trim()?.lowercase() ?: ""
            if (desc == "send" && node.isClickable && node.isEnabled) {
                if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            }
        }
        return false
    }

    companion object {
        @Volatile
        private var pendingWhatsAppSendUntilMs: Long = 0L

        fun armAutoSend(windowMs: Long = 15000L) {
            pendingWhatsAppSendUntilMs = System.currentTimeMillis() + windowMs
        }

        fun isEnabled(context: Context): Boolean {
            return try {
                val enabled = Settings.Secure.getInt(
                    context.contentResolver,
                    Settings.Secure.ACCESSIBILITY_ENABLED,
                    0
                )
                if (enabled != 1) return false
                val services = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: return false
                val expected = "${context.packageName}/${BuddyAccessibilityService::class.java.name}"
                val splitter = TextUtils.SimpleStringSplitter(':')
                splitter.setString(services)
                while (splitter.hasNext()) {
                    if (splitter.next().equals(expected, ignoreCase = true)) return true
                }
                false
            } catch (_: Exception) {
                false
            }
        }
    }
}
