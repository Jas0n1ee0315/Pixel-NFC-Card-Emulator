package com.pixel.nfccard.xposed

import android.app.Activity
import android.app.Application
import android.content.Context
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
import org.luckypray.dexkit.DexKitBridge
import java.lang.ref.WeakReference
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.hypot

/**
 * LSPosed hook for Google Wallet (`com.google.android.apps.walletnfcrel`).
 *
 * 1. Native "Add to Wallet" Compose list injection (via DexKit):
 *    Dynamically discovers the Add-to-Wallet UI state builder method from stable R.string IDs
 *    (`add_pass_from_image_with_receipt_subtitle` / `add_gift_card_subtitle`), hooks it,
 *    and appends a 100% native Google Wallet row item ("門禁卡") right into the LazyColumn list.
 *    Tapping it launches our Google-Wallet-styled WalletStyleAddCardActivity.
 *
 * 2. Home-screen pass tap interception:
 *    Tapping a card whose title matches the trigger keyword (default "門禁卡") cancels the tap
 *    and slides up our translucent M3E QuickSwitchActivity right on top of Google Wallet.
 */
class WalletPassHook : IXposedHookLoadPackage {

    companion object {
        private const val WALLET_PACKAGE = "com.google.android.apps.walletnfcrel"
        private const val MODULE_PACKAGE = "com.pixel.nfccard"
        private const val ACTION_QUICK_SWITCH = "com.pixel.nfccard.ACTION_QUICK_SWITCH"
        private const val ACTION_WALLET_ADD_CARD = "com.pixel.nfccard.ACTION_WALLET_ADD_CARD"
        private const val CLASS_QUICK_SWITCH = "com.pixel.nfccard.QuickSwitchActivity"
        private const val CLASS_WALLET_ADD_CARD = "com.pixel.nfccard.WalletStyleAddCardActivity"
        private const val INJECTED_ADD_SUBTITLE = "感應實體門禁卡新增 · 支援手機與手錶同步"

        const val PREF_FILE = "wallet_hook_prefs"
        const val KEY_TRIGGER_KEYWORD = "trigger_keyword"
        const val KEY_ENABLED = "hook_enabled"
        const val DEFAULT_KEYWORD = "門禁卡"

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

    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var topActivityRef: WeakReference<Activity>? = null
    private val dexKitInstalled = AtomicBoolean(false)

    private val prefs by lazy { XSharedPreferences(MODULE_PACKAGE, PREF_FILE) }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != WALLET_PACKAGE) return

        XposedBridge.log("PixelNfcWalletHook: Loaded into $WALLET_PACKAGE")

