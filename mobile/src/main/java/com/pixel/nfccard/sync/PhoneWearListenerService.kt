package com.pixel.nfccard.sync

import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import com.pixel.nfccard.shared.storage.CardRepository
import com.pixel.nfccard.shared.sync.WearSyncContract
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Responds to sync requests from Pixel Watch 3 by pushing the phone's current card deck.
 */
class PhoneWearListenerService : WearableListenerService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onMessageReceived(messageEvent: MessageEvent) {
        super.onMessageReceived(messageEvent)
        if (messageEvent.path == WearSyncContract.PATH_REQUEST_SYNC) {
            scope.launch {
                val repo = CardRepository(applicationContext)
                WearSyncContract.pushCardsToWear(applicationContext, repo.cards.value)
            }
        }
    }
}
