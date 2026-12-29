package com.pixel.nfccard.shared.nfc

import com.pixel.nfccard.shared.model.NfcCard

/**
 * Pure-Kotlin NFC controller configuration patcher designed for Google Pixel ST54 / ST21NFC
 * (`libnfc-hal-st.conf` / `libnfc-hal-st_p1.conf`) as well as generic AOSP NCI configs
 * (`NFA_DM_START_UP_CFG`).
 *
 * Key design invariant:
 * - Only injects Type-A LA_NFCID1 (TLV 0x33) into CORE_CONF_PROP (or NFA_DM_START_UP_CFG).
 * - NEVER alters DEFAULT_SYS_CODE_ROUTE, DEFAULT_NFCF_ROUTE, DEFAULT_OFFHOST_ROUTE,
 *   or OFFHOST_ROUTE_ESE, keeping Japanese FeliCa transit cards (Suica / PASMO / ICOCA) working
 *   simultaneously with access-card UID emulation.
 */
object St54ConfigPatcher {

    private const val NCI_PARAM_LA_NFCID1 = 0x33

    data class ConfigInspection(
        val hasCoreConfProp: Boolean,
        val hasStartupCfg: Boolean,
        val activeUid: String?,
        val defaultNfcfRoute: String?,
        val defaultSysCodeRoute: String?,
        val eseRoute: String?,
        val isFelicaRouteIntact: Boolean,
        val hasLegacyModuleOverrides: Boolean
    )

    private val coreConfRegex = Regex(
        """(?m)^(\s*(?:CORE_CONF_PROP|NXP_CORE_CONF)\s*=\s*\{)([^}]*)(\})"""
    )

    private val startupCfgRegex = Regex(
        """(?m)^(\s*NFA_DM_START_UP_CFG\s*=\s*\{)([^}]*)(\})"""
    )

    fun inspect(configText: String): ConfigInspection {
        val coreMatch = coreConfRegex.find(configText)
        val startupMatch = startupCfgRegex.find(configText)

        val uidFromCore = coreMatch?.let { extractUidFromCoreConfProp(it.groupValues[2]) }
        val uidFromStartup = startupMatch?.let { extractUidFromStartupCfg(it.groupValues[2]) }

        val nfcfRoute = extractSimpleValue(configText, "DEFAULT_NFCF_ROUTE")
        val sysCodeRoute = extractSimpleValue(configText, "DEFAULT_SYS_CODE_ROUTE")
        val eseRoute = extractBraceValue(configText, "OFFHOST_ROUTE_ESE")

        val hasLegacyBackupKeys =
            configText.contains("DEFAULT_NFCF_ROUTE_VALUE=") ||
                configText.contains("DEFAULT_SYS_CODE_ROUTE_VALUE=")

        val nfcfOk = nfcfRoute == null || !nfcfRoute.equals("0x00", ignoreCase = true)
        val sysCodeOk = sysCodeRoute == null || !sysCodeRoute.equals("0x00", ignoreCase = true)

        return ConfigInspection(
            hasCoreConfProp = coreMatch != null,
            hasStartupCfg = startupMatch != null,
            activeUid = uidFromCore ?: uidFromStartup,
            defaultNfcfRoute = nfcfRoute,
            defaultSysCodeRoute = sysCodeRoute,
            eseRoute = eseRoute,
            isFelicaRouteIntact = nfcfOk && sysCodeOk,
            hasLegacyModuleOverrides = hasLegacyBackupKeys && (!nfcfOk || !sysCodeOk)
        )
    }

