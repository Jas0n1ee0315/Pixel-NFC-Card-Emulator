package com.pixel.nfccard.xposed

import android.content.Context
import android.content.SharedPreferences
import com.pixel.nfccard.shared.model.NfcCard

/**
 * Mirrors the user's saved NFC access cards and active card ID into LSPosed's
 * world-readable SharedPreferences (`wallet_hook_prefs`) so WalletPassHook inside
 * Google Wallet can read and natively render every card on the Wallet home screen.
 */
object WalletHookPrefsSync {

    fun openPrefs(context: Context): SharedPreferences {
        return try {
            @Suppress("DEPRECATION")
            context.applicationContext.getSharedPreferences(
                WalletPassHook.PREF_FILE,
                Context.MODE_WORLD_READABLE
            )
        } catch (_: SecurityException) {
            context.applicationContext.getSharedPreferences(
                WalletPassHook.PREF_FILE,
                Context.MODE_PRIVATE
            )
        }
    }

    fun sync(context: Context, cards: List<NfcCard>, activeCardId: String?) {
        runCatching {
            openPrefs(context).edit()
                .putString(WalletPassHook.KEY_CARDS_JSON, NfcCard.listToJson(cards))
                .putString(WalletPassHook.KEY_ACTIVE_CARD_ID, activeCardId.orEmpty())
                .apply()
        }
    }
}
