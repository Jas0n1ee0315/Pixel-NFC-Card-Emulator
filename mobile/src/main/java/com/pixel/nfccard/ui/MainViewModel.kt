package com.pixel.nfccard.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.pixel.nfccard.shared.model.NfcCard
import com.pixel.nfccard.shared.root.EmulationResult
import com.pixel.nfccard.shared.root.EmulationStatus
import com.pixel.nfccard.shared.root.NfcEmulationEngine
import com.pixel.nfccard.shared.storage.CardRepository
import com.pixel.nfccard.shared.sync.WearSyncContract
import com.pixel.nfccard.xposed.WalletHookPrefsSync
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class MainUiState(
    val cards: List<NfcCard> = emptyList(),
    val activeCardId: String? = null,
    val status: EmulationStatus? = null,
    val isBusy: Boolean = false,
    val busyMessage: String = "",
    val connectedWatches: List<String> = emptyList(),
    val isSyncingWatch: Boolean = false,
    val lastScannedUid4: String? = null,
    val lastScannedFullUid: String? = null
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val repo = CardRepository(application)

    private val _uiState = MutableStateFlow(
        MainUiState(
            cards = repo.cards.value,
            activeCardId = repo.activeCardId.value
        )
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private val _snackbarEvents = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val snackbarEvents: SharedFlow<String> = _snackbarEvents.asSharedFlow()

    init {
        viewModelScope.launch {
            repo.cards.collect { list ->
                _uiState.value = _uiState.value.copy(cards = list)
                WalletHookPrefsSync.sync(getApplication(), list, repo.activeCardId.value)
            }
        }
        viewModelScope.launch {
            repo.activeCardId.collect { id ->
                _uiState.value = _uiState.value.copy(activeCardId = id)
                WalletHookPrefsSync.sync(getApplication(), repo.cards.value, id)
            }
        }
        refreshStatus()
        refreshWatchNodes()
    }

    fun refreshStatus() {
        viewModelScope.launch {
            val status = NfcEmulationEngine.inspectStatus()
            val matchedCard = status.activeUid?.let { uid ->
                repo.cards.value.firstOrNull { it.uid.equals(uid, ignoreCase = true) }
            }
            if (status.isBindMounted && matchedCard != null) {
                repo.setActiveCardId(matchedCard.id)
            } else if (!status.isBindMounted) {
                repo.setActiveCardId(null)
            }
            _uiState.value = _uiState.value.copy(status = status)
        }
    }

    fun refreshWatchNodes() {
        viewModelScope.launch {
            val nodes = WearSyncContract.getConnectedNodeNames(getApplication())
            _uiState.value = _uiState.value.copy(connectedWatches = nodes)
        }
    }

    fun onNfcTagScanned(rawBytes: ByteArray) {
        val uid4 = NfcCard.formatBytes(rawBytes, takeFirstFourBytes = true)
        val fullUid = NfcCard.formatBytes(rawBytes, takeFirstFourBytes = false)
        _uiState.value = _uiState.value.copy(
            lastScannedUid4 = uid4,
            lastScannedFullUid = fullUid
        )
    }

    fun clearLastScanned() {
        _uiState.value = _uiState.value.copy(
            lastScannedUid4 = null,
            lastScannedFullUid = null
        )
    }

    fun saveCard(card: NfcCard) {
        val updated = repo.addOrUpdate(card)
        syncCardsToWatch(updated, silent = true)
        _snackbarEvents.tryEmit("已儲存「${card.name}」並同步至手錶")
    }

    fun deleteCard(card: NfcCard) {
        viewModelScope.launch {
            val wasActive = _uiState.value.activeCardId == card.id
            val updated = repo.delete(card.id)
            if (wasActive) {
                stopEmulation()
            }
            syncCardsToWatch(updated, silent = true)
            _snackbarEvents.tryEmit("已刪除「${card.name}」")
        }
    }

    fun activateCard(card: NfcCard) {
        if (_uiState.value.isBusy) return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                isBusy = true,
                busyMessage = "正在透過 Bind Mount 套用「${card.name}」並重啟 NFC…"
            )
            when (val res = NfcEmulationEngine.activateCard(card)) {
                is EmulationResult.Success -> {
                    repo.setActiveCardId(card.id)
                    _uiState.value = _uiState.value.copy(
                        isBusy = false,
                        busyMessage = "",
                        status = res.status
                    )
                    _snackbarEvents.tryEmit(res.message)
                }
                is EmulationResult.Failure -> {
                    _uiState.value = _uiState.value.copy(isBusy = false, busyMessage = "")
                    _snackbarEvents.tryEmit(res.reason)
                }
            }
        }
    }

    fun stopEmulation() {
        if (_uiState.value.isBusy) return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                isBusy = true,
                busyMessage = "正在卸載 Bind Mount 並還原原廠 NFC 設定…"
            )
            when (val res = NfcEmulationEngine.restoreOriginal()) {
                is EmulationResult.Success -> {
                    repo.setActiveCardId(null)
                    _uiState.value = _uiState.value.copy(
                        isBusy = false,
                        busyMessage = "",
                        status = res.status
                    )
                    _snackbarEvents.tryEmit(res.message)
                }
                is EmulationResult.Failure -> {
                    _uiState.value = _uiState.value.copy(isBusy = false, busyMessage = "")
                    _snackbarEvents.tryEmit(res.reason)
                }
            }
        }
    }

    fun syncCardsToWatch(cards: List<NfcCard> = repo.cards.value, silent: Boolean = false) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isSyncingWatch = true)
            val result = WearSyncContract.pushCardsToWear(getApplication(), cards)
            val nodes = WearSyncContract.getConnectedNodeNames(getApplication())
            _uiState.value = _uiState.value.copy(
                isSyncingWatch = false,
                connectedWatches = nodes
            )
            if (!silent) {
                if (result.isSuccess) {
                    val target = if (nodes.isNotEmpty()) nodes.joinToString("、") else "待連線手錶"
                    _snackbarEvents.tryEmit("已同步 ${cards.size} 張門禁卡至 $target")
                } else {
                    _snackbarEvents.tryEmit("手錶同步失敗：${result.exceptionOrNull()?.message}")
                }
            }
        }
    }
}
