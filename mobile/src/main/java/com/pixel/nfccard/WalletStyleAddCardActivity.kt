package com.pixel.nfccard

import android.nfc.NfcAdapter
import android.os.Bundle
import android.os.VibrationEffect
import android.os.VibratorManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Apartment
import androidx.compose.material.icons.rounded.Badge
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Contactless
import androidx.compose.material.icons.rounded.FitnessCenter
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Nfc
import androidx.compose.material.icons.rounded.Work
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pixel.nfccard.shared.model.NfcCard
import com.pixel.nfccard.shared.root.EmulationResult
import com.pixel.nfccard.shared.root.NfcEmulationEngine
import com.pixel.nfccard.shared.storage.CardRepository
import com.pixel.nfccard.shared.sync.WearSyncContract
import com.pixel.nfccard.ui.theme.ExpressiveCardPalettes
import com.pixel.nfccard.ui.theme.MonoUidStyle
import com.pixel.nfccard.ui.theme.PixelNfcExpressiveTheme
import com.pixel.nfccard.xposed.WalletHookPrefsSync
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Google Wallet–styled "Add Access Card" screen launched directly from Google Wallet's
 * "Add to Wallet" page via LSPosed (or from our app).
 * Automatically enables NFC Reader Mode to capture the first 4 bytes of a physical card UID,
 * saves the card, syncs to Pixel Watch 3, and optionally activates emulation immediately.
 */
class WalletStyleAddCardActivity : ComponentActivity() {

    private var nfcAdapter: NfcAdapter? = null
    private var scannedUid4State = mutableStateOf<String?>(null)
    private var scannedFullUidState = mutableStateOf<String?>(null)

