package com.pixel.nfccard.shared.storage

import android.content.Context
import android.content.SharedPreferences
import com.pixel.nfccard.shared.model.NfcCard
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class CardRepository(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _cards = MutableStateFlow(loadCards())
    val cards: StateFlow<List<NfcCard>> = _cards.asStateFlow()

    private val _activeCardId = MutableStateFlow(prefs.getString(KEY_ACTIVE_CARD_ID, null))
    val activeCardId: StateFlow<String?> = _activeCardId.asStateFlow()

    private fun loadCards(): List<NfcCard> {
        val raw = prefs.getString(KEY_CARDS_JSON, null) ?: return emptyList()
        return runCatching { NfcCard.listFromJson(raw) }.getOrDefault(emptyList())
    }

    private fun persist(list: List<NfcCard>) {
        prefs.edit().putString(KEY_CARDS_JSON, NfcCard.listToJson(list)).apply()
        _cards.value = list
    }

    fun addOrUpdate(card: NfcCard): List<NfcCard> {
        val current = _cards.value.toMutableList()
        val idx = current.indexOfFirst { it.id == card.id }
        if (idx >= 0) {
            current[idx] = card.copy(updatedAt = System.currentTimeMillis())
        } else {
            current.add(0, card.copy(updatedAt = System.currentTimeMillis()))
        }
        persist(current)
        return current
    }

    fun delete(cardId: String): List<NfcCard> {
        val updated = _cards.value.filterNot { it.id == cardId }
        if (_activeCardId.value == cardId) {
            setActiveCardId(null)
        }
        persist(updated)
        return updated
    }

    fun replaceAll(cards: List<NfcCard>) {
        persist(cards)
        val active = _activeCardId.value
        if (active != null && cards.none { it.id == active }) {
            setActiveCardId(null)
        }
    }

    fun setActiveCardId(cardId: String?) {
        prefs.edit().putString(KEY_ACTIVE_CARD_ID, cardId).apply()
        _activeCardId.value = cardId
    }

    fun reload() {
        _cards.value = loadCards()
        _activeCardId.value = prefs.getString(KEY_ACTIVE_CARD_ID, null)
    }

    companion object {
        private const val PREFS_NAME = "pixel_nfc_cards_store"
        private const val KEY_CARDS_JSON = "cards_json"
        private const val KEY_ACTIVE_CARD_ID = "active_card_id"
    }
}
