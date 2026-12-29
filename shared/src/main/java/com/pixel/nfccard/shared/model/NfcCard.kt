package com.pixel.nfccard.shared.model

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class NfcCard(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    /** Normalized uppercase colon-separated hex string, e.g. "67:BC:AB:E9" */
    val uid: String,
    /** Palette index 0..5 for expressive card theming */
    val colorIndex: Int = 0,
    /** Icon key: "home", "work", "apartment", "key", "gym", "badge" */
    val iconKey: String = "key",
    val updatedAt: Long = System.currentTimeMillis()
) {
    val uidBytes: ByteArray
        get() = parseUidBytes(uid)

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("uid", uid)
        put("colorIndex", colorIndex)
        put("iconKey", iconKey)
        put("updatedAt", updatedAt)
    }

    companion object {
        fun fromJson(obj: JSONObject): NfcCard = NfcCard(
            id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
            name = obj.optString("name", "門禁卡"),
            uid = normalizeUid(obj.optString("uid", "")) ?: "00:00:00:00",
            colorIndex = obj.optInt("colorIndex", 0).coerceIn(0, 5),
            iconKey = obj.optString("iconKey", "key"),
            updatedAt = obj.optLong("updatedAt", System.currentTimeMillis())
        )

        fun listToJson(cards: List<NfcCard>): String {
            val arr = JSONArray()
            cards.forEach { arr.put(it.toJson()) }
            return arr.toString()
        }

        fun listFromJson(raw: String): List<NfcCard> {
            if (raw.isBlank()) return emptyList()
            val arr = JSONArray(raw)
            return buildList {
                for (i in 0 until arr.length()) {
                    add(fromJson(arr.getJSONObject(i)))
                }
            }
        }

        /**
         * Formats raw tag UID bytes. By default takes the first 4 bytes (standard MIFARE / access UID)
         * when [takeFirstFourBytes] is true, e.g. [0x67, 0xBC, 0xAB, 0xE9] -> "67:BC:AB:E9".
         */
        fun formatBytes(bytes: ByteArray, takeFirstFourBytes: Boolean = true): String {
            val slice = if (takeFirstFourBytes && bytes.size > 4) bytes.copyOfRange(0, 4) else bytes
            return slice.joinToString(":") { "%02X".format(it.toInt() and 0xFF) }
        }

        /**
         * Normalizes user-entered hex (with or without colons/spaces/dashes) into "AA:BB:CC:DD".
         * Accepts 4-byte (8 hex chars) or 7-byte (14 hex chars) UIDs.
         */
        fun normalizeUid(input: String): String? {
            val cleaned = input.uppercase().replace(Regex("[^0-9A-F]"), "")
            if (cleaned.length != 8 && cleaned.length != 14) return null
            return cleaned.chunked(2).joinToString(":")
        }

        fun parseUidBytes(uid: String): ByteArray {
            val cleaned = uid.uppercase().replace(Regex("[^0-9A-F]"), "")
            require(cleaned.length == 8 || cleaned.length == 14) {
                "UID must be 4 or 7 bytes, got: $uid"
            }
            return ByteArray(cleaned.length / 2) { i ->
                cleaned.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }
    }
}
