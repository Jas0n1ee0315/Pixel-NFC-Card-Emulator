package com.pixel.nfccard.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import android.content.Context
import android.content.Intent
import androidx.compose.material.icons.rounded.AccountBalanceWallet
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Apartment
import androidx.compose.material.icons.rounded.Badge
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Contactless
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.FitnessCenter
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Nfc
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Train
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material.icons.rounded.Watch
import androidx.compose.material.icons.rounded.Work
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.ui.platform.LocalContext
import com.pixel.nfccard.QuickSwitchActivity
import com.pixel.nfccard.WalletStyleAddCardActivity
import com.pixel.nfccard.xposed.WalletPassHook
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pixel.nfccard.shared.model.NfcCard
import com.pixel.nfccard.shared.root.EmulationStatus
import com.pixel.nfccard.ui.theme.ExpressiveCardPalettes
import com.pixel.nfccard.ui.theme.MonoUidStyle

private val IconOptions: List<Pair<String, ImageVector>> = listOf(
    "key" to Icons.Rounded.Key,
    "home" to Icons.Rounded.Home,
    "apartment" to Icons.Rounded.Apartment,
    "work" to Icons.Rounded.Work,
    "badge" to Icons.Rounded.Badge,
    "gym" to Icons.Rounded.FitnessCenter
)

private fun iconForKey(key: String): ImageVector =
    IconOptions.firstOrNull { it.first == key }?.second ?: Icons.Rounded.Key

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun MainScreen(
    viewModel: MainViewModel,
    onReaderModeActiveChange: (Boolean) -> Unit
) {
    val state by viewModel.uiState.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    var showEditorSheet by remember { mutableStateOf(false) }
    var editingCard by remember { mutableStateOf<NfcCard?>(null) }
    var showWalletDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        viewModel.snackbarEvents.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(
                title = {
                    Column {
                        Text(
                            text = "Pixel NFC 門禁卡",
                            style = MaterialTheme.typography.headlineMedium
                        )
                        Text(
                            text = "免刷模組 Bind Mount · FeliCa 共存",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    FilledTonalIconButton(onClick = { showWalletDialog = true }) {
                        Icon(Icons.Rounded.AccountBalanceWallet, contentDescription = "Google 錢包整合設定")
                    }
                    FilledTonalIconButton(
                        onClick = { viewModel.syncCardsToWatch() },
                        enabled = !state.isSyncingWatch
                    ) {
                        Icon(Icons.Rounded.Watch, contentDescription = "同步到手錶")
                    }
                    IconButton(onClick = {
                        viewModel.refreshStatus()
                        viewModel.refreshWatchNodes()
                    }) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "重新整理狀態")
                    }
                },
                scrollBehavior = scrollBehavior
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = {
                    editingCard = null
                    viewModel.clearLastScanned()
                    showEditorSheet = true
                },
                shape = RoundedCornerShape(24.dp),
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                icon = { Icon(Icons.Rounded.Add, contentDescription = null) },
                text = { Text("感應新增門禁卡") }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                AnimatedVisibility(visible = state.isBusy) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(24.dp))
                            .background(MaterialTheme.colorScheme.secondaryContainer)
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = state.busyMessage.ifBlank { "處理中…" },
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            }

            item {
                StatusHeroCard(
                    status = state.status,
                    activeCard = state.cards.firstOrNull { it.id == state.activeCardId },
                    connectedWatches = state.connectedWatches,
                    isBusy = state.isBusy,
                    onStopEmulation = { viewModel.stopEmulation() },
                    onSyncWatch = { viewModel.syncCardsToWatch() }
                )
            }

            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "我的門禁卡（${state.cards.size}）",
                        style = MaterialTheme.typography.titleLarge
                    )
                    Text(
                        text = "點擊卡片立即切換",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (state.cards.isEmpty()) {
                item {
                    EmptyCardsPlaceholder(
                        onAddClick = {
                            editingCard = null
                            viewModel.clearLastScanned()
                            showEditorSheet = true
                        }
                    )
                }
            } else {
                items(state.cards, key = { it.id }) { card ->
                    val isActive = state.activeCardId == card.id && state.status?.isBindMounted == true
                    ExpressiveAccessCard(
                        card = card,
                        isActive = isActive,
                        isBusy = state.isBusy,
                        onToggle = {
                            if (isActive) viewModel.stopEmulation() else viewModel.activateCard(card)
                        },
                        onEdit = {
                            editingCard = card
                            viewModel.clearLastScanned()
                            showEditorSheet = true
                        },
                        onDelete = { viewModel.deleteCard(card) }
                    )
                }
            }
        }
    }

    if (showEditorSheet) {
        CardEditorBottomSheet(
            existingCard = editingCard,
            scannedUid4 = state.lastScannedUid4,
            scannedFullUid = state.lastScannedFullUid,
            onReaderActiveChange = onReaderModeActiveChange,
            onDismiss = {
                showEditorSheet = false
                viewModel.clearLastScanned()
            },
            onSave = { card ->
                viewModel.saveCard(card)
                showEditorSheet = false
                viewModel.clearLastScanned()
            }
        )
    }

    if (showWalletDialog) {
        WalletHookSettingsDialog(onDismiss = { showWalletDialog = false })
    }
}

