package com.pixel.nfccard.xposed

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.ref.WeakReference
import kotlin.math.hypot

/**
 * Lightweight, version-proof LSPosed hook for Google Wallet (`com.google.android.apps.walletnfcrel`).
 *
 * Features (zero dependency on obfuscated Google Wallet internal classes):
 * 1. Pass Tap Interception: tapping a card whose title/semantics matches the trigger keyword
 *    (default "門禁卡") cancels the tap and launches our translucent M3E QuickSwitchActivity
 *    directly over Google Wallet.
 * 2. "Add to Wallet" Entry Injection: detects when the user opens Google Wallet's
 *    "新增至 Google 錢包" / "Add to Wallet" screen and injects a native Material 3 "門禁卡"
 *    entry card at the bottom that launches our Google-Wallet-styled WalletStyleAddCardActivity.
 */
class WalletPassHook : IXposedHookLoadPackage {

    companion object {
        private const val WALLET_PACKAGE = "com.google.android.apps.walletnfcrel"
        private const val MODULE_PACKAGE = "com.pixel.nfccard"
        private const val ACTION_QUICK_SWITCH = "com.pixel.nfccard.ACTION_QUICK_SWITCH"
        private const val ACTION_WALLET_ADD_CARD = "com.pixel.nfccard.ACTION_WALLET_ADD_CARD"
        private const val ADD_ROW_TAG = "pixel_nfc_add_access_card_row"

        const val PREF_FILE = "wallet_hook_prefs"
        const val KEY_TRIGGER_KEYWORD = "trigger_keyword"
        const val KEY_ENABLED = "hook_enabled"
        const val DEFAULT_KEYWORD = "門禁卡"

        private val ADD_SCREEN_SIGNATURES = listOf(
            "信用卡或簽帳金融卡",
            "會員卡",
            "禮物卡",
            "身分證件和個人資訊",
            "瞭解如何在錢包中新增項目",
            "付款卡",
            "交通卡",
            "Payment card",
            "Loyalty",
            "Gift card",
            "Transit pass"
        )

        private val getChildIdMethod by lazy {
            runCatching {
                AccessibilityNodeInfo::class.java.getMethod("getChildId", Int::class.javaPrimitiveType)
            }.getOrNull()
        }
    }

    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var lastTriggerTime = 0L

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private var pendingCheckRunnable: Runnable? = null