    private val readerCallback = NfcAdapter.ReaderCallback { tag ->
        val id = tag.id ?: return@ReaderCallback
        if (id.isNotEmpty()) {
            vibrateFeedback()
            val uid4 = NfcCard.formatBytes(id, takeFirstFourBytes = true)
            val full = NfcCard.formatBytes(id, takeFirstFourBytes = false)
            runOnUiThread {
                scannedUid4State.value = uid4
                scannedFullUidState.value = full
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        nfcAdapter = NfcAdapter.getDefaultAdapter(this)
        val repo = CardRepository(this)

        setContent {
            PixelNfcExpressiveTheme {
                WalletStyleAddCardScreen(
                    scannedUid4 = scannedUid4State.value,
                    scannedFullUid = scannedFullUidState.value,
                    onCancel = { finish() },
                    onSave = { card, activateNow ->
                        val updated = repo.addOrUpdate(card)
                        WearSyncContract.pushCardsToWear(this, updated)
                        if (activateNow) {
                            when (NfcEmulationEngine.activateCard(card)) {
                                is EmulationResult.Success -> repo.setActiveCardId(card.id)
                                is EmulationResult.Failure -> Unit
                            }
                        }
                        WalletHookPrefsSync.sync(this, updated, repo.activeCardId.value)
                        vibrateFeedback()
                    },
                    onDone = { finish() }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val flags = NfcAdapter.FLAG_READER_NFC_A or
            NfcAdapter.FLAG_READER_NFC_B or
            NfcAdapter.FLAG_READER_NFC_F or
            NfcAdapter.FLAG_READER_NFC_V or
            NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK
        nfcAdapter?.enableReaderMode(this, readerCallback, flags, null)
    }

    override fun onPause() {
        super.onPause()
        nfcAdapter?.disableReaderMode(this)
    }

    private fun vibrateFeedback() {
        runCatching {
            val vm = getSystemService(VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator?.vibrate(
                VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK)
            )
        }
    }
}

private val WalletAddIconOptions: List<Pair<String, ImageVector>> = listOf(
    "key" to Icons.Rounded.Key,
    "home" to Icons.Rounded.Home,
    "apartment" to Icons.Rounded.Apartment,
    "work" to Icons.Rounded.Work,
    "badge" to Icons.Rounded.Badge,
    "gym" to Icons.Rounded.FitnessCenter
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun WalletStyleAddCardScreen(
    scannedUid4: String?,
    scannedFullUid: String?,
    onCancel: () -> Unit,
    onSave: suspend (NfcCard, Boolean) -> Unit,
    onDone: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var cardName by remember { mutableStateOf("") }
    var uidInput by remember { mutableStateOf("") }
    var colorIndex by remember { mutableIntStateOf(0) }
    var iconKey by remember { mutableStateOf("key") }
    var activateImmediately by remember { mutableStateOf(true) }
    var isSaving by remember { mutableStateOf(false) }
    var savedBanner by remember { mutableStateOf<String?>(null) }

    // Update UID input whenever a physical card is tapped
    androidx.compose.runtime.LaunchedEffect(scannedUid4) {
        if (!scannedUid4.isNullOrBlank()) {
            uidInput = scannedUid4
        }
    }

    val normalizedUid = NfcCard.normalizeUid(uidInput)
    val (startColor, endColor) = ExpressiveCardPalettes[colorIndex.coerceIn(0, ExpressiveCardPalettes.lastIndex)]
    val selectedIcon = WalletAddIconOptions.firstOrNull { it.first == iconKey }?.second ?: Icons.Rounded.Key

    Scaffold(
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = {
                    IconButton(onClick = onCancel, enabled = !isSaving) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        },
        bottomBar = {
            Surface(
                tonalElevation = 2.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = onCancel, enabled = !isSaving) {
                        Text("取消")
                    }
                    Button(
                        onClick = {
                            val uid = normalizedUid ?: return@Button
                            val finalName = cardName.trim().ifBlank { "門禁卡 ${uid.takeLast(5)}" }
                            val card = NfcCard(
                                name = finalName,
                                uid = uid,
                                colorIndex = colorIndex,
                                iconKey = iconKey
                            )
                            scope.launch {
                                isSaving = true
                                savedBanner = if (activateImmediately) {
                                    "正在新增、同步至手錶並啟用模擬…"
                                } else {
                                    "正在新增並同步至手錶…"
                                }
                                onSave(card, activateImmediately)
                                savedBanner = "已新增「$finalName」至門禁卡清單！"
                                delay(550)
                                onDone()
                            }
                        },
                        enabled = normalizedUid != null && !isSaving,
                        shape = RoundedCornerShape(24.dp),
                        modifier = Modifier.height(48.dp)
                    ) {
                        Text("新增至錢包", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            // Google Wallet style header
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Contactless,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(28.dp)
                    )
                }
                Text(
                    text = "新增門禁卡",
                    style = MaterialTheme.typography.headlineMedium
                )
                Text(
                    text = "將實體門禁卡貼近手機背面即可自動讀取前 4 碼卡號，新增後會自動同步到 Pixel Watch 3。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            AnimatedVisibility(visible = isSaving || savedBanner != null) {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = savedBanner ?: "處理中…",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        if (isSaving) {
                            LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }

            // Live Google Wallet–style card preview
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(148.dp)
                    .clip(RoundedCornerShape(28.dp))
                    .background(Brush.linearGradient(listOf(startColor, endColor)))
                    .padding(20.dp)
            ) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(CircleShape)
                                    .background(Color.White.copy(alpha = 0.22f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(selectedIcon, contentDescription = null, tint = Color.White)
                            }
                            Text(
                                text = cardName.ifBlank { "我的門禁卡" },
                                style = MaterialTheme.typography.titleLarge,
                                color = Color.White
                            )
                        }
                        Icon(
                            Icons.Rounded.Contactless,
                            contentDescription = null,
                            tint = Color.White.copy(alpha = 0.85f),
                            modifier = Modifier.size(26.dp)
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Bottom
                    ) {
                        Text(
                            text = normalizedUid ?: "等待感應實體卡片…",
                            style = MonoUidStyle.copy(fontSize = 17.sp),
                            color = Color.White.copy(alpha = if (normalizedUid != null) 1f else 0.78f)
                        )
                        Text(
                            text = "NFC Access",
                            style = MaterialTheme.typography.labelMedium,
                            color = Color.White.copy(alpha = 0.8f)
                        )
                    }
                }
            }

            // Live NFC scan status pill
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = if (scannedUid4 != null) MaterialTheme.colorScheme.tertiaryContainer
                else MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = if (scannedUid4 != null) Icons.Rounded.CheckCircle else Icons.Rounded.Nfc,
                        contentDescription = null,
                        tint = if (scannedUid4 != null) MaterialTheme.colorScheme.onTertiaryContainer
                        else MaterialTheme.colorScheme.primary
                    )
                    Column {
                        Text(
                            text = if (scannedUid4 != null) "感應成功：$scannedUid4"
                            else "NFC 感應待機中，請將門禁卡貼近手機背面",
                            style = MaterialTheme.typography.labelLarge
                        )
                        if (scannedFullUid != null && scannedFullUid != scannedUid4) {
                            Text(
                                text = "完整卡號 $scannedFullUid，已自動擷取前 4 碼",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            // Form fields
            OutlinedTextField(
                value = cardName,
                onValueChange = { cardName = it },
                label = { Text("卡片名稱（例如：家裡大門、公司門禁）") },
                singleLine = true,
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth()
            )

            OutlinedTextField(
                value = uidInput,
                onValueChange = { uidInput = it.uppercase() },
                label = { Text("卡號 UID（感應自動填入或手動輸入）") },
                placeholder = { Text("67:BC:AB:E9") },
                singleLine = true,
                textStyle = MonoUidStyle.copy(fontSize = 16.sp),
                isError = uidInput.isNotBlank() && normalizedUid == null,
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth()
            )

            // Icon & Color pickers
            Text("圖示與卡面配色", style = MaterialTheme.typography.labelLarge)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                items(WalletAddIconOptions) { (key, vec) ->
                    val selected = key == iconKey
                    Surface(
                        onClick = { iconKey = key },
                        shape = RoundedCornerShape(16.dp),
                        color = if (selected) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surfaceContainerHigh
                    ) {
                        Box(modifier = Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                            Icon(vec, contentDescription = key)
                        }
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ExpressiveCardPalettes.forEachIndexed { idx, (s, e) ->
                    val selected = idx == colorIndex
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(Brush.linearGradient(listOf(s, e)))
                            .then(
                                if (selected) Modifier.border(3.dp, MaterialTheme.colorScheme.onSurface, CircleShape)
                                else Modifier
                            )
                            .clickable { colorIndex = idx },
                        contentAlignment = Alignment.Center
                    ) {
                        if (selected) {
                            Icon(Icons.Rounded.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("新增後立即啟用模擬", style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = "保留日本 FeliCa 交通卡路由（eSE 0x86）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.width(12.dp))
                Switch(checked = activateImmediately, onCheckedChange = { activateImmediately = it })
            }
        }
    }
}
