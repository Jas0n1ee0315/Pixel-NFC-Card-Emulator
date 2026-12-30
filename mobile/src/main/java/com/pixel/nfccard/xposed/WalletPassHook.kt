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
    @Volatile
    private var iconInCircleCtorCache: Constructor<*>? = null
    @Volatile
    private var resIdIconCtorCache: Constructor<*>? = null
    @Volatile
    private var colorIntCtorCache: Constructor<*>? = null
    @Volatile
    private var favoriteWidgetDelegateRef: WeakReference<Any>? = null
    @Volatile
    private var gridStateClassCache: Class<*>? = null
    @Volatile
    private var gridStateListFieldCache: Field? = null
    @Volatile
    private var gridStateCopyMethodCache: Method? = null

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
                    refreshHomeFavoritesGrid()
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
                // Pre-resolve native Google Wallet icon & color wrappers (version-proof via toString markers)
                iconInCircleCtorCache = bridge.findClass {
                    matcher { usingStrings("IconInCircle(icon=") }
                }.firstOrNull()?.let { runCatching { it.getInstance(cl) }.getOrNull() }
                    ?.declaredConstructors
                    ?.firstOrNull {
                        (it.parameterCount == 6 || it.parameterCount == 7) &&
                            it.parameterTypes[3] == Boolean::class.javaPrimitiveType
                    }
                    ?.apply { isAccessible = true }

                val imageBaseName = iconInCircleCtorCache?.parameterTypes?.getOrNull(0)?.name
                resIdIconCtorCache = bridge.findClass {
                    matcher {
                        usingStrings("ResId(resId=")
                        if (imageBaseName != null) superClass(imageBaseName)
                    }
                }.firstOrNull()?.let { runCatching { it.getInstance(cl) }.getOrNull() }
                    ?.declaredConstructors
                    ?.firstOrNull { it.parameterCount == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType }
                    ?.apply { isAccessible = true }

                colorIntCtorCache = bridge.findClass {
                    matcher { usingStrings("ColorInt(colorInt=") }
                }.firstOrNull()?.let { runCatching { it.getInstance(cl) }.getOrNull() }
                    ?.declaredConstructors
                    ?.firstOrNull { it.parameterCount == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType }
                    ?.apply { isAccessible = true }

                XposedBridge.log(
                    "PixelNfcWalletHook: Icon wrappers resId=${resIdIconCtorCache?.declaringClass?.name}, " +
                        "color=${colorIntCtorCache?.declaringClass?.name}, " +
                        "iconInCircle=${iconInCircleCtorCache?.declaringClass?.name}(${iconInCircleCtorCache?.parameterCount} args)"
                )

                installAddToWalletHook(app, bridge, cl, apkPath, stringTextCtorCache)
                installHomeFavoritesGridHook(bridge, cl, apkPath, stringTextCtorCache)
                installHomePassTilesHook(app, bridge, cl, apkPath, stringTextCtorCache)
            }
        }.onFailure {
            XposedBridge.log("PixelNfcWalletHook: DexKit setup failed: ${it.message}")
            XposedBridge.log(it)
        }
    }

    /**
     * Hooks Google Wallet's Home Screen 2-column Favorites Staggered Grid (`FavoritesGridState`),
     * discovered dynamically via its Kotlin `toString()` markers:
     *   - `FavoritesGridState(favorites=` (e.g. `Lvgw;`)
     *   - `FavoriteTileItem(identifier=`  (e.g. `Lvep;`)
     *   - `Default(leadingElement=`       (e.g. `Lbfux;`)
     *   - `ColorInt(colorInt=`            (e.g. `Lbbnd;`)
     *
     * Constructs a 100% native `Default` favorite tile with Google Wallet's built-in contactless
     * NFC icon (`gs_contactless_vd_theme_24`), Material 3 tile color, card name/UID, and an
     * `onClick` callback launching `QuickSwitchActivity` — zero borrowed loyalty logos or callbacks!
     */
    private fun installHomeFavoritesGridHook(
        bridge: DexKitBridge,
        cl: ClassLoader,
        apkPath: String,
        stringTextCtorCache: MutableMap<Class<*>, Constructor<*>>
    ) {
        val gridStateClass = bridge.findClass {
            matcher { usingStrings("FavoritesGridState(favorites=") }
        }.firstOrNull()?.let { runCatching { it.getInstance(cl) }.getOrNull() }

        val tileItemClass = bridge.findClass {
            matcher { usingStrings("FavoriteTileItem(identifier=") }
        }.firstOrNull()?.let { runCatching { it.getInstance(cl) }.getOrNull() }

        val defaultTileClass = bridge.findClass {
            matcher { usingStrings("Default(leadingElement=") }
        }.firstOrNull()?.let { runCatching { it.getInstance(cl) }.getOrNull() }

        val colorIntClass = bridge.findClass {
            matcher { usingStrings("ColorInt(colorInt=") }
        }.firstOrNull()?.let { runCatching { it.getInstance(cl) }.getOrNull() }

        if (gridStateClass == null || tileItemClass == null || defaultTileClass == null || colorIntClass == null) {
            XposedBridge.log(
                "PixelNfcWalletHook: Could not locate Home FavoritesGrid classes: " +
                    "grid=${gridStateClass?.name}, item=${tileItemClass?.name}, default=${defaultTileClass?.name}, color=${colorIntClass?.name}"
            )
            return
        }

        val gridCtor = gridStateClass.declaredConstructors.maxByOrNull { it.parameterCount } ?: return
        val favoritesListField = gridStateClass.declaredFields
            .firstOrNull { List::class.java.isAssignableFrom(it.type) && !Modifier.isStatic(it.modifiers) }
            ?.apply { isAccessible = true } ?: return
        val isLoadingField = gridStateClass.declaredFields
            .firstOrNull { it.type == Boolean::class.javaPrimitiveType && !Modifier.isStatic(it.modifiers) }
            ?.apply { isAccessible = true }

        gridStateClassCache = gridStateClass
        gridStateListFieldCache = favoritesListField
        gridStateCopyMethodCache = gridStateClass.declaredMethods.firstOrNull { m ->
            Modifier.isStatic(m.modifiers) &&
                m.returnType == gridStateClass &&
                m.parameterCount == 2 &&
                m.parameterTypes[0] == gridStateClass &&
                List::class.java.isAssignableFrom(m.parameterTypes[1])
        }?.apply { isAccessible = true }

        // Hook FavoriteWidgetDelegate (`vij`) constructor to hold a weak ref for instant reactive refresh onResume
        val delegateClass = bridge.findClass {
            matcher { usingStrings("com/google/android/apps/wallet/home/favoritewidget/FavoriteWidgetDelegate") }
        }.mapNotNull { runCatching { it.getInstance(cl) }.getOrNull() }
            .firstOrNull { cls -> cls.declaredConstructors.any { it.parameterCount >= 5 } }
        if (delegateClass != null) {
            delegateClass.declaredConstructors.maxByOrNull { it.parameterCount }?.let { ctor ->
                XposedBridge.hookMethod(
                    ctor,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            param.thisObject?.let { favoriteWidgetDelegateRef = WeakReference(it) }
                        }
                    }
                )
                XposedBridge.log("PixelNfcWalletHook: Hooked FavoriteWidgetDelegate ${delegateClass.name} for live refresh")
            }
        }

        val tileItemCtor = tileItemClass.declaredConstructors
            .firstOrNull { it.parameterCount == 2 }
            ?.apply { isAccessible = true } ?: return
        val identifierClass = tileItemCtor.parameterTypes[0]
        val identifierZeroCtor = runCatching {
            identifierClass.getDeclaredConstructor().apply { isAccessible = true }
        }.getOrNull()

        // Default tile primary constructor (10 args):
        // (bfpf leadingElement, bbov title, bbov subtitle, Integer sourceAmount, bgfk button,
        //  bfsf entranceAnimationSpec, bbnh backgroundColor, int notificationLevel, bxjv onClick, blda veMetadata)
        val defaultTileCtor = defaultTileClass.declaredConstructors
            .filter { it.parameterCount == 10 && !it.isSynthetic }
            .firstOrNull { c ->
                c.parameterTypes[3] == java.lang.Integer::class.java &&
                    c.parameterTypes[7] == Int::class.javaPrimitiveType &&
                    c.parameterTypes[8].isInterface
            }?.apply { isAccessible = true }
            ?: defaultTileClass.declaredConstructors.maxByOrNull { it.parameterCount }?.apply { isAccessible = true }
            ?: return

        val colorIntCtor = colorIntClass.declaredConstructors
            .firstOrNull { it.parameterCount == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType }
            ?.apply { isAccessible = true } ?: return

        val pTypes = defaultTileCtor.parameterTypes
        val iconBaseClass = pTypes[0]
        val textBaseClass = pTypes[1]
        val onClickInterface = pTypes[8]
        val veMetadataClass = pTypes[9]
        val veMetadataDefault = veMetadataClass.declaredFields
            .firstOrNull { Modifier.isStatic(it.modifiers) && veMetadataClass.isAssignableFrom(it.type) }
            ?.apply { isAccessible = true }
            ?.get(null)

        XposedBridge.log(
            "PixelNfcWalletHook: Hooked Home FavoritesGridState ${gridStateClass.name}.<init>(${gridCtor.parameterCount} args) " +
                "[item=${tileItemClass.name}, tile=${defaultTileClass.name}, color=${colorIntClass.name}]"
        )

        XposedBridge.hookMethod(
            gridCtor,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (!isHookEnabled()) return
                    val stateObj = param.thisObject ?: return
                    val origList = (favoritesListField.get(stateObj) as? List<*>) ?: return
                    val isLoading = runCatching { isLoadingField?.getBoolean(stateObj) ?: false }.getOrDefault(false)
                    if (isLoading && origList.isEmpty()) return

                    if (origList.any { extractInjectedFavoriteKey(it) != null }) return

                    val (cards, activeCardId) = loadSyncedCards()
                    if (cards.isEmpty()) return

                    val stringTextCtor = stringTextCtorCache.getOrPut(textBaseClass) {
                        findStringTextConstructor(apkPath, textBaseClass, cl) ?: return
                    }

                    // Show only ONE tile on the Home Screen representing the currently emulated card
                    // (or "未模擬" if emulation is currently stopped, so the user can still tap to switch).
                    val activeCard = cards.firstOrNull { it.id == activeCardId }
                    val isActive = activeCard != null
                    val injectedTile = runCatching {
                        val uniqueKey = "${INJECTED_HOME_KEY_PREFIX}active_${activeCard?.id ?: "none"}"

                        // Build unique ProtobufLite FavoriteIdentifier (bdqi)
                        val idObj = identifierZeroCtor?.newInstance() ?: allocateBlank(identifierClass)
                        val idFields = identifierClass.declaredFields
                            .filterNot { Modifier.isStatic(it.modifiers) }
                            .onEach { it.isAccessible = true }
                        val intFields = idFields.filter { it.type == Int::class.javaPrimitiveType }
                        val objField = idFields.firstOrNull { it.type == Any::class.java }
                        if (intFields.isNotEmpty()) intFields[0].setInt(idObj, 2)
                        objField?.set(idObj, uniqueKey)
                        if (intFields.size >= 2) intFields[1].setInt(idObj, 1)

                        val titleObj = stringTextCtor.newInstance("門禁卡")
                        val subtitleObj = stringTextCtor.newInstance(activeCard?.name ?: "未模擬")

                        val bgColorObj = colorIntCtor.newInstance(0xFFFFFFFF.toInt())
                        val iconTintArgb = if (isActive) 0xFF00695C.toInt() else 0xFF1A73E8.toInt()
                        val circleBgArgb = if (isActive) 0xFFE0F2F1.toInt() else 0xFFE8F0FE.toInt()
                        val nfcIcon = createNativeNfcIcon(
                            apkPath = apkPath,
                            iconBaseClass = iconBaseClass,
                            classLoader = cl,
                            iconTintArgb = iconTintArgb,
                            circleBgArgb = circleBgArgb
                        ) ?: return@runCatching null

                        val onClickProxy = Proxy.newProxyInstance(cl, arrayOf(onClickInterface)) { _, _, _ ->
                            val ctx = topActivityRef?.get() ?: appContext
                            if (ctx != null) {
                                launchAction(ctx, ACTION_QUICK_SWITCH, noAnim = true)
                            }
                            null
                        }

                        val tileState = defaultTileCtor.newInstance(
                            nfcIcon,           // leadingElement (bfpf)
                            titleObj,          // title (bbov)
                            subtitleObj,       // subtitle (bbov)
                            null,              // sourceAmount (Integer)
                            null,              // button (bgfk)
                            null,              // entranceAnimationSpec (bfsf)
                            bgColorObj,        // backgroundColor (bbnh -> bbnd ColorInt)
                            1,                 // notificationLevel (int: 1 = normal)
                            onClickProxy,      // onClick (bxjv)
                            veMetadataDefault  // veMetadata (blda.a)
                        )

                        tileItemCtor.newInstance(idObj, tileState)
                    }.onFailure {
                        XposedBridge.log("PixelNfcWalletHook: Failed building active FavoriteTileItem: ${it.message}")
                    }.getOrNull() ?: return

                    val merged = ArrayList<Any?>(origList.size + 1)
                    merged.add(injectedTile)
                    merged.addAll(origList)
                    favoritesListField.set(stateObj, merged)
                    XposedBridge.log(
                        "PixelNfcWalletHook: Injected active Home card tile (${activeCard?.name ?: "未模擬"}) into FavoritesGridState (total=${merged.size})"
                    )
                }
            }
        )
    }

    private fun refreshHomeFavoritesGrid() {
        val delegate = favoriteWidgetDelegateRef?.get() ?: return
        val gridStateClass = gridStateClassCache ?: return
        val listField = gridStateListFieldCache ?: return
        val copyMethod = gridStateCopyMethodCache ?: return

        runCatching {
            val (cards, activeCardId) = loadSyncedCards()
            val expectedKey = if (cards.isEmpty()) null else {
                val activeCard = cards.firstOrNull { it.id == activeCardId }
                "${INJECTED_HOME_KEY_PREFIX}active_${activeCard?.id ?: "none"}"
            }

            for (f in delegate.javaClass.declaredFields) {
                if (Modifier.isStatic(f.modifiers)) continue
                f.isAccessible = true
                val flow = f.get(delegate) ?: continue
                // Find the MutableStateFlow field (`bybz`) whose 0-arg getValue() holds a wrapper containing `vgw`
                val getValMethod = flow.javaClass.methods.firstOrNull { m ->
                    m.parameterCount == 0 && m.returnType == Any::class.java &&
                        m.name != "toString" && m.name != "hashCode" && m.name != "clone"
                } ?: continue
                val casMethod = flow.javaClass.methods.firstOrNull { m ->
                    m.parameterCount == 2 &&
                        m.parameterTypes[0] == Any::class.java &&
                        m.parameterTypes[1] == Any::class.java &&
                        m.returnType == Boolean::class.javaPrimitiveType
                } ?: continue

                val curWrapper = runCatching { getValMethod.invoke(flow) }.getOrNull() ?: continue
                val innerField = curWrapper.javaClass.declaredFields
                    .firstOrNull { !Modifier.isStatic(it.modifiers) }
                    ?.apply { isAccessible = true } ?: continue
                val curGridState = innerField.get(curWrapper) ?: continue
                if (!gridStateClass.isInstance(curGridState)) continue

                val curList = (listField.get(curGridState) as? List<*>) ?: continue
                val curInjectedKey = curList.firstNotNullOfOrNull { extractInjectedFavoriteKey(it) }
                // Skip if the active card key already matches what's rendered!
                if (curInjectedKey == expectedKey) {
                    return
                }

                // Strip previous injected tile(s); calling `vgw.a(curGridState, cleanedList)` constructs a new
                // `FavoritesGridState`, which automatically triggers our `<init>` hook to prepend the updated active card!
                val cleanedList = curList.filter { extractInjectedFavoriteKey(it) == null }
                val newGridState = copyMethod.invoke(null, curGridState, cleanedList) ?: return
                val wrapperCtor = curWrapper.javaClass.declaredConstructors
                    .firstOrNull { it.parameterCount == 1 }
                    ?.apply { isAccessible = true } ?: return
                val newWrapper = wrapperCtor.newInstance(newGridState)
                val updated = casMethod.invoke(flow, curWrapper, newWrapper) as? Boolean ?: false
                XposedBridge.log("PixelNfcWalletHook: Live-refreshed Home FavoritesGridState (updated=$updated, key=$expectedKey)")
                return
            }
        }.onFailure {
            XposedBridge.log("PixelNfcWalletHook: refreshHomeFavoritesGrid failed: ${it.message}")
        }
    }

    /**
     * Reads `FavoriteTileItem.identifier.c` (`bdqi`'s oneof `Object` field) directly instead of
     * relying on ProtobufLite's `toString()` (which omits field values in R8 builds).
     */
    private fun extractInjectedFavoriteKey(tileItem: Any?): String? {
        if (tileItem == null) return null
        return runCatching {
            val idField = tileItem.javaClass.declaredFields
                .firstOrNull { !Modifier.isStatic(it.modifiers) }
                ?.apply { isAccessible = true } ?: return null
            val idObj = idField.get(tileItem) ?: return null
            val objField = idObj.javaClass.declaredFields
                .firstOrNull { !Modifier.isStatic(it.modifiers) && it.type == Any::class.java }
                ?.apply { isAccessible = true } ?: return null
            val value = objField.get(idObj) as? String ?: return null
            value.takeIf { it.startsWith(INJECTED_HOME_KEY_PREFIX) }
        }.getOrNull()
    }

    private fun allocateBlank(clazz: Class<*>): Any {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafeField = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null)
        val alloc = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return alloc.invoke(unsafe, clazz)!!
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
     * Instantiates Google Wallet's native contactless NFC vector icon (`gs_contactless_vd_theme_24`):
     * - For `bfpf` leading elements (Home 2-column grid & All-Passes list): constructs
     *   `IconInCircle(ResId(nfcResId), ColorInt(iconTintArgb), ColorInt(WHITE), false, 1, 0)`
     * - For `bbnz` image icons (Add-to-Wallet list): constructs `ResId(nfcResId)` directly.
     */
    private fun createNativeNfcIcon(
        apkPath: String,
        iconBaseClass: Class<*>,
        classLoader: ClassLoader,
        iconTintArgb: Int = 0xFF1A73E8.toInt(),
        circleBgArgb: Int = 0xFFE8F0FE.toInt()
    ): Any? {
        val resId = nfcDrawableResId
        if (resId == 0) return null

        val resIdCtor = resIdIconCtorCache
        val colorCtor = colorIntCtorCache
        val circleCtor = iconInCircleCtorCache

        // 1. Direct ResId (bbnw extends bbnz)
        if (resIdCtor != null && iconBaseClass.isAssignableFrom(resIdCtor.declaringClass)) {
            return runCatching { resIdCtor.newInstance(resId) }.getOrNull()
        }

        // 2. IconInCircle (bfpb extends bfpf) — soft Material circle with crisp NFC contactless waves!
        if (circleCtor != null && resIdCtor != null && colorCtor != null &&
            iconBaseClass.isAssignableFrom(circleCtor.declaringClass)
        ) {
            return runCatching {
                val resIcon = resIdCtor.newInstance(resId)
                val tint = colorCtor.newInstance(iconTintArgb)
                val circleBg = colorCtor.newInstance(circleBgArgb)
                if (circleCtor.parameterCount == 7) {
                    circleCtor.newInstance(resIcon, tint, circleBg, false, 1, 0, null)
                } else {
                    circleCtor.newInstance(resIcon, tint, circleBg, false, 1, 0)
                }
            }.onFailure {
                XposedBridge.log("PixelNfcWalletHook: IconInCircle ctor failed: ${it.message}")
            }.getOrNull()
        }

        // 3. Fallback: 1-int constructor matching `ResId(resId=`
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
