package com.pixel.nfccard.shared.sync

import android.content.Context
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import com.pixel.nfccard.shared.model.NfcCard
import kotlinx.coroutines.tasks.await

/**
 * Shared Wearable Data Layer contract between :mobile (Pixel 11 Pro XL) and :wear (Pixel Watch 3).
 * Both apps share applicationId = "com.pixel.nfccard" so DataClient & MessageClient sync natively.
 */
object WearSyncContract {
    const val PATH_CARDS_SYNC = "/nfccard/cards"
    const val PATH_REQUEST_SYNC = "/nfccard/request_sync"
    const val KEY_CARDS_JSON = "cards_json"
    const val KEY_TIMESTAMP = "timestamp"

    suspend fun pushCardsToWear(context: Context, cards: List<NfcCard>): Result<Unit> = runCatching {
        val request = PutDataMapRequest.create(PATH_CARDS_SYNC).apply {
            dataMap.putString(KEY_CARDS_JSON, NfcCard.listToJson(cards))
            dataMap.putLong(KEY_TIMESTAMP, System.currentTimeMillis())
        }.asPutDataRequest().setUrgent()

        Wearable.getDataClient(context.applicationContext).putDataItem(request).await()
    }

    suspend fun fetchSyncedCards(context: Context): Result<List<NfcCard>> = runCatching {
        val buffer = Wearable.getDataClient(context.applicationContext).dataItems.await()
        try {
            val item = buffer.firstOrNull { it.uri.path == PATH_CARDS_SYNC } ?: return@runCatching emptyList()
            val json = DataMapItem.fromDataItem(item).dataMap.getString(KEY_CARDS_JSON).orEmpty()
            NfcCard.listFromJson(json)
        } finally {
            buffer.release()
        }
    }

    suspend fun requestSyncFromPhone(context: Context): Result<Int> = runCatching {
        val nodes = Wearable.getNodeClient(context.applicationContext).connectedNodes.await()
        val msgClient = Wearable.getMessageClient(context.applicationContext)
        for (node in nodes) {
            msgClient.sendMessage(node.id, PATH_REQUEST_SYNC, ByteArray(0)).await()
        }
        nodes.size
    }

    suspend fun getConnectedNodeNames(context: Context): List<String> = runCatching {
        Wearable.getNodeClient(context.applicationContext).connectedNodes.await().map { it.displayName }
    }.getOrDefault(emptyList())
}
