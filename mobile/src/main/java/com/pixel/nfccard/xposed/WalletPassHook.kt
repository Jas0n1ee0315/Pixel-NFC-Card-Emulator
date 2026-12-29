package com.pixel.nfccard.xposed

import android.app.Activity
import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import android.widget.TextView
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import kotlin.math.hypot

/**
 * Lightweight, version-proof LSPosed hook for Google Wallet (`com.google.android.apps.walletnfcrel`).
 *
 * Instead of hooking obfuscated Google Wallet internal classes that break on every update,
 * this hooks `Activity.dispatchTouchEvent` and checks the tapped card's Compose / View
 * AccessibilityNodeInfo tree for the user's configured trigger keyword (default: "門禁卡").
 * When matched, it cancels the tap (preventing the barcode pass detail page from opening)
 * and launches our translucent M3E QuickSwitchActivity right on top of Google Wallet.
 */
class WalletPassHook : IXposedHookLoadPackage {

    companion object {
        private const val WALLET_PACKAGE = "com.google.android.apps.walletnfcrel"
        private const val MODULE_PACKAGE = "com.pixel.nfccard"
        private const val ACTION_QUICK_SWITCH = "com.pixel.nfccard.ACTION_QUICK_SWITCH"
        const val PREF_FILE = "wallet_hook_prefs"
        const val KEY_TRIGGER_KEYWORD = "trigger_keyword"
        const val KEY_ENABLED = "hook_enabled"
        const val DEFAULT_KEYWORD = "門禁卡"
    }

    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var lastTriggerTime = 0L

    private val prefs by lazy { XSharedPreferences(MODULE_PACKAGE, PREF_FILE) }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != WALLET_PACKAGE) return

        XposedBridge.log("PixelNfcWalletHook: Loaded into $WALLET_PACKAGE")

        XposedHelpers.findAndHookMethod(
            Activity::class.java,
            "dispatchTouchEvent",
            MotionEvent::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val activity = param.thisObject as? Activity ?: return
                    val event = param.args[0] as? MotionEvent ?: return

                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            downX = event.rawX
                            downY = event.rawY
                            downTime = SystemClock.uptimeMillis()
                        }

                        MotionEvent.ACTION_UP -> {
                            val now = SystemClock.uptimeMillis()
                            if (now - lastTriggerTime < 800L) return
                            if (now - downTime > 500L) return

                            val slop = ViewConfiguration.get(activity).scaledTouchSlop * 1.5f
                            val dist = hypot((event.rawX - downX).toDouble(), (event.rawY - downY).toDouble())
                            if (dist > slop) return

                            val keywords = loadKeywords()
                            if (keywords.isEmpty()) return

                            val decorView = activity.window?.decorView ?: return
                            val hitX = event.rawX.toInt()
                            val hitY = event.rawY.toInt()
                            val maxCardHeight = (decorView.height * 0.55f).toInt().coerceAtLeast(300)

                            if (isMatchingCardAt(decorView, hitX, hitY, maxCardHeight, keywords)) {
                                lastTriggerTime = now
                                XposedBridge.log("PixelNfcWalletHook: Intercepted pass tap at ($hitX, $hitY)")

                                // Cancel the touch so Google Wallet does not navigate into the barcode detail screen
                                val cancel = MotionEvent.obtain(event)
                                cancel.action = MotionEvent.ACTION_CANCEL
                                param.args[0] = cancel

                                launchQuickSwitch(activity)
                            }
                        }
                    }
                }
            }
        )
    }

    private fun loadKeywords(): List<String> {
        runCatching { prefs.reload() }
        val enabled = runCatching { prefs.getBoolean(KEY_ENABLED, true) }.getOrDefault(true)
        if (!enabled) return emptyList()
        val raw = runCatching { prefs.getString(KEY_TRIGGER_KEYWORD, DEFAULT_KEYWORD) }
            .getOrDefault(DEFAULT_KEYWORD)
            .orEmpty()
        val list = raw.split(",", "，", ";", "\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        return list.ifEmpty { listOf(DEFAULT_KEYWORD) }
    }

    private fun launchQuickSwitch(activity: Activity) {
        runCatching {
            val intent = Intent(ACTION_QUICK_SWITCH).apply {
                setPackage(MODULE_PACKAGE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            }
            activity.startActivity(intent)
        }.onFailure {
            XposedBridge.log("PixelNfcWalletHook: Failed to launch QuickSwitchActivity: ${it.message}")
        }
    }

    private fun isMatchingCardAt(
        root: View,
        x: Int,
        y: Int,
        maxCardHeight: Int,
        keywords: List<String>
    ): Boolean {
        val loc = IntArray(2)
        val rect = Rect()

        fun visitView(view: View): Boolean {
            if (!view.isShown) return false
            view.getLocationOnScreen(loc)
            rect.set(loc[0], loc[1], loc[0] + view.width, loc[1] + view.height)
            if (!rect.contains(x, y)) return false

            // 1. Check Jetpack Compose / virtual AccessibilityNodeProvider tree (used by Google Wallet 26.x)
            val provider = view.accessibilityNodeProvider
            if (provider != null) {
                val hostNode = runCatching {
                    provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID)
                }.getOrNull()
                if (hostNode != null) {
                    val matched = searchA11yTree(provider, hostNode, x, y, maxCardHeight, keywords, depth = 0)
                    if (matched) return true
                }
            }

            // 2. Check classic Android Views (fallback)
            if (rect.height() <= maxCardHeight) {
                if (matchesText(view.contentDescription, keywords)) return true
                if (view is TextView && matchesText(view.text, keywords)) return true
            }

            if (view is ViewGroup) {
                for (i in view.childCount - 1 downTo 0) {
                    if (visitView(view.getChildAt(i))) return true
                }
            }
            return false
        }

        return visitView(root)
    }

    private fun searchA11yTree(
        provider: AccessibilityNodeProvider,
        node: AccessibilityNodeInfo,
        x: Int,
        y: Int,
        maxCardHeight: Int,
        keywords: List<String>,
        depth: Int
    ): Boolean {
        if (depth > 18) return false
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (!bounds.isEmpty && !bounds.contains(x, y)) return false

        val isCardSized = !bounds.isEmpty && bounds.height() <= maxCardHeight
        if (isCardSized && (matchesText(node.text, keywords) || matchesText(node.contentDescription, keywords))) {
            return true
        }

        // If this node is a clickable card-sized container containing the tap point,
        // inspect all text inside the card (so tapping the card artwork/blank area also matches!).
        if (isCardSized && node.isClickable && subtreeContainsKeyword(node, keywords, 0)) {
            return true
        }

        for (i in 0 until node.childCount) {
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            if (searchA11yTree(provider, child, x, y, maxCardHeight, keywords, depth + 1)) {
                return true
            }
        }
        return false
    }

    private fun subtreeContainsKeyword(
        node: AccessibilityNodeInfo,
        keywords: List<String>,
        depth: Int
    ): Boolean {
        if (depth > 8) return false
        if (matchesText(node.text, keywords) || matchesText(node.contentDescription, keywords)) {
            return true
        }
        for (i in 0 until node.childCount) {
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            if (subtreeContainsKeyword(child, keywords, depth + 1)) return true
        }
        return false
    }

    private fun matchesText(cs: CharSequence?, keywords: List<String>): Boolean {
        if (cs.isNullOrBlank()) return false
        val s = cs.toString()
        return keywords.any { kw -> s.contains(kw, ignoreCase = true) }
    }
}