    /**
     * Patches [configText] with [uidHex] (e.g. "67:BC:AB:E9") while strictly preserving
     * FeliCa / eSE routing. If [repairFelicaIfBroken] is true and legacy module overrides
     * zeroed out DEFAULT_NFCF_ROUTE / DEFAULT_SYS_CODE_ROUTE while leaving *_VALUE backups
     * (or OFFHOST_ROUTE_ESE={86}), restores them to eSE automatically.
     */
    fun patch(
        configText: String,
        uidHex: String,
        repairFelicaIfBroken: Boolean = true
    ): String {
        val uidBytes = NfcCard.parseUidBytes(uidHex)
        var result = configText

        if (repairFelicaIfBroken) {
            result = restoreFelicaRoutesIfZeroed(result)
        }

        // Only set DEFAULT_OFFHOST_ROUTE=0x00 on ST HAL configs (where UICC 0x81 falls back to eSE 0x86
        // and steals TECHNOLOGY_A). On NXP (e.g. Pixel Watch 3), TECHNOLOGY_A is already routed to 0x00
        // while DEFAULT_NFCF_ROUTE / DEFAULT_SYS_CODE_ROUTE stay on eSE 0xC0.
        val isStHal = configText.contains("CORE_CONF_PROP") || configText.contains("st21nfc", ignoreCase = true)
        if (isStHal && extractSimpleValue(result, "DEFAULT_OFFHOST_ROUTE") != null) {
            result = replaceSimpleValue(result, "DEFAULT_OFFHOST_ROUTE", "0x00")
        }

        val coreMatch = coreConfRegex.find(result)
        if (coreMatch != null) {
            val patchedBody = patchCoreConfPropBytes(coreMatch.groupValues[2], uidBytes)
            return result.replaceRange(
                coreMatch.range,
                "${coreMatch.groupValues[1]}$patchedBody${coreMatch.groupValues[3]}"
            )
        }

        val startupMatch = startupCfgRegex.find(result)
        if (startupMatch != null) {
            val patchedBody = patchStartupCfgBytes(startupMatch.groupValues[2], uidBytes)
            return result.replaceRange(
                startupMatch.range,
                "${startupMatch.groupValues[1]}$patchedBody${startupMatch.groupValues[3]}"
            )
        }

        // If neither key exists in an ST HAL config, append a minimal CORE_CONF_PROP
        val payloadLen = 1 + 2 + uidBytes.size
        val bytes = buildList {
            add(0x20)
            add(0x02)
            add(payloadLen)
            add(0x01)
            add(NCI_PARAM_LA_NFCID1)
            add(uidBytes.size)
            uidBytes.forEach { add(it.toInt() and 0xFF) }
        }
        val formatted = bytes.joinToString(",") { "%02X".format(it) }
        return result.trimEnd() + "\n\n# Injected by Pixel NFC Card Emulator (FeliCa-safe)\nCORE_CONF_PROP={$formatted}\n"
    }

    /**
     * Restores DEFAULT_NFCF_ROUTE / DEFAULT_SYS_CODE_ROUTE / DEFAULT_OFFHOST_ROUTE
     * if they were forced to 0x00 by a legacy module overlay.
     */
    private fun restoreFelicaRoutesIfZeroed(configText: String): String {
        var text = configText
        val eseHex = extractBraceValue(text, "OFFHOST_ROUTE_ESE")
            ?.replace(Regex("[^0-9A-Fa-f]"), "")
            ?.takeIf { it.isNotEmpty() }
            ?.let { "0x${it.uppercase()}" }

        val nfcfOrig = extractSimpleValue(text, "DEFAULT_NFCF_ROUTE_VALUE") ?: eseHex
        val sysCodeOrig = extractSimpleValue(text, "DEFAULT_SYS_CODE_ROUTE_VALUE") ?: eseHex

        if (nfcfOrig != null && extractSimpleValue(text, "DEFAULT_NFCF_ROUTE")?.equals("0x00", true) == true) {
            text = replaceSimpleValue(text, "DEFAULT_NFCF_ROUTE", nfcfOrig)
        }
        if (sysCodeOrig != null && extractSimpleValue(text, "DEFAULT_SYS_CODE_ROUTE")?.equals("0x00", true) == true) {
            text = replaceSimpleValue(text, "DEFAULT_SYS_CODE_ROUTE", sysCodeOrig)
        }
        return text
    }

