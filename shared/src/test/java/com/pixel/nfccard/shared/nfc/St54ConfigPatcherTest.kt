package com.pixel.nfccard.shared.nfc

import com.pixel.nfccard.shared.model.NfcCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class St54ConfigPatcherTest {

    private val stockPixel11Config = """
        STNFC_HAL_LOGLEVEL=1
        DEFAULT_SYS_CODE_ROUTE=0x86
        DEFAULT_SYS_CODE_PWR_STATE=0x3B
        DEFAULT_NFCF_ROUTE=0x86
        DEFAULT_OFFHOST_ROUTE=0x81
        DEFAULT_ROUTE=0x00
        OFFHOST_ROUTE_UICC={81}
        OFFHOST_ROUTE_ESE={86}
        DEFAULT_ISODEP_ROUTE=0x00

        CORE_CONF_PROP={ 20, 02, 0a, 03,
                a1, 01, 1e,
                a2, 01, 19,
                80, 01, 01
        }
    """.trimIndent()

    @Test
    fun patchesStockPixel11ConfigWhilePreservingFelicaRoutes() {
        val patched = St54ConfigPatcher.patch(stockPixel11Config, "67:BC:AB:E9")
        val info = St54ConfigPatcher.inspect(patched)

        assertTrue(patched.contains("CORE_CONF_PROP={20,02,10,04,A1,01,1E,A2,01,19,80,01,01,33,04,67,BC,AB,E9}"))
        assertTrue(patched.contains("DEFAULT_SYS_CODE_ROUTE=0x86"))
        assertTrue(patched.contains("DEFAULT_NFCF_ROUTE=0x86"))
        assertTrue(patched.contains("DEFAULT_OFFHOST_ROUTE=0x00"))
        assertEquals("67:BC:AB:E9", info.activeUid)
        assertTrue(info.isFelicaRouteIntact)
    }

    @Test
    fun switchesCardUidWithoutDuplicatingTlv33() {
        val first = St54ConfigPatcher.patch(stockPixel11Config, "67:BC:AB:E9")
        val second = St54ConfigPatcher.patch(first, "12:34:56:78")
        val info = St54ConfigPatcher.inspect(second)

        assertTrue(second.contains("CORE_CONF_PROP={20,02,10,04,A1,01,1E,A2,01,19,80,01,01,33,04,12,34,56,78}"))
        assertEquals("12:34:56:78", info.activeUid)
        assertTrue(info.isFelicaRouteIntact)
    }

    @Test
    fun repairsZeroedFelicaRoutesFromLegacyModule() {
        val brokenByLegacyModule = """
            DEFAULT_SYS_CODE_ROUTE=0x00
            DEFAULT_SYS_CODE_ROUTE_VALUE=0x86
            DEFAULT_NFCF_ROUTE=0x00
            DEFAULT_NFCF_ROUTE_VALUE=0x86
            DEFAULT_OFFHOST_ROUTE=0x00
            DEFAULT_OFFHOST_ROUTE_VALUE=0x81
            OFFHOST_ROUTE_ESE={86}
            CORE_CONF_PROP={20,02,10,04,a1,01,1e,a2,01,19,80,01,01,33,04,67,BC,AB,E9}
        """.trimIndent()

        assertFalse(St54ConfigPatcher.inspect(brokenByLegacyModule).isFelicaRouteIntact)

        val fixed = St54ConfigPatcher.patch(brokenByLegacyModule, "AA:BB:CC:DD", repairFelicaIfBroken = true)
        val info = St54ConfigPatcher.inspect(fixed)

        assertTrue(info.isFelicaRouteIntact)
        assertEquals("0x86", info.defaultNfcfRoute)
        assertEquals("0x86", info.defaultSysCodeRoute)
        assertEquals("AA:BB:CC:DD", info.activeUid)
    }

    @Test
    fun formatsFirstFourBytesFromLongerTagUid() {
        val sevenByteTag = byteArrayOf(0x67, 0xBC.toByte(), 0xAB.toByte(), 0xE9.toByte(), 0x11, 0x22, 0x33)
        assertEquals("67:BC:AB:E9", NfcCard.formatBytes(sevenByteTag, takeFirstFourBytes = true))
        assertEquals("67:BC:AB:E9:11:22:33", NfcCard.formatBytes(sevenByteTag, takeFirstFourBytes = false))
    }

    @Test
    fun patchesPixelWatch3NxpConfigWhilePreservingFelicaC0Routes() {
        val watch3Config = """
            DEFAULT_ROUTE=0x00
            DEFAULT_ISODEP_ROUTE=0x00
            DEFAULT_SYS_CODE_ROUTE=0xC0
            DEFAULT_NFCF_ROUTE=0xC0
            DEFAULT_OFFHOST_ROUTE=0xC0
            OFFHOST_ROUTE_ESE={C0}
            NXP_CORE_CONF={ 20, 02, 21, 0B,
                28, 01, 00,
                21, 01, 00,
                33, 00,
                54, 01, 06,
                5B, 01, 00,
                3E, 01, 00,
                80, 01, 01,
                81, 01, 01,
                82, 01, 0E,
                18, 01, 01,
                68, 01, 01
            }
        """.trimIndent()

        val patched = St54ConfigPatcher.patch(watch3Config, "67:BC:AB:E9")
        val info = St54ConfigPatcher.inspect(patched)

        assertEquals("67:BC:AB:E9", info.activeUid)
        assertTrue(info.isFelicaRouteIntact)
        assertTrue(patched.contains("DEFAULT_SYS_CODE_ROUTE=0xC0"))
        assertTrue(patched.contains("DEFAULT_NFCF_ROUTE=0xC0"))
        assertTrue(patched.contains("NXP_CORE_CONF={20,02,25,0B,"))
        assertTrue(patched.contains("33,04,67,BC,AB,E9"))
    }
}