    private val prefs by lazy { XSharedPreferences(MODULE_PACKAGE, PREF_FILE) }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != WALLET_PACKAGE) return

        XposedBridge.log("PixelNfcWalletHook: Loaded into $WALLET_PACKAGE")

        // 1. Intercept taps on our custom access-card pass + re-check Add-to-Wallet screen after navigation taps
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
                            // Schedule a lightweight screen check after any tap (handles single-Activity Compose nav)
                            scheduleAddScreenCheck(activity, delayMs = 380L)

                            val now = SystemClock.uptimeMillis()
                            if (now - lastTriggerTime < 800L) return
                            if (now - downTime > 500L) return

                            val slop = ViewConfiguration.get(activity).scaledTouchSlop * 1.5f
                            val dist = hypot((event.rawX - downX).toDouble(), (event.rawY - downY).toDouble())
                            if (dist > slop) return

                            val keywords = loadKeywords()
                            if (keywords.isEmpty()) return

                            val decorView = activity.window?.decorView ?: return
                            // Do not intercept if the user tapped our own injected "Add Access Card" banner
                            val injected = decorView.findViewWithTag<View>(ADD_ROW_TAG)
                            if (injected != null && injected.isShown) {
                                val r = Rect()
                                injected.getGlobalVisibleRect(r)
                                if (r.contains(event.rawX.toInt(), event.rawY.toInt())) return
                            }

                            val hitX = event.rawX.toInt()
                            val hitY = event.rawY.toInt()
                            val maxCardHeight = (decorView.height * 0.55f).toInt().coerceAtLeast(300)

                            if (isMatchingCardAt(decorView, hitX, hitY, maxCardHeight, keywords)) {
                                lastTriggerTime = now
                                XposedBridge.log("PixelNfcWalletHook: Intercepted pass tap at ($hitX, $hitY)")

                                val cancel = MotionEvent.obtain(event)
                                cancel.action = MotionEvent.ACTION_CANCEL
                                param.args[0] = cancel

                                launchAction(activity, ACTION_QUICK_SWITCH, noAnim = true)
                            }
                        }
                    }
                }
            }
        )

        // 2. Check when Wallet activities resume or regain focus (e.g., opening "Add to Wallet" or returning from add flow)
        XposedHelpers.findAndHookMethod(
            Activity::class.java,
            "onResume",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val activity = param.thisObject as? Activity ?: return
                    scheduleAddScreenCheck(activity, delayMs = 300L)
                }
            }
        )

        XposedHelpers.findAndHookMethod(
            Activity::class.java,
            "onWindowFocusChanged",
            Boolean::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val activity = param.thisObject as? Activity ?: return
                    val hasFocus = param.args[0] as? Boolean ?: false
                    if (hasFocus) {
                        scheduleAddScreenCheck(activity, delayMs = 250L)
                    }
                }
            }
        )
    }

    private fun scheduleAddScreenCheck(activity: Activity, delayMs: Long) {
        val ref = WeakReference(activity)
        pendingCheckRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            val act = ref.get() ?: return@Runnable
            if (act.isFinishing || act.isDestroyed) return@Runnable
            updateAddAccessCardEntry(act)
        }
        pendingCheckRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun updateAddAccessCardEntry(activity: Activity) {
        val content = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        val enabled = isHookEnabled()
        val isAddScreen = enabled && detectAddToWalletScreen(activity.window?.decorView ?: content)
        val existing = content.findViewWithTag<View>(ADD_ROW_TAG)

        if (isAddScreen) {
            if (existing == null) {
                val card = buildNativeStyleAddAccessCardRow(activity)
                val lp = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM
                ).apply {
                    val side = dp(activity, 16)
                    val bottom = dp(activity, 40)
                    setMargins(side, 0, side, bottom)
                }
                content.addView(card, lp)
                XposedBridge.log("PixelNfcWalletHook: Injected Add Access Card row into Add-to-Wallet screen")
            } else {
                existing.visibility = View.VISIBLE
            }
        } else if (existing != null) {
            existing.visibility = View.GONE
        }
    }

    private fun buildNativeStyleAddAccessCardRow(activity: Activity): View {
        val isDark = (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

        val cardBg = if (isDark) Color.parseColor("#FF202124") else Color.parseColor("#FFF0F4F9")
        val strokeColor = if (isDark) Color.parseColor("#FF3C4043") else Color.parseColor("#FFD3E3FD")
        val iconBg = if (isDark) Color.parseColor("#FF1A73E8") else Color.parseColor("#FFD3E3FD")
        val iconFg = if (isDark) Color.WHITE else Color.parseColor("#FF041E49")
        val titleColor = if (isDark) Color.parseColor("#FFE8EAED") else Color.parseColor("#FF1F1F1F")
        val subColor = if (isDark) Color.parseColor("#FF9AA0A6") else Color.parseColor("#FF444746")

        val container = LinearLayout(activity).apply {
            tag = ADD_ROW_TAG
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            elevation = dp(activity, 6).toFloat()
            setPadding(dp(activity, 18), dp(activity, 14), dp(activity, 18), dp(activity, 14))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(activity, 24).toFloat()
                setColor(cardBg)
                setStroke(dp(activity, 1), strokeColor)
            }
            setOnClickListener {
                launchAction(activity, ACTION_WALLET_ADD_CARD, noAnim = false)
            }
        }

        // Circular badge icon
        val badge = TextView(activity).apply {
            text = "NFC"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(iconFg)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(iconBg)
            }
        }
        val badgeSize = dp(activity, 42)
        container.addView(
            badge,
            LinearLayout.LayoutParams(badgeSize, badgeSize).apply {
                marginEnd = dp(activity, 14)
            }
        )

        // Title + Subtitle
        val textCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val title = TextView(activity).apply {
            text = "門禁卡"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(titleColor)
        }
        val subtitle = TextView(activity).apply {
            text = "感應實體門禁卡新增 · 支援手機與手錶同步"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(subColor)
        }
        textCol.addView(title)
        textCol.addView(subtitle)
        container.addView(
            textCol,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )

        // Trailing chevron
        val arrow = TextView(activity).apply {
            text = "›"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            setTextColor(subColor)
        }
        container.addView(arrow)

        return container
    }

    private fun detectAddToWalletScreen(root: View): Boolean {
        val texts = mutableListOf<String>()
        collectVisibleTexts(root, texts, limit = 120)
        if (texts.isEmpty()) return false
        val matchedCount = ADD_SCREEN_SIGNATURES.count { sig ->
            texts.any { t -> t.contains(sig, ignoreCase = true) }
        }
        return matchedCount >= 2
    }

    private fun getChildNode(
        provider: AccessibilityNodeProvider,
        parent: AccessibilityNodeInfo,
        index: Int
    ): AccessibilityNodeInfo? {
        val method = getChildIdMethod
        if (method != null) {
            val packedId = runCatching { method.invoke(parent, index) as? Long }.getOrNull()
            if (packedId != null) {
                val virtualId = (packedId shr 32).toInt()
                val child = runCatching { provider.createAccessibilityNodeInfo(virtualId) }.getOrNull()
                if (child != null) return child
            }
        }
        return runCatching { parent.getChild(index) }.getOrNull()
    }

    private fun collectVisibleTexts(view: View, out: MutableList<String>, limit: Int) {
        if (out.size >= limit || !view.isShown || view.tag == ADD_ROW_TAG) return

        val provider = view.accessibilityNodeProvider
        if (provider != null) {
            val host = runCatching {
                provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID)
            }.getOrNull()
            if (host != null) {
                collectA11yTexts(provider, host, out, limit, 0)
            }
        }

        if (view is TextView && !view.text.isNullOrBlank()) {
            out.add(view.text.toString())
        }
        if (!view.contentDescription.isNullOrBlank()) {
            out.add(view.contentDescription.toString())
        }

        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (out.size >= limit) return
                collectVisibleTexts(view.getChildAt(i), out, limit)
            }
        }
    }

    private fun collectA11yTexts(
        provider: AccessibilityNodeProvider,
        node: AccessibilityNodeInfo,
        out: MutableList<String>,
        limit: Int,
        depth: Int
    ) {
        if (depth > 14 || out.size >= limit) return
        if (!node.text.isNullOrBlank()) out.add(node.text.toString())
        if (!node.contentDescription.isNullOrBlank()) out.add(node.contentDescription.toString())
        for (i in 0 until node.childCount) {
            if (out.size >= limit) return
            val child = getChildNode(provider, node, i) ?: continue
            collectA11yTexts(provider, child, out, limit, depth + 1)
        }
    }

    private fun isHookEnabled(): Boolean {
        runCatching { prefs.reload() }
        return runCatching { prefs.getBoolean(KEY_ENABLED, true) }.getOrDefault(true)
    }

    private fun loadKeywords(): List<String> {
        if (!isHookEnabled()) return emptyList()
        val raw = runCatching { prefs.getString(KEY_TRIGGER_KEYWORD, DEFAULT_KEYWORD) }
            .getOrDefault(DEFAULT_KEYWORD)
            .orEmpty()
        val list = raw.split(",", "，", ";", "\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        return list.ifEmpty { listOf(DEFAULT_KEYWORD) }
    }

    private fun launchAction(activity: Activity, action: String, noAnim: Boolean) {
        runCatching {
            val intent = Intent(action).apply {
                setPackage(MODULE_PACKAGE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (noAnim) addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
            }
            activity.startActivity(intent)
        }.onFailure {
            XposedBridge.log("PixelNfcWalletHook: Failed to launch $action: ${it.message}")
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
            if (!view.isShown || view.tag == ADD_ROW_TAG) return false
            view.getLocationOnScreen(loc)
            rect.set(loc[0], loc[1], loc[0] + view.width, loc[1] + view.height)
            if (!rect.contains(x, y)) return false

            val provider = view.accessibilityNodeProvider
            if (provider != null) {
                val hostNode = runCatching {
                    provider.createAccessibilityNodeInfo(AccessibilityNodeProvider.HOST_VIEW_ID)
                }.getOrNull()
                if (hostNode != null) {
                    if (searchA11yTree(provider, hostNode, x, y, maxCardHeight, keywords, 0)) return true
                }
            }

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
        if (isCardSized && node.isClickable && subtreeContainsKeyword(provider, node, keywords, 0)) {
            return true
        }

        for (i in 0 until node.childCount) {
            val child = getChildNode(provider, node, i) ?: continue
            if (searchA11yTree(provider, child, x, y, maxCardHeight, keywords, depth + 1)) return true
        }
        return false
    }

    private fun subtreeContainsKeyword(
        provider: AccessibilityNodeProvider,
        node: AccessibilityNodeInfo,
        keywords: List<String>,
        depth: Int
    ): Boolean {
        if (depth > 8) return false
        if (matchesText(node.text, keywords) || matchesText(node.contentDescription, keywords)) return true
        for (i in 0 until node.childCount) {
            val child = getChildNode(provider, node, i) ?: continue
            if (subtreeContainsKeyword(provider, child, keywords, depth + 1)) return true
        }
        return false
    }

    private fun matchesText(cs: CharSequence?, keywords: List<String>): Boolean {
        if (cs.isNullOrBlank()) return false
        val s = cs.toString()
        return keywords.any { kw -> s.contains(kw, ignoreCase = true) }
    }

    private fun dp(activity: Activity, value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            activity.resources.displayMetrics
        ).toInt()
}