@Composable
private fun WalletHookSettingsDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember {
        try {
            @Suppress("DEPRECATION")
            context.getSharedPreferences(WalletPassHook.PREF_FILE, Context.MODE_WORLD_READABLE)
        } catch (_: SecurityException) {
            context.getSharedPreferences(WalletPassHook.PREF_FILE, Context.MODE_PRIVATE)
        }
    }
    var enabled by remember { mutableStateOf(prefs.getBoolean(WalletPassHook.KEY_ENABLED, true)) }
    var keyword by remember {
        mutableStateOf(
            prefs.getString(WalletPassHook.KEY_TRIGGER_KEYWORD, WalletPassHook.DEFAULT_KEYWORD)
                ?: WalletPassHook.DEFAULT_KEYWORD
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        icon = { Icon(Icons.Rounded.AccountBalanceWallet, contentDescription = null) },
        title = { Text("Google 錢包門禁卡整合") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "1. 在 Google 錢包新增一張「照片卡 / 一般票證」，名稱包含下方關鍵字（可用 ZetaCardNext 換成帥氣卡面）。\n" +
                        "2. 在 LSPosed 啟用本模組，作用域勾選「Google 錢包」，並重啟 Google 錢包。\n" +
                        "3. 在 Google 錢包點擊該卡片，即會直接疊出門禁卡快速切換視窗！",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("啟用 Google 錢包點擊攔截", style = MaterialTheme.typography.labelLarge)
                    Switch(checked = enabled, onCheckedChange = { enabled = it })
                }

                OutlinedTextField(
                    value = keyword,
                    onValueChange = { keyword = it },
                    label = { Text("觸發關鍵字（逗號分隔）") },
                    placeholder = { Text("門禁卡, Access Pass") },
                    singleLine = true,
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                FilledTonalButton(
                    onClick = {
                        context.startActivity(Intent(context, QuickSwitchActivity::class.java))
                    },
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("預覽快速切換彈窗")
                }

                FilledTonalButton(
                    onClick = {
                        context.startActivity(Intent(context, WalletStyleAddCardActivity::class.java))
                    },
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("預覽 Google 錢包風格「新增門禁卡」")
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    prefs.edit()
                        .putBoolean(WalletPassHook.KEY_ENABLED, enabled)
                        .putString(
                            WalletPassHook.KEY_TRIGGER_KEYWORD,
                            keyword.trim().ifBlank { WalletPassHook.DEFAULT_KEYWORD }
                        )
                        .apply()
                    onDismiss()
                },
                shape = RoundedCornerShape(18.dp)
            ) {
                Text("儲存")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        }
    )
}