        // Capture Application context & install DexKit native list injection once
        XposedHelpers.findAndHookMethod(
            Application::class.java,
            "onCreate",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val app = param.thisObject as? Application ?: return
                    appContext = app
                    if (dexKitInstalled.compareAndSet(false, true)) {
                        installDexKitAddToWalletHook(app, lpparam)
                    }
                }
            }
        )

        // Track top Activity for clean Activity launching
        XposedHelpers.findAndHookMethod(
            Activity::class.java,
            "onResume",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val act = param.thisObject as? Activity ?: return
                    topActivityRef = WeakReference(act)
                }
            }
        )

        // Intercept home-screen taps on custom "門禁卡" pass -> open translucent QuickSwitchActivity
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
    }

    /**
     * Uses DexKit to dynamically discover Google Wallet's Add-to-Wallet Compose UI state builder
     * and injects a native "門禁卡" row directly into its List<RowItem>.
     */
    private fun installDexKitAddToWalletHook(app: Application, lpparam: XC_LoadPackage.LoadPackageParam) {
        runCatching {
            val res = app.resources
            val photoSubtitleId = res.getIdentifier(
                "add_pass_from_image_with_receipt_subtitle", "string", WALLET_PACKAGE
            ).takeIf { it != 0 } ?: res.getIdentifier(
                "add_pass_from_image_subtitle", "string", WALLET_PACKAGE
            )
            val giftSubtitleId = res.getIdentifier(
                "add_gift_card_subtitle", "string", WALLET_PACKAGE
            )

            if (photoSubtitleId == 0 && giftSubtitleId == 0) {
                XposedBridge.log("PixelNfcWalletHook: Could not resolve Add-to-Wallet R.string IDs")
                return
            }

            System.loadLibrary("dexkit")
            val apkPath = lpparam.appInfo?.sourceDir ?: app.applicationInfo.sourceDir
            DexKitBridge.create(apkPath).use { bridge ->
                // 1. Find the Add-to-Wallet state builder method (uses photoSubtitleId and returns a state class with a List field)
                val candidateMethods = bridge.findMethod {
                    matcher {
                        if (photoSubtitleId != 0) {
                            usingNumbers(photoSubtitleId)
                        } else {
                            usingNumbers(giftSubtitleId)
                        }
                    }
                }

                var builderMethod: Method? = null
                var listField: Field? = null
                val cl = lpparam.classLoader

                for (mData in candidateMethods) {
                    val m = runCatching { mData.getMethodInstance(cl) }.getOrNull() ?: continue
                    val retType = m.returnType
                    if (retType == Void.TYPE || retType.isPrimitive || retType == String::class.java) continue
                    val lf = retType.declaredFields.firstOrNull {
                        List::class.java.isAssignableFrom(it.type) && !Modifier.isStatic(it.modifiers)
                    }
                    if (lf != null) {
                        builderMethod = m
                        listField = lf
                        break
                    }
                }

                if (builderMethod == null || listField == null) {
                    XposedBridge.log("PixelNfcWalletHook: DexKit could not find Add-to-Wallet builder method (candidates=${candidateMethods.size})")
                    return
                }

                // 2. Also discover the String-backed Text wrapper subclass (e.g. Lbbou; extending Lbbov; with <init>(String))
                //    We inspect the first row item's title field type lazily at hook time, or pre-index subclasses via DexKit.
                val rowClassCache = HashMap<Class<*>, Constructor<*>>()
                val bridgeApkPath = apkPath

                XposedBridge.log(
                    "PixelNfcWalletHook: Hooked Add-to-Wallet builder ${builderMethod.declaringClass.name}.${builderMethod.name} -> ${builderMethod.returnType.name}"
                )

                val targetListField = listField.apply { isAccessible = true }
                XposedBridge.hookMethod(
                    builderMethod,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (!isHookEnabled()) return
                            val stateObj = param.result ?: return
                            val origList = runCatching { targetListField.get(stateObj) as? List<*> }.getOrNull()
                            if (origList.isNullOrEmpty()) return

                            val templateRow = origList.lastOrNull() ?: return
                            val rowClass = templateRow.javaClass

                            // Avoid double-injection if state is rebuilt with our item already present
                            val alreadyInjected = origList.any { item ->
                                item != null && item.toString().contains("門禁卡")
                            }
                            if (alreadyInjected) return

                            val newRow = createNativeAccessCardRow(
                                templateRow = templateRow,
                                rowClass = rowClass,
                                classLoader = cl,
                                apkPath = bridgeApkPath,
                                stringTextCtorCache = rowClassCache
                            ) ?: return

                            val merged = ArrayList<Any?>(origList.size + 1)
                            merged.addAll(origList)
                            merged.add(newRow)
                            targetListField.set(stateObj, merged)
                            XposedBridge.log("PixelNfcWalletHook: Injected native '門禁卡' row into Add-to-Wallet list (size=${merged.size})")
                        }
                    }
                )
            }
        }.onFailure {
            XposedBridge.log("PixelNfcWalletHook: DexKit hook setup failed: ${it.message}")
            XposedBridge.log(it)
        }
    }

    /**
     * Clones a native Google Wallet Add-to-Wallet row item (e.g. Lbfmp;) via reflection,
     * replacing its Title, Subtitle, and onClick Function0 lambda while keeping Google Wallet's
     * exact native icon style, spacing, divider, and Material 3 typography.
     */
    private fun createNativeAccessCardRow(
        templateRow: Any,
        rowClass: Class<*>,
        classLoader: ClassLoader,
        apkPath: String,
        stringTextCtorCache: MutableMap<Class<*>, Constructor<*>>
    ): Any? {
        return runCatching {
            val fields = rowClass.declaredFields
                .filterNot { Modifier.isStatic(it.modifiers) }
                .onEach { it.isAccessible = true }

            // Find the Text wrapper base class: appears as the first 2-3 fields (title, subtitle, trailing)
            // Identified by having a method (Context) -> CharSequence
            val textFields = fields.filter { f ->
                !f.type.isPrimitive && f.type != String::class.java &&
                    f.type.methods.any { m ->
                        m.parameterCount == 1 &&
                            m.parameterTypes[0] == Context::class.java &&
                            CharSequence::class.java.isAssignableFrom(m.returnType)
                    }
            }
            if (textFields.size < 2) {
                XposedBridge.log("PixelNfcWalletHook: Could not identify title/subtitle Text fields on ${rowClass.name}")
                return null
            }

            val textBaseClass = textFields[0].type
            val stringTextCtor = stringTextCtorCache.getOrPut(textBaseClass) {
                findStringTextConstructor(apkPath, textBaseClass, classLoader)
                    ?: error("No String subclass found for ${textBaseClass.name}")
            }

            // Find the onClick 0-arg functional interface field (e.g. Lbxjv; with 1 zero-arg method)
            val onClickField = fields.firstOrNull { f ->
                f.type.isInterface && f.type.methods.count { it.parameterCount == 0 && !Modifier.isStatic(it.modifiers) } == 1
            }

            val newTitle = stringTextCtor.newInstance("門禁卡")
            val newSubtitle = stringTextCtor.newInstance(INJECTED_ADD_SUBTITLE)
            val newOnClick = onClickField?.let { f ->
                Proxy.newProxyInstance(classLoader, arrayOf(f.type)) { _, _, _ ->
                    val ctx = topActivityRef?.get() ?: appContext
                    if (ctx != null) {
                        launchAction(ctx, ACTION_WALLET_ADD_CARD, noAnim = false)
                    }
                    null
                }
            }

            // Instantiate via the no-arg constructor or sun.misc.Unsafe / reflection copy of all fields
            val newRow = try {
                rowClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            } catch (_: Throwable) {
                // Fallback: allocateInstance via Unsafe
                val unsafeClass = Class.forName("sun.misc.Unsafe")
                val theUnsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
                unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(theUnsafe, rowClass)
            }

            for (f in fields) {
                f.set(newRow, f.get(templateRow))
            }
            textFields[0].set(newRow, newTitle)
            textFields[1].set(newRow, newSubtitle)
            if (textFields.size >= 3) {
                textFields[2].set(newRow, null)
            }
            if (onClickField != null && newOnClick != null) {
                onClickField.set(newRow, newOnClick)
            }
            newRow
        }.onFailure {
            XposedBridge.log("PixelNfcWalletHook: Failed to clone native row item: ${it.message}")
            XposedBridge.log(it)
        }.getOrNull()
    }

    private fun findStringTextConstructor(
        apkPath: String,
        textBaseClass: Class<*>,
        classLoader: ClassLoader
    ): Constructor<*>? {
        return DexKitBridge.create(apkPath).use { bridge ->
            val subs = bridge.findClass {
                matcher {
                    superClass(textBaseClass.name)
                    fields {
                        count(1)
                        add { type(String::class.java.name) }
                    }
                }
            }
            for (cData in subs) {
                val cls = runCatching { cData.getInstance(classLoader) }.getOrNull() ?: continue
                val ctor = runCatching {
                    cls.getDeclaredConstructor(String::class.java).apply { isAccessible = true }
                }.getOrNull()
                if (ctor != null) {
                    XposedBridge.log("PixelNfcWalletHook: Found String Text wrapper ${cls.name}")
                    return@use ctor
                }
            }
            null
        }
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

    private fun launchAction(context: Context, action: String, noAnim: Boolean) {
        runCatching {
            val className = if (action == ACTION_WALLET_ADD_CARD) CLASS_WALLET_ADD_CARD else CLASS_QUICK_SWITCH
            val intent = Intent(action).apply {
                setClassName(MODULE_PACKAGE, className)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (noAnim) addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
            }
            context.startActivity(intent)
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
            if (!view.isShown) return false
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
            // Do NOT intercept taps on our own injected "Add to Wallet" row — let its native onClick fire!
            if (subtreeContainsKeyword(provider, node, listOf(INJECTED_ADD_SUBTITLE), 0)) {
                return false
            }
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
}
