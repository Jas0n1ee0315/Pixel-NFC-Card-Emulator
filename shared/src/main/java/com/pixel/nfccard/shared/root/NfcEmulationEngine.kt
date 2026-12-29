package com.pixel.nfccard.shared.root

import android.util.Base64
import com.pixel.nfccard.shared.model.NfcCard
import com.pixel.nfccard.shared.nfc.St54ConfigPatcher
import kotlinx.coroutines.delay

data class EmulationStatus(
    val hasRoot: Boolean,
    val discoveredConfigs: List<String>,
    val isBindMounted: Boolean,
    val activeUid: String?,
    val felicaIntact: Boolean,
    val felicaRouteDetail: String,
    val legacyModuleDetected: Boolean,
    val error: String? = null
)

sealed class EmulationResult {
    data class Success(val message: String, val status: EmulationStatus) : EmulationResult()
    data class Failure(val reason: String) : EmulationResult()
}

/**
 * Pure-Root runtime Bind Mount NFC emulation engine.
 * - Zero Magisk/KernelSU module flashing required.
 * - Zero reboot required to activate, switch cards, or restore stock config.
 * - Preserves Japanese FeliCa (eSE 0x86) routing on Pixel ST54 / ST21NFC devices.
 */
object NfcEmulationEngine {

    private const val WORK_DIR = "/data/adb/pixel_nfccard"
    private const val BACKUP_DIR = "$WORK_DIR/backup"
    private const val MNT_DIR = "$WORK_DIR/mnt"

    private val candidateConfigPaths = listOf(
        "/vendor/etc/libnfc-hal-st.conf",
        "/vendor/etc/libnfc-hal-st_p1.conf",
        "/vendor/etc/nfc/libnfc-hal-st.conf",
        "/vendor/etc/libnfc-nci.conf",
        "/odm/etc/nfc/libnfc-hal-st.conf",
        "/odm/etc/libnfc-nci.conf"
    )

    suspend fun inspectStatus(): EmulationStatus {
        if (!RootShell.isRootAvailable()) {
            return EmulationStatus(
                hasRoot = false,
                discoveredConfigs = emptyList(),
                isBindMounted = false,
                activeUid = null,
                felicaIntact = true,
                felicaRouteDetail = "未取得 Root 權限",
                legacyModuleDetected = false,
                error = "未取得 Root 權限"
            )
        }

        val configs = discoverConfigs()
        if (configs.isEmpty()) {
            return EmulationStatus(
                hasRoot = true,
                discoveredConfigs = emptyList(),
                isBindMounted = false,
                activeUid = null,
                felicaIntact = true,
                felicaRouteDetail = "找不到 NFC 設定檔",
                legacyModuleDetected = false,
                error = "找不到支援的 NFC 設定檔"
            )
        }

        val mountInfo = RootShell.exec("cat /proc/1/mountinfo 2>/dev/null || cat /proc/self/mountinfo").stdout
        val isBound = configs.any { cfg ->
            mountInfo.lines().any { line ->
                line.contains(" $cfg ") && (line.contains("pixel_nfccard") || line.contains("/data/adb"))
            }
        }
        val legacyModule = mountInfo.contains("NFC_Card_Emulator")

        val primaryText = RootShell.exec("cat ${RootShell.shellQuote(configs.first())}").stdout
        val inspection = St54ConfigPatcher.inspect(primaryText)

        val felicaDetail = when {
            inspection.isFelicaRouteIntact && inspection.defaultNfcfRoute != null ->
                "eSE ${inspection.defaultNfcfRoute} 完整保留"
            inspection.isFelicaRouteIntact ->
                "FeliCa 路由正常"
            else ->
                "警告：NFC-F=${inspection.defaultNfcfRoute} / SysCode=${inspection.defaultSysCodeRoute}（可能受舊模組覆蓋）"
        }

        return EmulationStatus(
            hasRoot = true,
            discoveredConfigs = configs,
            isBindMounted = isBound,
            activeUid = inspection.activeUid,
            felicaIntact = inspection.isFelicaRouteIntact,
            felicaRouteDetail = felicaDetail,
            legacyModuleDetected = legacyModule
        )
    }

