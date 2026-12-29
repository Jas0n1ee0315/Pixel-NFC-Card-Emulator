package com.pixel.nfccard.wear.sync

import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.WearableListenerService
import com.pixel.nfccard.shared.model.NfcCard
import com.pixel.nfccard.shared.storage.CardRepository
import com.pixel.nfccard.shared.sync.WearSyncContract

/**
 * Receives synced access-card lists pushed from Pixel 11 Pro XL in the background.
 */
class WearSyncListenerService : WearableListenerService() {

    override fun onDataChanged(dataEvents: DataEventBuffer) {
        super.onDataChanged(dataEvents)
        for (event in dataEvents) {
            if (event.type == DataEvent.TYPE_CHANGED &&
                event.dataItem.uri.path == WearSyncContract.PATH_CARDS_SYNC
            ) {
                val json = DataMapItem.fromDataItem(event.dataItem)
                    .dataMap
                    .getString(WearSyncContract.KEY_CARDS_JSON)
                    .orEmpty()
                val cards = runCatching { NfcCard.listFromJson(json) }.getOrNull() ?: continue
                CardRepository(applicationContext).replaceAll(cards)
            }
        }
    }
}
