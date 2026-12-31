package com.pslive.phone

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Optional, strictly time-boxed AccessibilityService that taps the "العب / Play" button
 * inside Momiji or Asobi right after live translation starts, then immediately disarms.
 */
class RemotePlayAutoClickerService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        isServiceConnected = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val now = System.currentTimeMillis()
        if (now > armedUntilMs) return
        if (now - lastAttemptMs < ATTEMPT_COOLDOWN_MS) return

        val root = rootInActiveWindow ?: return
        val pkgName = (event?.packageName?.toString() ?: root.packageName?.toString()).orEmpty().lowercase()
        if (pkgName.isEmpty() || pkgName == packageName.lowercase()) return

        val target = targetApp
        val matchesTarget = target.keywords.any { kw -> pkgName.contains(kw) }
        if (!matchesTarget) return

        lastAttemptMs = now

        // Priority 1: Explicit Play / Connect button ("العب", "Play", "Connect", "اتصال")
        val playNode = findMatchingNode(root, PLAY_BUTTON_LABELS, exactPreferred = true)
        if (playNode != null) {
            if (clickNodeOrCenter(playNode)) {
                armedUntilMs = 0L
                AppState.setStage(
                    DiagnosticStage.CAPTURE,
                    StageLevel.OK,
                    "تم الضغط تلقائياً على «العب» داخل ${target.displayName}"
                )
                return
            }
        }

        // Priority 2: Clickable PS5 / PS4 console card (for Asobi or console list screens without a separate Play button)
        val consoleNode = findConsoleCardNode(root)
        if (consoleNode != null) {
            if (clickNodeOrCenter(consoleNode)) {
                // Keep armed briefly (4s) in case clicking the card reveals a Play/Connect confirmation button
                armedUntilMs = minOf(armedUntilMs, now + 4500L)
                AppState.setStage(
                    DiagnosticStage.CAPTURE,
                    StageLevel.OK,
                    "تم اختيار جهاز PlayStation تلقائياً داخل ${target.displayName}"
                )
            }
        }
    }

    override fun onInterrupt() {
        disarm()
    }

    override fun onDestroy() {
        isServiceConnected = false
        disarm()
        super.onDestroy()
    }

    private fun findMatchingNode(
        root: AccessibilityNodeInfo,
        labels: Set<String>,
        exactPreferred: Boolean
    ): AccessibilityNodeInfo? {
        var partialMatch: AccessibilityNodeInfo? = null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0

        while (queue.isNotEmpty() && visited < MAX_NODES_VISIT) {
            val node = queue.removeFirst()
            visited++
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()

            if (text.isNotEmpty() || desc.isNotEmpty()) {
                val lowerText = text.lowercase()
                val lowerDesc = desc.lowercase()

                if (EXCLUDED_BUTTON_TERMS.any { ex -> lowerText.contains(ex) || lowerDesc.contains(ex) }) {
                    // Never click "Add console", "Support", "Settings", "Delete"
                } else {
                    if (lowerText in labels || lowerDesc in labels) {
                        return node
                    }
                    if (!exactPreferred && partialMatch == null) {
                        if (labels.any { l -> lowerText.contains(l) || lowerDesc.contains(l) }) {
                            partialMatch = node
                        }
                    }
                }
            }

            val count = node.childCount
            for (i in 0 until count) {
                val child = node.getChild(i) ?: continue
                queue.add(child)
            }
        }
        return partialMatch
    }

    private fun findConsoleCardNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0

        while (queue.isNotEmpty() && visited < MAX_NODES_VISIT) {
            val node = queue.removeFirst()
            visited++
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val combined = "$text $desc".lowercase()

            val mentionsConsole = combined.contains("ps5") || combined.contains("ps4")
            val isExcluded = EXCLUDED_BUTTON_TERMS.any { combined.contains(it) }
            if (mentionsConsole && !isExcluded) {
                val clickable = findClickableAncestor(node)
                if (clickable != null) return clickable
            }

            val count = node.childCount
            for (i in 0 until count) {
                val child = node.getChild(i) ?: continue
                queue.add(child)
            }
        }
        return null
    }

    private fun findClickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var curr: AccessibilityNodeInfo? = node
        var depth = 0
        while (curr != null && depth <= 4) {
            if (curr.isClickable && curr.isEnabled) return curr
            curr = curr.parent
            depth++
        }
        return null
    }

    private fun clickNodeOrCenter(node: AccessibilityNodeInfo): Boolean {
        val clickable = findClickableAncestor(node)
        if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return true
        }
        // Fallback: tap exact visual center of the button via Accessibility gesture
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (bounds.width() < 8 || bounds.height() < 8) return false
        val cx = bounds.exactCenterX()
        val cy = bounds.exactCenterY()
        if (cx <= 0f || cy <= 0f) return false

        val tapPath = Path().apply { moveTo(cx, cy) }
        val stroke = GestureDescription.StrokeDescription(tapPath, 0L, 65L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    companion object {
        private const val ATTEMPT_COOLDOWN_MS = 500L
        private const val MAX_NODES_VISIT = 160

        private val PLAY_BUTTON_LABELS = setOf(
            "العب",
            "تشغيل",
            "بدء اللعب",
            "اتصال",
            "play",
            "connect",
            "start",
            "stream",
            "wake & connect",
            "wake and connect",
            "connect to ps5",
            "connect to ps4"
        )

        private val EXCLUDED_BUTTON_TERMS = setOf(
            "إضافة", "اضافة", "ادعم", "دعم", "إعدادات", "اعدادات", "حذف", "تعديل",
            "add", "support", "donate", "settings", "delete", "remove", "edit", "register"
        )

        @Volatile
        var isServiceConnected: Boolean = false
            private set

        @Volatile
        private var armedUntilMs: Long = 0L

        @Volatile
        private var targetApp: RemotePlayApp = RemotePlayApp.MOMIJI

        @Volatile
        private var lastAttemptMs: Long = 0L

        fun armForAutoConnect(app: RemotePlayApp, durationMs: Long = 14_000L) {
            targetApp = app
            lastAttemptMs = 0L
            armedUntilMs = System.currentTimeMillis() + durationMs
        }

        fun disarm() {
            armedUntilMs = 0L
        }

        fun isEnabledInSettings(context: Context): Boolean {
            if (isServiceConnected) return true
            val expected = ComponentName(context, RemotePlayAutoClickerService::class.java).flattenToString()
            val expectedShort = "${context.packageName}/${RemotePlayAutoClickerService::class.java.name}"
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            return enabled.split(':').any { entry ->
                entry.equals(expected, ignoreCase = true) || entry.equals(expectedShort, ignoreCase = true)
            }
        }
    }
}