    /**
     * Activates (or switches to) [card] using runtime global-namespace bind mounts,
     * preserving FeliCa eSE routing.
     */
    suspend fun activateCard(card: NfcCard): EmulationResult {
        if (!RootShell.isRootAvailable()) {
            return EmulationResult.Failure("未取得 Root 權限，請在 Magisk / KernelSU 授權。")
        }

        val configs = discoverConfigs()
        if (configs.isEmpty()) {
            return EmulationResult.Failure("找不到支援的 NFC 設定檔（例如 /vendor/etc/libnfc-hal-st.conf）。")
        }

        val prep = RootShell.exec(
            "mkdir -p ${RootShell.shellQuote(BACKUP_DIR)} ${RootShell.shellQuote(MNT_DIR)} && " +
                "chmod 755 ${RootShell.shellQuote(WORK_DIR)} ${RootShell.shellQuote(MNT_DIR)}"
        )
        if (!prep.isSuccess) {
            return EmulationResult.Failure("無法建立工作目錄：${prep.stderr}")
        }

        for (targetPath in configs) {
            val safeName = targetPath.trimStart('/').replace('/', '_')
            val backupPath = "$BACKUP_DIR/$safeName"
            val patchedPath = "$MNT_DIR/$safeName"

            // 1. Unmount any existing bind mount of ours on targetPath first
            RootShell.exec(
                RootShell.inGlobalMountNs("umount ${RootShell.shellQuote(targetPath)} 2>/dev/null || true")
            )

            // 2. Back up stock file if not backed up yet
            val backupCheck = RootShell.exec(
                "if [ ! -f ${RootShell.shellQuote(backupPath)} ]; then cp -p ${RootShell.shellQuote(targetPath)} ${RootShell.shellQuote(backupPath)}; fi"
            )
            if (!backupCheck.isSuccess) {
                return EmulationResult.Failure("備份 $targetPath 失敗：${backupCheck.stderr}")
            }

            // 3. Read backup (original) config and patch ONLY Type-A UID, keeping/restoring FeliCa routes
            val origRes = RootShell.exec("cat ${RootShell.shellQuote(backupPath)}")
            if (!origRes.isSuccess || origRes.stdout.isBlank()) {
                return EmulationResult.Failure("讀取設定檔失敗：$backupPath")
            }

            val patchedText = try {
                St54ConfigPatcher.patch(origRes.stdout, card.uid, repairFelicaIfBroken = true)
            } catch (e: Exception) {
                return EmulationResult.Failure("修改 $targetPath 失敗：${e.message}")
            }

            // 4. Write patched file safely via Base64
            val b64 = Base64.encodeToString(patchedText.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            val writeRes = RootShell.exec(
                "echo '$b64' | base64 -d > ${RootShell.shellQuote(patchedPath)} && " +
                    "chown 0:0 ${RootShell.shellQuote(patchedPath)} && " +
                    "chmod 644 ${RootShell.shellQuote(patchedPath)} && " +
                    "(chcon --reference=${RootShell.shellQuote(targetPath)} ${RootShell.shellQuote(patchedPath)} 2>/dev/null || " +
                    "chcon u:object_r:vendor_configs_file:s0 ${RootShell.shellQuote(patchedPath)} 2>/dev/null || true)"
            )
            if (!writeRes.isSuccess) {
                return EmulationResult.Failure("寫入暫存設定檔失敗：${writeRes.stderr}")
            }

            // 5. Bind mount inside PID 1 global mount namespace
            val mountRes = RootShell.exec(
                RootShell.inGlobalMountNs(
                    "mount --bind ${RootShell.shellQuote(patchedPath)} ${RootShell.shellQuote(targetPath)}"
                )
            )
            if (!mountRes.isSuccess) {
                return EmulationResult.Failure("Bind Mount 失敗（$targetPath）：${mountRes.stderr}")
            }
        }

        restartNfcService()
        val status = inspectStatus()
        return EmulationResult.Success("已模擬 ${card.name}（${card.uid}）", status)
    }

    /**
     * Stops emulation by unmounting our runtime bind mounts and restarting NFC.
     * No reboot required.
     */
    suspend fun restoreOriginal(): EmulationResult {
        if (!RootShell.isRootAvailable()) {
            return EmulationResult.Failure("未取得 Root 權限。")
        }

        val configs = discoverConfigs()
        for (targetPath in configs) {
            RootShell.exec(
                RootShell.inGlobalMountNs("umount ${RootShell.shellQuote(targetPath)} 2>/dev/null || true")
            )
        }
        RootShell.exec("rm -rf ${RootShell.shellQuote(MNT_DIR)}/* 2>/dev/null || true")

        restartNfcService()
        val status = inspectStatus()
        return EmulationResult.Success("已停止模擬並還原原廠 NFC 設定", status)
    }

    private suspend fun discoverConfigs(): List<String> {
        val device = RootShell.exec("getprop ro.product.device").stdout.trim()
        val dynamicCandidates = buildList {
            if (device.isNotEmpty()) {
                add("/vendor/etc/libnfc-nxp.$device.conf")
                add("/vendor/etc/libnfc-hal-st.$device.conf")
            }
            addAll(candidateConfigPaths)
            add("/vendor/etc/libnfc-nxp.conf")
            add("/vendor/etc/nfc/libnfc-nxp.conf")
        }.distinct()

        val quoted = dynamicCandidates.joinToString(" ") { RootShell.shellQuote(it) }
        val res = RootShell.exec(
            "for p in $quoted; do [ -f \"\$p\" ] && echo \"\$p\"; done; true"
        )
        if (res.stdout.isBlank()) return emptyList()
        return res.stdout.lines().map { it.trim() }.filter { it.startsWith("/") }.distinct()
    }

    private suspend fun restartNfcService() {
        // Clear cached NFC storage files (never touch our backup dir) and restart BOTH
        // the Android NFC service (com.google.android.nfc / com.android.nfc) AND vendor NFC HAL
        // (e.g. android.hardware.nfc2-service.st) so libnfc-hal-st.conf is actually re-parsed!
        RootShell.exec(
            """
            svc nfc disable 2>/dev/null || true
            for d in /data/nfc /data/vendor/nfc; do
              [ -d "${'$'}d" ] || continue
              for f in "${'$'}d"/*; do
                [ -f "${'$'}f" ] || continue
                case "${'$'}{f##*/}" in
                  *nfc*|*nci*|*nfa*) rm -f "${'$'}f" 2>/dev/null || true ;;
                esac
              done
            done
            PIDS=$(pidof com.google.android.nfc com.android.nfc android.hardware.nfc2-service.st android.hardware.nfc-service.st android.hardware.nfc-service.nxp 2>/dev/null)
            if [ -n "${'$'}PIDS" ]; then kill -9 ${'$'}PIDS 2>/dev/null || true; fi
            """.trimIndent()
        )
        delay(1200)
        RootShell.exec("svc nfc enable 2>/dev/null || true")
        delay(1000)
    }
}
