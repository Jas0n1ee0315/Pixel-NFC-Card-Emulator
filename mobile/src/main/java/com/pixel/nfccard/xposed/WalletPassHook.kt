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
import com.pixel.nfccard.QuickSwitchActivity
import com.pixel.nfccard.shared.model.NfcCard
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
 * 1. Native Home-Screen Access Card Tiles (via DexKit):
 *    Dynamically discovers Google Wallet's home-screen pass list state class from
 *    `R.string.archived_passes_button`, reads all access cards synced from our app,
 *    and injects a native pass tile for each card directly into Google Wallet's home screen!
 *    Tapping a tile launches QuickSwitchActivity to switch to that card in the background.
 *
 * 2. Native "Add to Wallet" Compose list injection (via DexKit):
 *    Dynamically discovers the Add-to-Wallet UI state builder method from
 *    `R.string.add_pass_from_image_with_receipt_subtitle` / `add_gift_card_subtitle`,
 *    and appends a native "門禁卡" row that launches WalletStyleAddCardActivity.
 *
 * 3. Fallback pass tap interception for any manually created pass matching trigger keywords.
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
        private const val INJECTED_HOME_KEY_PREFIX = "pixel_nfc_home_"

        const val PREF_FILE = "wallet_hook_prefs"
        const val KEY_TRIGGER_KEYWORD = "trigger_keyword"
        const val KEY_ENABLED = "hook_enabled"
        const val KEY_CARDS_JSON = "cards_json"
        const val KEY_ACTIVE_CARD_ID = "active_card_id"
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
    @Volatile
    private var nfcDrawableResId: Int = 0
    private val dexKitInstalled = AtomicBoolean(false)
    private val loggedHomeTileClass = AtomicBoolean(false)
    private val loggedGridTileClass = AtomicBoolean(false)
    private val drawableIconCtorCache = HashMap<Class<*>, Constructor<*>>()
    @Volatile
    private var iconBaseClassCache: Class<*>? = null

    private val prefs by lazy { XSharedPreferences(MODULE_PACKAGE, PREF_FILE) }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != WALLET_PACKAGE) return

        XposedBridge.log("PixelNfcWalletHook: Loaded into $WALLET_PACKAGE")

        XposedHelpers.findAndHookMethod(
            Application::class.java,
            "onCreate",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val app = param.thisObject as? Application ?: return
                    appContext = app
                    if (dexKitInstalled.compareAndSet(false, true)) {
                        installDexKitHooks(app, lpparam)
                    }
                }
            }
        )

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

        // Fallback home-screen tap interceptor for manually created passes matching trigger keywords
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

    private fun installDexKitHooks(app: Application, lpparam: XC_LoadPackage.LoadPackageParam) {
        runCatching {
            val res = app.resources
            nfcDrawableResId = listOf(
                "gs_contactless_vd_theme_24",
                "quantum_gm_ic_contactless_vd_theme_24",
                "default_nfc_icon",
                "gs_key_vd_theme_24"
            ).firstNotNullOfOrNull { name ->
                res.getIdentifier(name, "drawable", WALLET_PACKAGE).takeIf { it != 0 }
            } ?: 0

            System.loadLibrary("dexkit")
            val apkPath = lpparam.appInfo?.sourceDir ?: app.applicationInfo.sourceDir
            val cl = lpparam.classLoader
            val stringTextCtorCache = HashMap<Class<*>, Constructor<*>>()

            DexKitBridge.create(apkPath).use { bridge ->
                installAddToWalletHook(app, bridge, cl, apkPath, stringTextCtorCache)
                installRealHomePinnedGridHook(bridge, cl, apkPath, stringTextCtorCache)
                installHomePassTilesHook(app, bridge, cl, apkPath, stringTextCtorCache)
            }
        }.onFailure {
            XposedBridge.log("PixelNfcWalletHook: DexKit setup failed: ${it.message}")
            XposedBridge.log(it)
        }
    }

    /**
     * Hooks Google Wallet's Home Screen 2-column pinned pass grid ViewModel (e.g. `Luhv;.e() -> List<Luhx>`),
     * discovered dynamically via its unique signature: a ViewModel class containing drag-reorder
     * `(int, int) -> void`, `() -> List`, and `(List) -> void`.
     * Prepends our synced access cards directly onto the main Home Screen 2-column grid!
     */
    private fun installRealHomePinnedGridHook(
        bridge: DexKitBridge,
        cl: ClassLoader,
        apkPath: String,
        stringTextCtorCache: MutableMap<Class<*>, Constructor<*>>
    ) {
        val candidateClasses = bridge.findClass {
            matcher {
                methods {
                    add {
                        returnType("void")
                        paramTypes("int", "int")
                    }
                    add {
                        returnType(List::class.java.name)
                        paramCount(0)
                    }
                    add {
                        returnType("void")
                        paramTypes(List::class.java.name)
                    }
                }
            }
        }

        var homeGridVmClass: Class<*>? = null
        for (cData in candidateClasses) {
            val cls = runCatching { cData.getInstance(cl) }.getOrNull() ?: continue
            if (View::class.java.isAssignableFrom(cls)) continue
            if (cls.name.startsWith("android.") || cls.name.startsWith("androidx.") || cls.name.startsWith("com.google.android.flexbox")) {
                continue
            }
            val hasBoxedIntSetter = cls.declaredMethods.any {
                !Modifier.isStatic(it.modifiers) &&
                    it.returnType == Void.TYPE &&
                    it.parameterCount == 1 &&
                    it.parameterTypes[0] == java.lang.Integer::class.java
            }
            if (!hasBoxedIntSetter) continue
            homeGridVmClass = cls
            break
        }

        if (homeGridVmClass == null) {
            XposedBridge.log("PixelNfcWalletHook: Could not locate Home 2-column pinned grid ViewModel")
            return
        }

        fun injectIntoGridList(origList: List<*>): List<Any?>? {
            if (origList.isEmpty()) return null
            if (origList.any { it != null && it.toString().contains(INJECTED_HOME_KEY_PREFIX) }) return null
            val (cards, activeCardId) = loadSyncedCards()
            if (cards.isEmpty()) return null

            val templateWrapper = origList.lastOrNull() ?: return null
            if (loggedGridTileClass.compareAndSet(false, true)) {
                val fieldDesc = templateWrapper.javaClass.declaredFields
                    .filterNot { Modifier.isStatic(it.modifiers) }
                    .joinToString(", ") { "${it.name}:${it.type.simpleName}" }
                XposedBridge.log(
                    "PixelNfcWalletHook: HomeGrid item class=${templateWrapper.javaClass.name} fields=[$fieldDesc]"
                )
            }

            val injected = cards.mapNotNull { card ->
                cloneHomePassTile(
                    templateTile = templateWrapper,
                    card = card,
                    isActive = card.id == activeCardId,
                    classLoader = cl,
                    apkPath = apkPath,
                    stringTextCtorCache = stringTextCtorCache
                )
            }
            if (injected.isEmpty()) return null
            val merged = ArrayList<Any?>(origList.size + injected.size)
            merged.addAll(injected)
            merged.addAll(origList)
            XposedBridge.log("PixelNfcWalletHook: Injected ${injected.size} access card(s) into Home 2-column grid (total=${merged.size})")
            return merged
        }

        // Hook 1: j(List) -> void (updates the pinned grid list)
        val listSetter = homeGridVmClass.declaredMethods.firstOrNull {
            !Modifier.isStatic(it.modifiers) &&
                it.returnType == Void.TYPE &&
                it.parameterCount == 1 &&
                List::class.java.isAssignableFrom(it.parameterTypes[0])
        }
        if (listSetter != null) {
            XposedBridge.log("PixelNfcWalletHook: Hooked Home grid setter ${homeGridVmClass.name}.${listSetter.name}(List)")
            XposedBridge.hookMethod(
                listSetter,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!isHookEnabled()) return
                        val origList = param.args.getOrNull(0) as? List<*> ?: return
                        val merged = injectIntoGridList(origList) ?: return
                        param.args[0] = merged
                    }
                }
            )
        }

        // Hook 2: e() -> List
        val listGetter = homeGridVmClass.declaredMethods.firstOrNull {
            !Modifier.isStatic(it.modifiers) &&
                it.parameterCount == 0 &&
                List::class.java.isAssignableFrom(it.returnType)
        }
        if (listGetter != null) {
            XposedBridge.log("PixelNfcWalletHook: Hooked Home grid getter ${homeGridVmClass.name}.${listGetter.name}() -> List")
            XposedBridge.hookMethod(
                listGetter,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!isHookEnabled()) return
                        val origList = param.result as? List<*> ?: return
                        val merged = injectIntoGridList(origList) ?: return
                        param.result = merged
                    }
                }
            )
        }

        // Hook 3: b() -> Luhi; (Home grid UI state object containing List field(s))
        val stateGetter = homeGridVmClass.declaredMethods.firstOrNull { m ->
            !Modifier.isStatic(m.modifiers) &&
                m.parameterCount == 0 &&
                !m.returnType.isPrimitive &&
                !List::class.java.isAssignableFrom(m.returnType) &&
                m.returnType.declaredFields.any { List::class.java.isAssignableFrom(it.type) && !Modifier.isStatic(it.modifiers) }
        }
        if (stateGetter != null) {
            val stateListFields = stateGetter.returnType.declaredFields
                .filter { List::class.java.isAssignableFrom(it.type) && !Modifier.isStatic(it.modifiers) }
                .onEach { it.isAccessible = true }
            XposedBridge.log("PixelNfcWalletHook: Hooked Home grid state ${homeGridVmClass.name}.${stateGetter.name}() -> ${stateGetter.returnType.name}")
            XposedBridge.hookMethod(
                stateGetter,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!isHookEnabled()) return
                        val stateObj = param.result ?: return
                        for (f in stateListFields) {
                            val origList = runCatching { f.get(stateObj) as? List<*> }.getOrNull() ?: continue
                            val merged = injectIntoGridList(origList) ?: continue
                            f.set(stateObj, merged)
                            break
                        }
                    }
                }
            )
        }
    }

    /**
     * Hooks Google Wallet's home-screen pass list state class (e.g. `Laaeg;`, discovered via
     * `R.string.archived_passes_button`) and injects a native tile for every access card
     * stored in our app.
     */
    private fun installHomePassTilesHook(
        app: Application,
        bridge: DexKitBridge,
        cl: ClassLoader,
        apkPath: String,
        stringTextCtorCache: MutableMap<Class<*>, Constructor<*>>
    ) {
        val archivedBtnId = app.resources.getIdentifier("archived_passes_button", "string", WALLET_PACKAGE)
        if (archivedBtnId == 0) {
            XposedBridge.log("PixelNfcWalletHook: Could not resolve R.string.archived_passes_button")
            return
        }

        val ctorsUsingArchived = bridge.findMethod {
            matcher {
                name("<init>")
                usingNumbers(archivedBtnId)
            }
        }

        var homeStateClass: Class<*>? = null
        for (mData in ctorsUsingArchived) {
            val cls = runCatching { mData.declaredClass?.getInstance(cl) }.getOrNull() ?: continue
            val listFields = cls.declaredFields.filter {
                List::class.java.isAssignableFrom(it.type) && !Modifier.isStatic(it.modifiers)
            }
            if (listFields.isNotEmpty()) {
                homeStateClass = cls
                break
            }
        }

        if (homeStateClass == null) {
            XposedBridge.log("PixelNfcWalletHook: Could not locate home-screen pass state class")
            return
        }

        val primaryCtor = homeStateClass.declaredConstructors.maxByOrNull { it.parameterCount } ?: return
        val listFields = homeStateClass.declaredFields
            .filter { List::class.java.isAssignableFrom(it.type) && !Modifier.isStatic(it.modifiers) }
            .onEach { it.isAccessible = true }

        XposedBridge.log(
            "PixelNfcWalletHook: Hooked Home pass state ${homeStateClass.name}.<init>(${primaryCtor.parameterCount} args), listFields=${listFields.map { it.name }}"
        )

        XposedBridge.hookMethod(
            primaryCtor,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!isHookEnabled()) return
                    val stateObj = param.thisObject ?: return
                    val (cards, activeCardId) = loadSyncedCards()
                    if (cards.isEmpty()) return

                    // Find the first non-empty pass tile List field on the home state object
                    val targetField = listFields.firstOrNull { f ->
                        val l = runCatching { f.get(stateObj) as? List<*> }.getOrNull()
                        !l.isNullOrEmpty()
                    } ?: return

                    val origList = (targetField.get(stateObj) as? List<*>) ?: return
                    if (origList.any { it != null && it.toString().contains(INJECTED_HOME_KEY_PREFIX) }) {
                        return
                    }

                    // Prefer a letter-avatar tile (no brand image) if available, otherwise last tile
                    val templateTile = origList.firstOrNull { tile ->
                        tile != null && tile.toString().length < 600
                    } ?: origList.lastOrNull() ?: return
                    if (loggedHomeTileClass.compareAndSet(false, true)) {
                        val fieldDesc = templateTile.javaClass.declaredFields
                            .filterNot { Modifier.isStatic(it.modifiers) }
                            .joinToString(", ") { "${it.name}:${it.type.simpleName}" }
                        XposedBridge.log(
                            "PixelNfcWalletHook: Home tile class=${templateTile.javaClass.name} fields=[$fieldDesc]"
                        )
                    }

                    val injected = cards.mapNotNull { card ->
                        val isActive = card.id == activeCardId
                        cloneHomePassTile(
                            templateTile = templateTile,
                            card = card,
                            isActive = isActive,
                            classLoader = cl,
                            apkPath = apkPath,
                            stringTextCtorCache = stringTextCtorCache
                        )
                    }
                    if (injected.isEmpty()) return

                    val merged = ArrayList<Any?>(origList.size + injected.size)
                    merged.addAll(injected)
                    merged.addAll(origList)
                    targetField.set(stateObj, merged)
                    XposedBridge.log("PixelNfcWalletHook: Injected ${injected.size} access card tile(s) into Wallet home screen")
                }
            }
        )
    }

    private fun cloneHomePassTile(
        templateTile: Any,
        card: NfcCard,
        isActive: Boolean,
        classLoader: ClassLoader,
        apkPath: String,
        stringTextCtorCache: MutableMap<Class<*>, Constructor<*>>
    ): Any? {
        return runCatching {
            val tileClass = templateTile.javaClass
            val newTile = allocateClone(tileClass, templateTile)
            val titleStr = card.name
            val subtitleStr = if (isActive) "● 模擬中 · ${card.uid}" else "門禁卡 · ${card.uid}"
            val uniqueKey = "$INJECTED_HOME_KEY_PREFIX${card.id}"

            val patchedDirect = patchTileObjectFields(
                obj = newTile,
                uniqueKey = uniqueKey,
                title = titleStr,
                subtitle = subtitleStr,
                cardId = card.id,
                classLoader = classLoader,
                apkPath = apkPath,
                stringTextCtorCache = stringTextCtorCache,
                depth = 0
            )
            if (!patchedDirect) {
                XposedBridge.log("PixelNfcWalletHook: Could not patch title/onClick on ${tileClass.name}")
                return null
            }
            newTile
        }.onFailure {
            XposedBridge.log("PixelNfcWalletHook: Failed cloning home tile: ${it.message}")
        }.getOrNull()
    }

    /**
     * Recursively (up to depth 2) patches title/subtitle (`Lbbov;` or `String`), unique key `String`,
     * and 0-arg `onClick` functional interface on a cloned Google Wallet tile object.
     */
    private fun patchTileObjectFields(
        obj: Any,
        uniqueKey: String,
        title: String,
        subtitle: String,
        cardId: String,
        classLoader: ClassLoader,
        apkPath: String,
        stringTextCtorCache: MutableMap<Class<*>, Constructor<*>>,
        depth: Int
    ): Boolean {
        if (depth > 2) return false
        val fields = obj.javaClass.declaredFields
            .filterNot { Modifier.isStatic(it.modifiers) }
            .onEach { it.isAccessible = true }

        var patchedAnyText = false

        // 1. Patch Text-wrapper fields (e.g. Lbbov; with method (Context) -> CharSequence)
        val textFields = fields.filter { f ->
            !f.type.isPrimitive && f.type != String::class.java &&
                f.type.methods.any { m ->
                    m.parameterCount == 1 &&
                        m.parameterTypes[0] == Context::class.java &&
                        CharSequence::class.java.isAssignableFrom(m.returnType)
                }
        }
        if (textFields.isNotEmpty()) {
            val ctor = stringTextCtorCache.getOrPut(textFields[0].type) {
                findStringTextConstructor(apkPath, textFields[0].type, classLoader)
                    ?: error("No String subclass for ${textFields[0].type.name}")
            }
            val titleTextObj = ctor.newInstance(title)
            val subtitleTextObj = ctor.newInstance(subtitle)

            // Check if a nested main-title wrapper exists (e.g. `d: bevy` in Google Wallet `bevo`,
            // which holds a `bbov` field for the large bold card title while `c: bbov` is the small eyebrow!)
            var patchedNestedMainTitle = false
            run {
                val titleIdx = fields.indexOf(textFields[0])
                val subIdx = if (textFields.size >= 2) fields.indexOf(textFields[1]) else -1
                for ((idx, f) in fields.withIndex()) {
                    if (idx <= titleIdx || (subIdx != -1 && idx >= subIdx)) continue
                    val subVal = f.get(obj) ?: continue
                    if (f.type.isPrimitive || f.type.isEnum || f.type.isInterface) continue
                    val innerTextField = subVal.javaClass.declaredFields.firstOrNull { inf ->
                        !Modifier.isStatic(inf.modifiers) && textFields[0].type.isAssignableFrom(inf.type)
                    }
                    if (innerTextField != null) {
                        val subClone = allocateClone(subVal.javaClass, subVal)
                        innerTextField.isAccessible = true
                        innerTextField.set(subClone, titleTextObj)
                        f.set(obj, subClone)
                        patchedNestedMainTitle = true
                        break
                    }
                }
            }

            if (patchedNestedMainTitle) {
                // `c` is the small top eyebrow, `d` is the main bold title (patched above), `e` is the subtitle
                textFields[0].set(obj, ctor.newInstance("NFC 門禁卡"))
                if (textFields.size >= 2) {
                    textFields[1].set(obj, subtitleTextObj)
                }
            } else {
                textFields[0].set(obj, titleTextObj)
                if (textFields.size >= 2) {
                    textFields[1].set(obj, subtitleTextObj)
                }
            }

            // Clear any remaining Text fields (e.g. loyalty points / balance / extra lines)
            for (idx in 2 until textFields.size) {
                textFields[idx].set(obj, null)
            }
            patchedAnyText = true
        }

        // 2. Patch String fields (unique key if Text wrappers existed, or title/subtitle if plain Strings)
        val stringFields = fields.filter { it.type == String::class.java }
        if (stringFields.isNotEmpty()) {
            if (patchedAnyText) {
                // First non-empty String field is typically the pass/tile ID key
                val idField = stringFields.firstOrNull { !(it.get(obj) as? String).isNullOrBlank() }
                    ?: stringFields.first()
                idField.set(obj, uniqueKey)
            } else {
                // Plain String-based tile model
                stringFields[0].set(obj, uniqueKey)
                if (stringFields.size >= 2) {
                    stringFields[1].set(obj, title)
                    patchedAnyText = true
                }
                if (stringFields.size >= 3) {
                    stringFields[2].set(obj, subtitle)
                }
            }
        }

        // 3. Patch 0-arg onClick lambda interface (e.g. Lbxjv;)
        val onClickField = fields.firstOrNull { f ->
            f.type.isInterface &&
                f.type.methods.count { it.parameterCount == 0 && !Modifier.isStatic(it.modifiers) } == 1
        }
        if (onClickField != null) {
            val proxy = Proxy.newProxyInstance(classLoader, arrayOf(onClickField.type)) { _, _, _ ->
                val ctx = topActivityRef?.get() ?: appContext
                if (ctx != null) {
                    launchAction(ctx, ACTION_QUICK_SWITCH, noAnim = true, targetCardId = cardId)
                }
                null
            }
            onClickField.set(obj, proxy)
        }

        // 3b. Replace brand logo with Google Wallet's native contactless NFC icon, clear custom tile color,
        // and neutralize nested star-button callbacks (works at depth 0 for `bevo` and depth 1 for `Luhx.bevo`).
        if (patchedAnyText && textFields.isNotEmpty()) {
            val titleIdx = fields.indexOf(textFields[0])
            for ((idx, f) in fields.withIndex()) {
                if (f.type.isPrimitive || f.type.isEnum || f.type == String::class.java) continue
                if (f in textFields || f == onClickField) continue

                val cachedBase = iconBaseClassCache
                val isIconField = (idx < titleIdx) ||
                    (cachedBase != null && cachedBase.isAssignableFrom(f.type))
                if (isIconField) {
                    val nfcIcon = createNativeNfcIcon(apkPath, f.type, classLoader)
                    if (nfcIcon != null && f.type.isInstance(nfcIcon)) {
                        iconBaseClassCache = f.type
                        runCatching { f.set(obj, nfcIcon) }
                    }
                    continue
                }
                val isBoxedInt = f.type == java.lang.Integer::class.java
                val isColorWrapper = runCatching {
                    val subFields = f.type.declaredFields.filterNot { Modifier.isStatic(it.modifiers) }
                    subFields.isNotEmpty() && subFields.all {
                        it.type == Int::class.javaPrimitiveType ||
                            it.type == Long::class.javaPrimitiveType ||
                            it.type == java.lang.Integer::class.java
                    }
                }.getOrDefault(false)

                if (isBoxedInt || isColorWrapper) {
                    runCatching { f.set(obj, null) }
                    continue
                }

                // Neutralize any nested Star / Favorite button callback (e.g. `j: bewa -> bevz -> bfqu`)
                // so tapping the star icon on our injected card NEVER toggles the cloned loyalty card!
                val subVal = f.get(obj)
                if (subVal != null) {
                    val neutralized = neutralizeNestedCallbacks(subVal, classLoader, depth = 0)
                    if (neutralized != null) {
                        runCatching { f.set(obj, neutralized) }
                    }
                }
            }
        }

        // 4. If title/subtitle live inside a nested model field (e.g., tile.cardData), clone and patch it too
        if (!patchedAnyText && depth < 2) {
            for (f in fields) {
                val sub = f.get(obj) ?: continue
                val t = f.type
                if (t.isPrimitive || t.isEnum || t.isInterface || t.name.startsWith("java.") || t.name.startsWith("android.")) {
                    continue
                }
                val subClone = runCatching { allocateClone(sub.javaClass, sub) }.getOrNull() ?: continue
                if (patchTileObjectFields(subClone, uniqueKey, title, subtitle, cardId, classLoader, apkPath, stringTextCtorCache, depth + 1)) {
                    f.set(obj, subClone)
                    patchedAnyText = true
                    break
                }
            }
        }

        return patchedAnyText
    }

    private fun installAddToWalletHook(
        app: Application,
        bridge: DexKitBridge,
        cl: ClassLoader,
        apkPath: String,
        stringTextCtorCache: MutableMap<Class<*>, Constructor<*>>
    ) {
        val res = app.resources
        val photoSubtitleId = res.getIdentifier(
            "add_pass_from_image_with_receipt_subtitle", "string", WALLET_PACKAGE
        ).takeIf { it != 0 } ?: res.getIdentifier(
            "add_pass_from_image_subtitle", "string", WALLET_PACKAGE
        )
        val giftSubtitleId = res.getIdentifier("add_gift_card_subtitle", "string", WALLET_PACKAGE)

        if (photoSubtitleId == 0 && giftSubtitleId == 0) {
            XposedBridge.log("PixelNfcWalletHook: Could not resolve Add-to-Wallet R.string IDs")
            return
        }

        val candidateMethods = bridge.findMethod {
            matcher {
                if (photoSubtitleId != 0) usingNumbers(photoSubtitleId) else usingNumbers(giftSubtitleId)
            }
        }

        var builderMethod: Method? = null
        var listField: Field? = null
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
            XposedBridge.log("PixelNfcWalletHook: DexKit could not find Add-to-Wallet builder method")
            return
        }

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
                    val alreadyInjected = origList.any { it != null && it.toString().contains("門禁卡") }
                    if (alreadyInjected) return

                    val newRow = createNativeAddAccessCardRow(
                        templateRow = templateRow,
                        classLoader = cl,
                        apkPath = apkPath,
                        stringTextCtorCache = stringTextCtorCache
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

    private fun createNativeAddAccessCardRow(
        templateRow: Any,
        classLoader: ClassLoader,
        apkPath: String,
        stringTextCtorCache: MutableMap<Class<*>, Constructor<*>>
    ): Any? {
        return runCatching {
            val rowClass = templateRow.javaClass
            val fields = rowClass.declaredFields
                .filterNot { Modifier.isStatic(it.modifiers) }
                .onEach { it.isAccessible = true }

            val textFields = fields.filter { f ->
                !f.type.isPrimitive && f.type != String::class.java &&
                    f.type.methods.any { m ->
                        m.parameterCount == 1 &&
                            m.parameterTypes[0] == Context::class.java &&
                            CharSequence::class.java.isAssignableFrom(m.returnType)
                    }
            }
            if (textFields.size < 2) return null

            val stringTextCtor = stringTextCtorCache.getOrPut(textFields[0].type) {
                findStringTextConstructor(apkPath, textFields[0].type, classLoader)
                    ?: error("No String subclass found for ${textFields[0].type.name}")
            }

            val onClickField = fields.firstOrNull { f ->
                f.type.isInterface && f.type.methods.count { it.parameterCount == 0 && !Modifier.isStatic(it.modifiers) } == 1
            }

            val newRow = allocateClone(rowClass, templateRow)
            // Replace the cloned row's icon with Google Wallet's native contactless NFC vector icon
            val iconField = fields.firstOrNull { f ->
                !f.type.isPrimitive && !f.type.isEnum && !f.type.isInterface &&
                    f.type != String::class.java && f !in textFields && f.get(templateRow) != null
            }
            if (iconField != null) {
                val nfcIcon = createNativeNfcIcon(apkPath, iconField.type, classLoader)
                if (nfcIcon != null && iconField.type.isInstance(nfcIcon)) {
                    runCatching { iconField.set(newRow, nfcIcon) }
                }
            }
            textFields[0].set(newRow, stringTextCtor.newInstance("門禁卡"))
            textFields[1].set(newRow, stringTextCtor.newInstance(INJECTED_ADD_SUBTITLE))
            if (textFields.size >= 3) textFields[2].set(newRow, null)

            if (onClickField != null) {
                val proxy = Proxy.newProxyInstance(classLoader, arrayOf(onClickField.type)) { _, _, _ ->
                    val ctx = topActivityRef?.get() ?: appContext
                    if (ctx != null) {
                        launchAction(ctx, ACTION_WALLET_ADD_CARD, noAnim = false)
                    }
                    null
                }
                onClickField.set(newRow, proxy)
            }
            newRow
        }.onFailure {
            XposedBridge.log("PixelNfcWalletHook: Failed to clone native Add row: ${it.message}")
        }.getOrNull()
    }

    /**
     * Clones a nested action/star-button object (e.g. `bevz -> bfqu`) and replaces any 0-arg or 1-arg
     * functional callback interfaces inside it with a no-op Proxy so tapping the star on our injected
     * card never mutates the template loyalty card.
     */
    private fun neutralizeNestedCallbacks(obj: Any, classLoader: ClassLoader, depth: Int): Any? {
        if (depth > 2) return null
        val cls = obj.javaClass
        if (cls.isPrimitive || cls.isEnum || cls.isInterface || cls.name.startsWith("java.") || cls.name.startsWith("android.")) {
            return null
        }
        val fields = cls.declaredFields.filterNot { Modifier.isStatic(it.modifiers) }
        var changed = false
        val clone by lazy { allocateClone(cls, obj) }

        for (f in fields) {
            f.isAccessible = true
            val v = f.get(obj) ?: continue
            val isCallbackInterface = f.type.isInterface &&
                f.type.methods.count { !Modifier.isStatic(it.modifiers) && it.parameterCount <= 1 } == 1
            if (isCallbackInterface) {
                val noOp = Proxy.newProxyInstance(classLoader, arrayOf(f.type)) { _, _, _ -> null }
                f.set(clone, noOp)
                changed = true
            } else if (depth < 2) {
                val nested = neutralizeNestedCallbacks(v, classLoader, depth + 1)
                if (nested != null) {
                    f.set(clone, nested)
                    changed = true
                }
            }
        }
        return if (changed) clone else null
    }

    private fun allocateClone(clazz: Class<*>, source: Any): Any {
        val instance = try {
            clazz.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        } catch (_: Throwable) {
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val theUnsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
            unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(theUnsafe, clazz)
        }
        var cur: Class<*>? = clazz
        while (cur != null && cur != Any::class.java) {
            for (f in cur.declaredFields) {
                if (Modifier.isStatic(f.modifiers)) continue
                f.isAccessible = true
                f.set(instance, f.get(source))
            }
            cur = cur.superclass
        }
        return instance
    }

    /**
     * Dynamically finds Google Wallet's `@DrawableRes`-backed Icon subclass (e.g. `Lbfpe;(<init>(int))`
     * extending `Lbfpf;`) via DexKit and instantiates it with Google Wallet's built-in contactless NFC icon.
     */
    private fun createNativeNfcIcon(
        apkPath: String,
        iconBaseClass: Class<*>,
        classLoader: ClassLoader
    ): Any? {
        val resId = nfcDrawableResId
        if (resId == 0) return null
        val ctor = drawableIconCtorCache.getOrPut(iconBaseClass) {
            findDrawableIconConstructor(apkPath, iconBaseClass, classLoader) ?: return null
        }
        return runCatching { ctor.newInstance(resId) }.getOrNull()
    }

    private fun findDrawableIconConstructor(
        apkPath: String,
        iconBaseClass: Class<*>,
        classLoader: ClassLoader
    ): Constructor<*>? {
        return runCatching {
            DexKitBridge.create(apkPath).use { bridge ->
                val subs = bridge.findClass {
                    matcher {
                        superClass(iconBaseClass.name)
                        fields {
                            count(1)
                            add { type("int") }
                        }
                    }
                }
                for (cData in subs) {
                    val cls = runCatching { cData.getInstance(classLoader) }.getOrNull() ?: continue
                    val ctor = runCatching {
                        cls.getDeclaredConstructor(Int::class.javaPrimitiveType).apply { isAccessible = true }
                    }.getOrNull()
                    if (ctor != null) {
                        XposedBridge.log("PixelNfcWalletHook: Found DrawableRes Icon wrapper ${cls.name}")
                        return@use ctor
                    }
                }
                null
            }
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

    private fun loadSyncedCards(): Pair<List<NfcCard>, String?> {
        runCatching { prefs.reload() }
        val json = runCatching { prefs.getString(KEY_CARDS_JSON, "") }.getOrDefault("").orEmpty()
        val activeId = runCatching { prefs.getString(KEY_ACTIVE_CARD_ID, "") }.getOrDefault("").orEmpty()
            .ifBlank { null }
        val cards = runCatching { NfcCard.listFromJson(json) }.getOrDefault(emptyList())
        return cards to activeId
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

    private fun launchAction(
        context: Context,
        action: String,
        noAnim: Boolean,
        targetCardId: String? = null
    ) {
        runCatching {
            val className = if (action == ACTION_WALLET_ADD_CARD) CLASS_WALLET_ADD_CARD else CLASS_QUICK_SWITCH
            val intent = Intent(action).apply {
                setClassName(MODULE_PACKAGE, className)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (noAnim) addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
                if (!targetCardId.isNullOrBlank()) {
                    putExtra(QuickSwitchActivity.EXTRA_TARGET_CARD_ID, targetCardId)
                }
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
            if (subtreeContainsKeyword(provider, node, listOf(INJECTED_ADD_SUBTITLE, "● 模擬中"), 0)) {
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