@Composable
private fun PulsingNfcBadge(isSimulating: Boolean) {
    val bgColor = if (isSimulating) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.surfaceContainerHighest
    }
    val iconTint = if (isSimulating) {
        MaterialTheme.colorScheme.onPrimary
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    val scaleModifier = if (isSimulating) {
        val pulse = rememberInfiniteTransition(label = "nfcPulse")
        val scaleState = pulse.animateFloat(
            initialValue = 1f,
            targetValue = 1.08f,
            animationSpec = infiniteRepeatable(
                animation = tween(1000),
                repeatMode = RepeatMode.Reverse
            ),
            label = "pulseScale"
        )
        Modifier.graphicsLayer {
            val s = scaleState.value
            scaleX = s
            scaleY = s
        }
    } else {
        Modifier
    }

    Box(
        modifier = Modifier
            .size(48.dp)
            .then(scaleModifier)
            .clip(CircleShape)
            .background(bgColor),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = Icons.Rounded.Contactless,
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(28.dp)
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StatusHeroCard(
    status: EmulationStatus?,
    activeCard: NfcCard?,
    connectedWatches: List<String>,
    isBusy: Boolean,
    onStopEmulation: () -> Unit,
    onSyncWatch: () -> Unit
) {
    val isSimulating = status?.isBindMounted == true && status.activeUid != null
    val containerColor by animateColorAsState(
        targetValue = if (isSimulating) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        label = "heroColor"
    )

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(32.dp),
        colors = CardDefaults.cardColors(containerColor = containerColor)
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    PulsingNfcBadge(isSimulating = isSimulating)
                    Column {
                        Text(
                            text = if (isSimulating) {
                                "模擬中：${activeCard?.name ?: "自訂門禁卡"}"
                            } else {
                                "目前未模擬（原廠狀態）"
                            },
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = status?.activeUid ?: "點擊下方卡片即可開始模擬",
                            style = MonoUidStyle.copy(fontSize = 15.sp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                if (isSimulating) {
                    FilledTonalButton(
                        onClick = onStopEmulation,
                        enabled = !isBusy,
                        shape = RoundedCornerShape(20.dp)
                    ) {
                        Icon(Icons.Rounded.StopCircle, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("停止")
                    }
                }
            }

            // Expressive status chips: Root, FeliCa Coexistence, Watch Sync
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                val hasRoot = status?.hasRoot == true
                AssistChip(
                    onClick = {},
                    label = { Text(if (hasRoot) "Root 已授權" else "未取得 Root") },
                    leadingIcon = {
                        Icon(
                            if (hasRoot) Icons.Rounded.Security else Icons.Rounded.Warning,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    },
                    shape = RoundedCornerShape(16.dp)
                )

                val felicaOk = status?.felicaIntact != false
                AssistChip(
                    onClick = {},
                    label = {
                        Text(
                            if (felicaOk) "FeliCa 共存：${status?.felicaRouteDetail ?: "正常"}"
                            else "FeliCa 路由被舊模組改為 0x00"
                        )
                    },
                    leadingIcon = {
                        Icon(
                            Icons.Rounded.Train,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    },
                    colors = AssistChipDefaults.assistChipColors(
                        containerColor = if (felicaOk) MaterialTheme.colorScheme.tertiaryContainer
                        else MaterialTheme.colorScheme.errorContainer,
                        labelColor = if (felicaOk) MaterialTheme.colorScheme.onTertiaryContainer
                        else MaterialTheme.colorScheme.onErrorContainer
                    ),
                    shape = RoundedCornerShape(16.dp)
                )

                val watchLabel = if (connectedWatches.isNotEmpty()) {
                    "手錶：${connectedWatches.first()}"
                } else {
                    "點擊同步手錶"
                }
                AssistChip(
                    onClick = onSyncWatch,
                    label = { Text(watchLabel) },
                    leadingIcon = {
                        Icon(Icons.Rounded.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
                    },
                    shape = RoundedCornerShape(16.dp)
                )
            }

            if (status?.legacyModuleDetected == true) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.errorContainer
                ) {
                    Text(
                        text = "偵測到舊的 NFC_Card_Emulator 模組仍處於啟用狀態。建議於 KernelSU 停用舊模組並重開機一次，之後即可完全靠本 App 免重開機切換並與日本交通卡共存（啟用本 App 卡片時亦會自動修正 0x86 路由）。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun ExpressiveAccessCard(
    card: NfcCard,
    isActive: Boolean,
    isBusy: Boolean,
    onToggle: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    val (startColor, endColor) = ExpressiveCardPalettes[card.colorIndex.coerceIn(0, ExpressiveCardPalettes.lastIndex)]
    val borderMod = if (isActive) {
        Modifier.border(3.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(28.dp))
    } else {
        Modifier
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .then(borderMod)
            .clip(RoundedCornerShape(28.dp))
            .background(Brush.linearGradient(listOf(startColor, endColor)))
            .clickable(enabled = !isBusy, onClick = onToggle)
            .padding(20.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(Color.White.copy(alpha = 0.2f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = iconForKey(card.iconKey),
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                    Column {
                        Text(
                            text = card.name,
                            style = MaterialTheme.typography.titleLarge,
                            color = Color.White
                        )
                        Text(
                            text = card.uid,
                            style = MonoUidStyle.copy(fontSize = 15.sp),
                            color = Color.White.copy(alpha = 0.9f)
                        )
                    }
                }

                Row {
                    IconButton(onClick = onEdit) {
                        Icon(Icons.Rounded.Edit, contentDescription = "編輯", tint = Color.White.copy(alpha = 0.9f))
                    }
                    IconButton(onClick = onDelete) {
                        Icon(Icons.Rounded.Delete, contentDescription = "刪除", tint = Color.White.copy(alpha = 0.9f))
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (isActive) Color.White else Color.White.copy(alpha = 0.18f)
                ) {
                    Text(
                        text = if (isActive) "● 正在模擬此卡" else "點擊切換模擬",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (isActive) startColor else Color.White,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }

                Button(
                    onClick = onToggle,
                    enabled = !isBusy,
                    shape = RoundedCornerShape(20.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isActive) Color.Black.copy(alpha = 0.35f) else Color.White,
                        contentColor = if (isActive) Color.White else startColor
                    )
                ) {
                    Text(if (isActive) "停止模擬" else "啟用模擬", fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun EmptyCardsPlaceholder(onAddClick: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.Nfc,
                contentDescription = null,
                modifier = Modifier.size(48.dp),
                tint = MaterialTheme.colorScheme.primary
            )
            Text("尚未新增任何門禁卡", style = MaterialTheme.typography.titleMedium)
            Text(
                text = "按下「感應新增門禁卡」，將實體門禁卡貼近手機背面即可自動讀取前四碼 UID（例如 67:BC:AB:E9），並自動同步至 Pixel Watch 3。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(4.dp))
            Button(onClick = onAddClick, shape = RoundedCornerShape(20.dp)) {
                Icon(Icons.Rounded.Add, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text("立即感應新增")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CardEditorBottomSheet(
    existingCard: NfcCard?,
    scannedUid4: String?,
    scannedFullUid: String?,
    onReaderActiveChange: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    onSave: (NfcCard) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var name by remember { mutableStateOf(existingCard?.name ?: "") }
    var uidInput by remember { mutableStateOf(existingCard?.uid ?: "") }
    var colorIndex by remember { mutableIntStateOf(existingCard?.colorIndex ?: 0) }
    var iconKey by remember { mutableStateOf(existingCard?.iconKey ?: "key") }

    // Turn on NFC Reader Mode automatically while this sheet is open!
    DisposableEffect(Unit) {
        onReaderActiveChange(true)
        onDispose { onReaderActiveChange(false) }
    }

    // Auto-fill first 4 bytes whenever a card is tapped
    LaunchedEffect(scannedUid4) {
        if (!scannedUid4.isNullOrBlank()) {
            uidInput = scannedUid4
        }
    }

    val normalizedUid = NfcCard.normalizeUid(uidInput)
    val canSave = normalizedUid != null

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                text = if (existingCard == null) "感應新增門禁卡" else "編輯門禁卡",
                style = MaterialTheme.typography.headlineSmall
            )

            // Live NFC Tap-to-Read Banner
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                color = if (scannedUid4 != null) {
                    MaterialTheme.colorScheme.tertiaryContainer
                } else {
                    MaterialTheme.colorScheme.primaryContainer
                }
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Icon(
                        imageVector = if (scannedUid4 != null) Icons.Rounded.Check else Icons.Rounded.Nfc,
                        contentDescription = null,
                        modifier = Modifier.size(32.dp),
                        tint = if (scannedUid4 != null) {
                            MaterialTheme.colorScheme.onTertiaryContainer
                        } else {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        }
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = if (scannedUid4 != null) {
                                "已成功讀取前 4 碼 UID：$scannedUid4"
                            } else {
                                "請將實體門禁卡貼近手機背面感應"
                            },
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            text = if (scannedFullUid != null && scannedFullUid != scannedUid4) {
                                "完整卡號為 $scannedFullUid，已自動擷取前 4 碼"
                            } else {
                                "無需手動輸入，感應後會自動填入 UID"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("卡片名稱（例如：家裡大門、公司門禁）") },
                singleLine = true,
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.fillMaxWidth()
            )

            OutlinedTextField(
                value = uidInput,
                onValueChange = { uidInput = it.uppercase() },
                label = { Text("卡號 UID（感應自動填入或手動微調）") },
                placeholder = { Text("67:BC:AB:E9") },
                singleLine = true,
                textStyle = MonoUidStyle.copy(fontSize = 16.sp),
                isError = uidInput.isNotBlank() && normalizedUid == null,
                supportingText = {
                    if (uidInput.isNotBlank() && normalizedUid == null) {
                        Text("請感應卡片或輸入 4 bytes（8 碼十六進位，如 67:BC:AB:E9）")
                    }
                },
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.fillMaxWidth()
            )

            // Icon selector
            Text("卡片圖示", style = MaterialTheme.typography.labelLarge)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                items(IconOptions) { (key, vec) ->
                    val selected = key == iconKey
                    Surface(
                        onClick = { iconKey = key },
                        shape = RoundedCornerShape(18.dp),
                        color = if (selected) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surfaceContainerHigh
                    ) {
                        Box(
                            modifier = Modifier.size(48.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = vec,
                                contentDescription = key,
                                tint = if (selected) MaterialTheme.colorScheme.onPrimaryContainer
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            // Expressive color selector
            Text("卡片配色", style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ExpressiveCardPalettes.forEachIndexed { idx, (start, end) ->
                    val selected = idx == colorIndex
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(Brush.linearGradient(listOf(start, end)))
                            .then(
                                if (selected) Modifier.border(3.dp, MaterialTheme.colorScheme.onSurface, CircleShape)
                                else Modifier
                            )
                            .clickable { colorIndex = idx },
                        contentAlignment = Alignment.Center
                    ) {
                        if (selected) {
                            Icon(Icons.Rounded.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(20.dp))
                        }
                    }
                }
            }

            Spacer(Modifier.height(4.dp))

            Button(
                onClick = {
                    val uid = normalizedUid ?: return@Button
                    val finalName = name.trim().ifBlank { "門禁卡 ${uid.takeLast(5)}" }
                    val card = (existingCard ?: NfcCard(name = finalName, uid = uid)).copy(
                        name = finalName,
                        uid = uid,
                        colorIndex = colorIndex,
                        iconKey = iconKey
                    )
                    onSave(card)
                },
                enabled = canSave,
                shape = RoundedCornerShape(24.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp)
            ) {
                Text(
                    text = if (existingCard == null) "儲存並同步至手錶" else "更新卡片",
                    style = MaterialTheme.typography.titleMedium
                )
            }
        }
    }
}
