package com.pixel.nfccard.wear.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.google.android.gms.wearable.DataClient
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.Wearable
import com.pixel.nfccard.shared.model.NfcCard
import com.pixel.nfccard.shared.root.EmulationResult
import com.pixel.nfccard.shared.root.EmulationStatus
import com.pixel.nfccard.shared.root.NfcEmulationEngine
import com.pixel.nfccard.shared.storage.CardRepository
import com.pixel.nfccard.shared.sync.WearSyncContract
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class WearUiState(
    val cards: List<NfcCard> = emptyList(),
    val activeCardId: String? = null,
    val status: EmulationStatus? = null,
    val isBusy: Boolean = false,
    val bannerMessage: String? = null
)

class WearViewModel(application: Application) : AndroidViewModel(application),
    DataClient.OnDataChangedListener {

    private val repo = CardRepository(application)
    private val dataClient = Wearable.getDataClient(application)

    private val _uiState = MutableStateFlow(
        WearUiState(
            cards = repo.cards.value,
            activeCardId = repo.activeCardId.value
        )
    )
    val uiState: StateFlow<WearUiState> = _uiState.asStateFlow()

    init {
        dataClient.addListener(this)
        viewModelScope.launch {
            repo.cards.collect { list ->
                _uiState.value = _uiState.value.copy(cards = list)
            }
        }
        viewModelScope.launch {
            repo.activeCardId.collect { id ->
                _uiState.value = _uiState.value.copy(activeCardId = id)
            }
        }
        refreshStatus()
        syncFromPhone()
    }

    override fun onCleared() {
        dataClient.removeListener(this)
        super.onCleared()
    }

    override fun onDataChanged(dataEvents: DataEventBuffer) {
        for (event in dataEvents) {
            if (event.type == DataEvent.TYPE_CHANGED &&
                event.dataItem.uri.path == WearSyncContract.PATH_CARDS_SYNC
            ) {
                val json = DataMapItem.fromDataItem(event.dataItem)
                    .dataMap
                    .getString(WearSyncContract.KEY_CARDS_JSON)
                    .orEmpty()
                val cards = runCatching { NfcCard.listFromJson(json) }.getOrNull() ?: continue
                repo.replaceAll(cards)
                _uiState.value = _uiState.value.copy(bannerMessage = "已同步 ${cards.size} 張卡片")
            }
        }
    }

    fun refreshStatus() {
        viewModelScope.launch {
            val status = NfcEmulationEngine.inspectStatus()
            val matched = status.activeUid?.let { uid ->
                repo.cards.value.firstOrNull { it.uid.equals(uid, ignoreCase = true) }
            }
            if (status.isBindMounted && matched != null) {
                repo.setActiveCardId(matched.id)
            } else if (!status.isBindMounted) {
                repo.setActiveCardId(null)
            }
            _uiState.value = _uiState.value.copy(status = status)
        }
    }

    fun syncFromPhone() {
        viewModelScope.launch {
            val cached = WearSyncContract.fetchSyncedCards(getApplication()).getOrNull()
            if (!cached.isNullOrEmpty()) {
                repo.replaceAll(cached)
            }
            val res = WearSyncContract.requestSyncFromPhone(getApplication())
            val msg = if (res.isSuccess && (res.getOrDefault(0) > 0)) {
                "已向手機請求最新卡片"
            } else if (!cached.isNullOrEmpty()) {
                "已載入 ${cached.size} 張同步卡片"
            } else {
                "尚未連上手機，請在手機端開啟 App"
            }
            _uiState.value = _uiState.value.copy(bannerMessage = msg)
        }
    }

    fun toggleCard(card: NfcCard) {
        if (_uiState.value.isBusy) return
        val isActive = _uiState.value.activeCardId == card.id && _uiState.value.status?.isBindMounted == true
        if (isActive) {
            stopEmulation()
        } else {
            activateCard(card)
        }
    }

    private fun activateCard(card: NfcCard) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isBusy = true, bannerMessage = "切換中：${card.name}…")
            when (val res = NfcEmulationEngine.activateCard(card)) {
                is EmulationResult.Success -> {
                    repo.setActiveCardId(card.id)
                    _uiState.value = _uiState.value.copy(
                        isBusy = false,
                        status = res.status,
                        bannerMessage = "模擬中：${card.name}"
                    )
                }
                is EmulationResult.Failure -> {
                    _uiState.value = _uiState.value.copy(isBusy = false, bannerMessage = res.reason)
                }
            }
        }
    }

    fun stopEmulation() {
        if (_uiState.value.isBusy) return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isBusy = true, bannerMessage = "正在還原原廠 NFC…")
            when (val res = NfcEmulationEngine.restoreOriginal()) {
                is EmulationResult.Success -> {
                    repo.setActiveCardId(null)
                    _uiState.value = _uiState.value.copy(
                        isBusy = false,
                        status = res.status,
                        bannerMessage = "已停止模擬"
                    )
                }
                is EmulationResult.Failure -> {
                    _uiState.value = _uiState.value.copy(isBusy = false, bannerMessage = res.reason)
                }
            }
        }
    }
}