    /**
     * Parses CORE_CONF_PROP:
     *   [0] = 0x20 (MT=CMD, GID=0x00 CORE)
     *   [1] = 0x02 (OID=0x02 CORE_SET_CONFIG_CMD)
     *   [2] = payload length (1 + sum(2 + tlv.len))
     *   [3] = number of TLV parameters
     *   [4..] = TLV entries: [tag, len, value...]
     */
    private fun patchCoreConfPropBytes(rawBody: String, uidBytes: ByteArray): String {
        val bytes = parseHexList(rawBody)
        require(bytes.size >= 4 && bytes[0] == 0x20 && bytes[1] == 0x02) {
            "Unexpected CORE_CONF_PROP header: ${bytes.take(4)}"
        }

        val tlvs = parseTlvs(bytes, startIndex = 4)
            .filterNot { it.first == NCI_PARAM_LA_NFCID1 }
            .toMutableList()
        tlvs.add(NCI_PARAM_LA_NFCID1 to uidBytes.map { it.toInt() and 0xFF })

        val payloadBytes = mutableListOf<Int>()
        payloadBytes.add(tlvs.size)
        for ((tag, value) in tlvs) {
            payloadBytes.add(tag)
            payloadBytes.add(value.size)
            payloadBytes.addAll(value)
        }

        val out = mutableListOf(0x20, 0x02, payloadBytes.size)
        out.addAll(payloadBytes)
        return out.joinToString(",") { "%02X".format(it) }
    }

    /**
     * Parses NFA_DM_START_UP_CFG:
     *   [0] = total remaining byte count (excluding byte 0)
     *   [1..] = TLV entries: [tag, len, value...]
     */
    private fun patchStartupCfgBytes(rawBody: String, uidBytes: ByteArray): String {
        val bytes = parseHexList(rawBody)
        require(bytes.isNotEmpty()) { "Empty NFA_DM_START_UP_CFG" }

        val tlvs = parseTlvs(bytes, startIndex = 1)
            .filterNot { it.first == NCI_PARAM_LA_NFCID1 }
            .toMutableList()
        tlvs.add(NCI_PARAM_LA_NFCID1 to uidBytes.map { it.toInt() and 0xFF })

        val payload = mutableListOf<Int>()
        for ((tag, value) in tlvs) {
            payload.add(tag)
            payload.add(value.size)
            payload.addAll(value)
        }

        val out = mutableListOf(payload.size)
        out.addAll(payload)
        return out.joinToString(":") { "%02X".format(it) }
    }

    private fun extractUidFromCoreConfProp(rawBody: String): String? {
        val bytes = parseHexList(rawBody)
        if (bytes.size < 4 || bytes[0] != 0x20 || bytes[1] != 0x02) return null
        val tlv = parseTlvs(bytes, 4).firstOrNull { it.first == NCI_PARAM_LA_NFCID1 } ?: return null
        return tlv.second.joinToString(":") { "%02X".format(it) }
    }

    private fun extractUidFromStartupCfg(rawBody: String): String? {
        val bytes = parseHexList(rawBody)
        if (bytes.size < 3) return null
        val tlv = parseTlvs(bytes, 1).firstOrNull { it.first == NCI_PARAM_LA_NFCID1 } ?: return null
        return tlv.second.joinToString(":") { "%02X".format(it) }
    }

    private fun parseHexList(raw: String): List<Int> {
        return Regex("""[0-9A-Fa-f]{2}""")
            .findAll(raw)
            .map { it.value.toInt(16) }
            .toList()
    }

    private fun parseTlvs(bytes: List<Int>, startIndex: Int): List<Pair<Int, List<Int>>> {
        val result = mutableListOf<Pair<Int, List<Int>>>()
        var idx = startIndex
        while (idx + 1 < bytes.size) {
            val tag = bytes[idx]
            val len = bytes[idx + 1]
            val end = idx + 2 + len
            if (end > bytes.size) break
            result.add(tag to bytes.subList(idx + 2, end))
            idx = end
        }
        return result
    }

    private fun extractSimpleValue(text: String, key: String): String? {
        val m = Regex("""(?m)^\s*$key\s*=\s*([^\s#]+)""").find(text)
        return m?.groupValues?.get(1)?.trim()
    }

    private fun extractBraceValue(text: String, key: String): String? {
        val m = Regex("""(?m)^\s*$key\s*=\s*\{([^}]+)\}""").find(text)
        return m?.groupValues?.get(1)?.trim()
    }

    private fun replaceSimpleValue(text: String, key: String, newValue: String): String {
        return Regex("""(?m)^(\s*$key\s*=\s*)([^\s#]+)""").replace(text, "$1$newValue")
    }
}
