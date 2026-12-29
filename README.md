# Pixel NFC Card Emulator

專為已 Root 的 **Google Pixel 手機（ST54 / ST21NFC）** 與 **Pixel Watch（Wear OS / NXP）** 打造的純淨、開源 NFC 門禁卡 UID 模擬工具。

不需要刷入 Magisk / KernelSU 模組、不需要重開機即可切換卡片或還原原廠設定，並且**完整保留日本 FeliCa 交通卡（Suica / PASMO / ICOCA）與 Google 錢包的路由共存**。

---

## 核心特色

* **免刷模組、免重開機（Runtime Bind Mount）**
  * 透過 Root 權限搭配 `nsenter -t 1 -m` 在 `init` 的全域 Mount Namespace 動態覆蓋 NFC 設定檔（例如 `/vendor/etc/libnfc-hal-st.conf`、`/vendor/etc/libnfc-nxp.luna.conf`），並自動重啟對應的 Android NFC 服務（`com.google.android.nfc` / `com.android.nfc`）與底層 HAL（`android.hardware.nfc2-service.st`、`android.hardware.nfc-service.nxp`）。
  * 關閉模擬或重開機後即自動回到原廠狀態，不改動唯讀分區。
* **門禁卡 + Google 錢包 + 日本 FeliCa 交通卡三者共存**
  * **Pixel 手機（ST54L / ST21NFC）**：只修改 `CORE_CONF_PROP` 中的 Type-A `LA_NFCID1`（`33,04,XX,XX,XX,XX`）並將 `DEFAULT_OFFHOST_ROUTE` 指向 `0x00`（Host），**完整保留 `DEFAULT_NFCF_ROUTE=0x86` 與 `DEFAULT_SYS_CODE_ROUTE=0x86`（eSE）**；若偵測到舊模組曾將 FeliCa 路由改為 `0x00` 也會自動修復。
  * **Pixel Watch 3（NXP `luna`）**：只修改 `NXP_CORE_CONF` 中的 `LA_NFCID1`，完整保留 `0xC0`（eSE）的 FeliCa 路由。
  * 不覆蓋預設支付 HCE 服務，解鎖後直接感應 Google 錢包付款不受干擾。
* **感應直接讀取卡號新增**
  * 開啟「感應新增門禁卡」時自動啟用 `NfcAdapter.enableReaderMode`，將實體門禁卡貼近手機背面即可自動擷取前 4 bytes UID（例如 `67:BC:AB:E9`）並震動提示，不需手動輸入。
* **Material 3 Expressive（M3E）介面 & 多卡快速切換**
  * 手機端採用 Jetpack Compose Material 3 Expressive（Dynamic Color、大圓角卡片、波浪進度條、自適應與 Android 13+ 主題圖示）。
  * 手錶端採用 Wear Compose Material 3，支援圓形螢幕與快速切換。
* **手機 ↔ 手錶自動同步**
  * 兩端共用相同 `applicationId`（`com.pixel.nfccard`），透過 Google Wearable Data Layer API 在手機新增/編輯/刪除卡片時自動同步至 Pixel Watch 3。

---

## 專案結構

```text
NFC-Card-Emulator/
├── shared/   # 共用核心：ST54 / NXP 設定檔解析與改寫、Root Bind Mount 引擎、卡片儲存、Wearable 同步協議
├── mobile/   # 手機端 App（Jetpack Compose + Material 3 Expressive + NFC Reader Mode）
└── wear/     # Wear OS 手錶端 App（Wear Compose Material 3 + 背景同步接收與獨立模擬）
```

---

## 已實測裝置

| 裝置 | 系統 / Root | NFC 晶片與設定檔 | 門禁卡 UID 模擬 | FeliCa / Google 錢包共存 |
| :--- | :--- | :--- | :---: | :---: |
| **Pixel 11 Pro XL** (`kodiak`) | Android 17 / KernelSU | ST54L (`/vendor/etc/libnfc-hal-st*.conf`) | ✅ | ✅ (`eSE 0x86` 完整保留) |
| **Pixel Watch 3** (`luna`) | Wear OS (Android 17) / Root | NXP (`/vendor/etc/libnfc-nxp.luna.conf`) | ✅ | ✅ (`eSE 0xC0` 完整保留) |

---

## 編譯方式

環境需求：JDK 17+、Android SDK（含 API 37）、Gradle 9.3.1+（已內建 Gradle Wrapper）。

```bash
# 執行單元測試（驗證 ST54 與 NXP 設定檔改寫與 FeliCa 路由保護）
./gradlew :shared:testDebugUnitTest

# 編譯最佳化 Release APK（已開啟 R8 混淆與資源壓縮）
./gradlew :mobile:assembleRelease :wear:assembleRelease
```

編譯完成後的 APK 位於：
* 手機版：`mobile/build/outputs/apk/release/mobile-release.apk`
* 手錶版：`wear/build/outputs/apk/release/wear-release.apk`

> **提醒**：手機端與手錶端必須使用**相同的簽章（Keystore）**編譯安裝，Wearable Data Layer API 才會允許兩端同步資料。

---

## 使用與注意事項

1. 分別在手機與手錶安裝 APK，並在 Magisk / KernelSU / APatch 授予 `com.pixel.nfccard` Root 權限。
2. 若先前有安裝其他覆蓋 `/vendor/etc/libnfc-*.conf` 的 Magisk / KernelSU 模組（例如 `NFC_Card_Emulator`），建議先停用舊模組並重開機一次，讓系統回到乾淨狀態。
3. 本工具僅模擬 Type-A **UID（卡號）**，不支援加密扇區資料模擬。
