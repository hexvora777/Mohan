package com.jarvis.assistant.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ZARA AI — Advanced Accessibility Engine
 * Inspired by AURA Assistant architecture.
 *
 * Provides:
 * 1. High-fidelity structured JSON tree serialization.
 * 2. Element discovery by ID, text, role, bounds, and coordinates.
 * 3. Complete gesture suite: tap, double-tap, long-press, scroll, swipe.
 * 4. Window, activity, and foreground application state awareness.
 * 5. Direct system navigation: Back, Home, Recents, Notifications, QuickSettings.
 */
class ZaraAccessibilityService : JarvisAccessibilityService() {

    enum class ScrollDirection { UP, DOWN, LEFT, RIGHT }
    enum class ScrollDistance(val fraction: Float) {
        SMALL(0.20f),
        MEDIUM(0.45f),
        LARGE(0.75f)
    }

    data class UiElement(
        val id: String,
        val resourceId: String,
        val type: String,
        val className: String,
        val text: String,
        val contentDescription: String,
        val isClickable: Boolean,
        val isEditable: Boolean,
        val isScrollable: Boolean,
        val isEnabled: Boolean,
        val isFocused: Boolean,
        val isVisibleToUser: Boolean,
        val bounds: Rect,
        val center: Point
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("id", id)
            put("resource_id", resourceId)
            put("type", type)
            put("class_name", className)
            put("text", text)
            put("content_description", contentDescription)
            put("clickable", isClickable)
            put("editable", isEditable)
            put("scrollable", isScrollable)
            put("enabled", isEnabled)
            put("focused", isFocused)
            put("visible", isVisibleToUser)
            put("bounds", JSONArray().apply {
                put(bounds.left)
                put(bounds.top)
                put(bounds.right)
                put(bounds.bottom)
            })
            put("center", JSONArray().apply {
                put(center.x)
                put(center.y)
            })
        }
    }

    data class UiHierarchy(
        val packageName: String,
        val activityName: String,
        val timestamp: Long,
        val screenWidth: Int,
        val screenHeight: Int,
        val elements: List<UiElement>
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("package", packageName)
            put("activity", activityName)
            put("timestamp", timestamp)
            put("screen_width", screenWidth)
            put("screen_height", screenHeight)
            val elemsArray = JSONArray()
            elements.forEach { elemsArray.put(it.toJson()) }
            put("elements", elemsArray)
            put("total_elements", elements.size)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
        Log.i(TAG, "ZaraAccessibilityService connected and initialized")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        super.onAccessibilityEvent(event)
        event ?: return

        val pkg = event.packageName?.toString().orEmpty()
        val cls = event.className?.toString().orEmpty()

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            _currentPackage.value = pkg
            if (cls.isNotBlank() && !cls.startsWith("android.view.") && !cls.startsWith("android.widget.")) {
                _currentActivity.value = cls
            }
        }
    }

    override fun onDestroy() {
        if (activeInstance == this) {
            activeInstance = null
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "ZaraAccessibility"

        @Volatile
        var activeInstance: ZaraAccessibilityService? = null
            internal set

        private val _currentPackage = MutableStateFlow("")
        val currentPackage: StateFlow<String> = _currentPackage.asStateFlow()

        private val _currentActivity = MutableStateFlow("")
        val currentActivity: StateFlow<String> = _currentActivity.asStateFlow()

        /**
         * Resolves the active AccessibilityService instance, checking ZaraAccessibilityService first,
         * then falling back to JarvisAccessibilityService.
         */
        fun getService(): AccessibilityService? {
            return activeInstance ?: JarvisAccessibilityService.instance
        }

        fun isAvailable(): Boolean = getService() != null

        // ---------------------------------------------------------------------
        // Hierarchy Serialization
        // ---------------------------------------------------------------------

        fun getStructuredHierarchy(maxElements: Int = 120): UiHierarchy {
            val service = getService()
            val root = if (service is JarvisAccessibilityService) {
                service.getActiveRootNode()
            } else {
                service?.rootInActiveWindow
            }

            val pkg = root?.packageName?.toString() ?: _currentPackage.value
            val act = _currentActivity.value
            val (width, height) = getScreenDimensions(service)

            if (root == null) {
                return UiHierarchy(
                    packageName = pkg,
                    activityName = act,
                    timestamp = System.currentTimeMillis(),
                    screenWidth = width,
                    screenHeight = height,
                    elements = emptyList()
                )
            }

            val elements = mutableListOf<UiElement>()
            traverseNodeTree(root, elements, maxElements, 0)

            return UiHierarchy(
                packageName = pkg,
                activityName = act,
                timestamp = System.currentTimeMillis(),
                screenWidth = width,
                screenHeight = height,
                elements = elements
            )
        }

        fun getStructuredHierarchyJson(maxElements: Int = 120): JSONObject {
            return getStructuredHierarchy(maxElements).toJson()
        }

        private fun traverseNodeTree(
            node: AccessibilityNodeInfo?,
            output: MutableList<UiElement>,
            maxElements: Int,
            depth: Int
        ) {
            if (node == null || output.size >= maxElements || depth > 30) return

            val rect = Rect()
            node.getBoundsInScreen(rect)

            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val viewId = node.viewIdResourceName?.toString().orEmpty()
            val cls = node.className?.toString().orEmpty()
            val isClickable = node.isClickable
            val isEditable = node.isEditable
            val isScrollable = node.isScrollable

            val hasMeaningfulContent = text.isNotBlank() || desc.isNotBlank() || viewId.isNotBlank() || isClickable || isEditable
            val isVisible = node.isVisibleToUser && rect.width() > 0 && rect.height() > 0

            if (hasMeaningfulContent && isVisible) {
                val simpleType = when {
                    cls.contains("Button", ignoreCase = true) -> "Button"
                    cls.contains("EditText", ignoreCase = true) || cls.contains("TextInput", ignoreCase = true) -> "EditText"
                    cls.contains("TextView", ignoreCase = true) -> "TextView"
                    cls.contains("ImageView", ignoreCase = true) -> "ImageView"
                    cls.contains("CheckBox", ignoreCase = true) -> "CheckBox"
                    cls.contains("Switch", ignoreCase = true) -> "Switch"
                    cls.contains("RadioButton", ignoreCase = true) -> "RadioButton"
                    cls.contains("ProgressBar", ignoreCase = true) || cls.contains("SeekBar", ignoreCase = true) -> "ProgressBar"
                    cls.contains("RecyclerView", ignoreCase = true) || cls.contains("ListView", ignoreCase = true) -> "ListView"
                    isClickable -> "Clickable"
                    isEditable -> "Editable"
                    else -> "View"
                }

                val cleanId = if (viewId.isNotBlank()) {
                    viewId.substringAfterLast(":id/").substringAfterLast("/")
                } else if (text.isNotBlank()) {
                    text.take(24).lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')
                } else if (desc.isNotBlank()) {
                    desc.take(24).lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')
                } else {
                    "node_${output.size + 1}"
                }

                output.add(
                    UiElement(
                        id = cleanId,
                        resourceId = viewId,
                        type = simpleType,
                        className = cls,
                        text = text,
                        contentDescription = desc,
                        isClickable = isClickable,
                        isEditable = isEditable,
                        isScrollable = isScrollable,
                        isEnabled = node.isEnabled,
                        isFocused = node.isFocused,
                        isVisibleToUser = node.isVisibleToUser,
                        bounds = rect,
                        center = Point(rect.centerX(), rect.centerY())
                    )
                )
            }

            for (i in 0 until node.childCount) {
                if (output.size >= maxElements) break
                val child = try {
                    node.getChild(i)
                } catch (e: Exception) {
                    null
                }
                if (child != null) {
                    traverseNodeTree(child, output, maxElements, depth + 1)
                    try { child.recycle() } catch (_: Exception) {}
                }
            }
        }

        // ---------------------------------------------------------------------
        // Gesture Execution
        // ---------------------------------------------------------------------

        fun tap(x: Float, y: Float): Boolean {
            val service = getService() ?: return false
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false

            return try {
                val path = Path().apply { moveTo(x, y) }
                val stroke = GestureDescription.StrokeDescription(path, 0, 50)
                val gesture = GestureDescription.Builder().addStroke(stroke).build()
                dispatchGestureSync(service, gesture)
            } catch (e: Exception) {
                Log.e(TAG, "tap failed at ($x, $y): ${e.message}")
                false
            }
        }

        fun doubleTap(x: Float, y: Float): Boolean {
            val service = getService() ?: return false
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false

            return try {
                val path = Path().apply { moveTo(x, y) }
                val stroke1 = GestureDescription.StrokeDescription(path, 0, 40)
                val stroke2 = GestureDescription.StrokeDescription(path, 100, 40)
                val gesture = GestureDescription.Builder()
                    .addStroke(stroke1)
                    .addStroke(stroke2)
                    .build()
                dispatchGestureSync(service, gesture)
            } catch (e: Exception) {
                Log.e(TAG, "doubleTap failed at ($x, $y): ${e.message}")
                false
            }
        }

        fun longPress(x: Float, y: Float, durationMs: Long = 700L): Boolean {
            val service = getService() ?: return false
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false

            return try {
                val path = Path().apply { moveTo(x, y) }
                val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
                val gesture = GestureDescription.Builder().addStroke(stroke).build()
                dispatchGestureSync(service, gesture)
            } catch (e: Exception) {
                Log.e(TAG, "longPress failed at ($x, $y): ${e.message}")
                false
            }
        }

        fun swipe(
            startX: Float,
            startY: Float,
            endX: Float,
            endY: Float,
            durationMs: Long = 300L
        ): Boolean {
            val service = getService() ?: return false
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false

            return try {
                val path = Path().apply {
                    moveTo(startX, startY)
                    lineTo(endX, endY)
                }
                val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
                val gesture = GestureDescription.Builder().addStroke(stroke).build()
                dispatchGestureSync(service, gesture)
            } catch (e: Exception) {
                Log.e(TAG, "swipe failed: ${e.message}")
                false
            }
        }

        fun scroll(
            direction: ScrollDirection,
            distance: ScrollDistance = ScrollDistance.MEDIUM
        ): Boolean {
            val service = getService() ?: return false
            val (width, height) = getScreenDimensions(service)

            val centerX = width / 2f
            val centerY = height / 2f
            val delta = height * distance.fraction

            return when (direction) {
                ScrollDirection.UP -> {
                    // Scrolling up moves content down: swipe downward
                    val startY = centerY - (delta / 2f)
                    val endY = centerY + (delta / 2f)
                    swipe(centerX, startY, centerX, endY, 350L)
                }
                ScrollDirection.DOWN -> {
                    // Scrolling down moves content up: swipe upward
                    val startY = centerY + (delta / 2f)
                    val endY = centerY - (delta / 2f)
                    swipe(centerX, startY, centerX, endY, 350L)
                }
                ScrollDirection.LEFT -> {
                    val deltaX = width * distance.fraction
                    val startX = centerX + (deltaX / 2f)
                    val endX = centerX - (deltaX / 2f)
                    swipe(startX, centerY, endX, centerY, 350L)
                }
                ScrollDirection.RIGHT -> {
                    val deltaX = width * distance.fraction
                    val startX = centerX - (deltaX / 2f)
                    val endX = centerX + (deltaX / 2f)
                    swipe(startX, centerY, endX, centerY, 350L)
                }
            }
        }

        private fun dispatchGestureSync(service: AccessibilityService, gesture: GestureDescription): Boolean {
            val completed = AtomicBoolean(false)
            val success = AtomicBoolean(false)

            service.dispatchGesture(
                gesture,
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        success.set(true)
                        completed.set(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        success.set(false)
                        completed.set(true)
                    }
                },
                Handler(Looper.getMainLooper())
            )

            val startTime = System.currentTimeMillis()
            while (!completed.get() && System.currentTimeMillis() - startTime < 2000L) {
                Thread.sleep(15)
            }

            return success.get()
        }

        // ---------------------------------------------------------------------
        // Element Discovery & Direct Clicks
        // ---------------------------------------------------------------------

        fun clickElement(idOrText: String): Boolean {
            val hierarchy = getStructuredHierarchy(150)
            val cleanTarget = idOrText.trim().lowercase()

            val matched = hierarchy.elements.firstOrNull {
                it.id.equals(cleanTarget, ignoreCase = true) ||
                it.resourceId.endsWith("/$cleanTarget", ignoreCase = true) ||
                it.text.equals(cleanTarget, ignoreCase = true) ||
                it.contentDescription.equals(cleanTarget, ignoreCase = true)
            } ?: hierarchy.elements.firstOrNull {
                it.text.contains(cleanTarget, ignoreCase = true) ||
                it.contentDescription.contains(cleanTarget, ignoreCase = true)
            }

            if (matched != null) {
                Log.i(TAG, "clickElement: found match '${matched.id}' at (${matched.center.x}, ${matched.center.y})")
                return tap(matched.center.x.toFloat(), matched.center.y.toFloat())
            }

            // Fallback to JarvisAccessibilityService native programmatic search
            val jarvis = JarvisAccessibilityService.instance
            if (jarvis != null) {
                val root = jarvis.getActiveRootNode()
                if (root != null) {
                    val nodes = root.findAccessibilityNodeInfosByText(idOrText)
                    for (node in nodes) {
                        if (jarvis.clickNodeAndTap(node)) return true
                    }
                }
            }

            return false
        }

        fun typeTextIntoFocused(text: String, clearFirst: Boolean = false): Boolean {
            val service = getService() ?: return false
            val root = if (service is JarvisAccessibilityService) {
                service.getActiveRootNode()
            } else {
                service.rootInActiveWindow
            } ?: return false

            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?: findFirstEditable(root)
                ?: return false

            if (clearFirst) {
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
                }
                focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }

            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            return focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }

        private fun findFirstEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.isEditable) return node
            for (i in 0 until node.childCount) {
                val child = try { node.getChild(i) } catch (_: Exception) { null }
                val found = findFirstEditable(child)
                if (found != null) return found
            }
            return null
        }

        // ---------------------------------------------------------------------
        // Global Actions
        // ---------------------------------------------------------------------

        fun pressBack(): Boolean = getService()?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) ?: false
        fun pressHome(): Boolean = getService()?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) ?: false
        fun pressRecentApps(): Boolean = getService()?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS) ?: false
        fun openNotifications(): Boolean = getService()?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS) ?: false
        fun openQuickSettings(): Boolean = getService()?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS) ?: false

        fun lockScreen(): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                getService()?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN) ?: false
            } else false
        }

        // ---------------------------------------------------------------------
        // Screen Dimension Helpers
        // ---------------------------------------------------------------------

        private fun getScreenDimensions(service: AccessibilityService?): Pair<Int, Int> {
            val context = service ?: return Pair(1080, 2400)
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                ?: return Pair(1080, 2400)

            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = wm.currentWindowMetrics.bounds
                Pair(bounds.width(), bounds.height())
            } else {
                val metrics = DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealMetrics(metrics)
                Pair(metrics.widthPixels, metrics.heightPixels)
            }
        }
    }
}
