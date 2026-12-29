package com.pixel.nfccard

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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Contactless
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material.icons.rounded.Train
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pixel.nfccard.shared.model.NfcCard
import com.pixel.nfccard.shared.root.EmulationResult
import com.pixel.nfccard.shared.root.NfcEmulationEngine
import com.pixel.nfccard.shared.storage.CardRepository
import com.pixel.nfccard.ui.theme.ExpressiveCardPalettes
import com.pixel.nfccard.ui.theme.MonoUidStyle
import com.pixel.nfccard.ui.theme.PixelNfcExpressiveTheme
import com.pixel.nfccard.xposed.WalletHookPrefsSync
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Translucent Material 3 Expressive overlay sheet triggered when tapping the custom
 * access-card pass inside Google Wallet (via LSPosed WalletPassHook).
 * Switches the emulated UID in the background without leaving Google Wallet.
 */
class QuickSwitchActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val repo = CardRepository(this)
        val targetCardId = intent?.getStringExtra(EXTRA_TARGET_CARD_ID)

        setContent {
            PixelNfcExpressiveTheme {
                QuickSwitchSheet(
                    cards = repo.cards.value,
                    initialActiveCardId = repo.activeCardId.value,
                    autoSelectCardId = targetCardId,
                    onCardActivated = { cardId ->
                        repo.setActiveCardId(cardId)
                        WalletHookPrefsSync.sync(this, repo.cards.value, cardId)
                        vibrateSuccess()
                    },
                    onDismiss = {
                        finish()
                        @Suppress("DEPRECATION")
                        overridePendingTransition(0, 0)
                    }
                )
            }
        }
    }

    companion object {
        const val EXTRA_TARGET_CARD_ID = "target_card_id"
    }

    private fun vibrateSuccess() {
        runCatching {
            val vm = getSystemService(VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator?.vibrate(
                VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK)
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun QuickSwitchSheet(
    cards: List<NfcCard>,
    initialActiveCardId: String?,
    autoSelectCardId: String?,
    onCardActivated: (String?) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()

    var activeId by remember { mutableStateOf(initialActiveCardId) }
    var isMounted by remember { mutableStateOf(initialActiveCardId != null) }
    var isBusy by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        val status = NfcEmulationEngine.inspectStatus()
        isMounted = status.isBindMounted
        if (status.isBindMounted && status.activeUid != null) {
            activeId = cards.firstOrNull { it.uid.equals(status.activeUid, ignoreCase = true) }?.id
        } else {
            activeId = null
        }

        // If launched by tapping a specific access card tile on Google Wallet home screen,
        // automatically activate that card if it's not already active!
        if (!autoSelectCardId.isNullOrBlank()) {
            val target = cards.firstOrNull { it.id == autoSelectCardId }
            if (target != null && !(isMounted && activeId == target.id)) {
                isBusy = true
                statusText = "正在切換至「${target.name}」…"
                when (val res = NfcEmulationEngine.activateCard(target)) {
                    is EmulationResult.Success -> {
                        activeId = target.id
                        isMounted = true
                        onCardActivated(target.id)
                        statusText = "已切換：${target.name}（${target.uid}）"
                        delay(450)
                        onDismiss()
                    }
                    is EmulationResult.Failure -> {
                        statusText = res.reason
                        isBusy = false
                    }
                }
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = { if (!isBusy) onDismiss() },
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "門禁卡快速切換",
                        style = MaterialTheme.typography.headlineSmall
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            Icons.Rounded.Train,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = MaterialTheme.colorScheme.tertiary
                        )
                        Text(
                            text = "背景 Bind Mount · FeliCa 共存",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                if (isMounted) {
                    FilledTonalButton(
                        onClick = {
                            if (isBusy) return@FilledTonalButton
                            scope.launch {
                                isBusy = true
                                statusText = "正在停止模擬並還原原廠設定…"
                                when (val res = NfcEmulationEngine.restoreOriginal()) {
                                    is EmulationResult.Success -> {
                                        activeId = null
                                        isMounted = false
                                        onCardActivated(null)
                                        statusText = "已停止模擬"
                                        delay(450)
                                        onDismiss()
                                    }
                                    is EmulationResult.Failure -> {
                                        statusText = res.reason
                                        isBusy = false
                                    }
                                }
                            }
                        },
                        enabled = !isBusy,
                        shape = RoundedCornerShape(20.dp)
                    ) {
                        Icon(Icons.Rounded.StopCircle, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("停止")
                    }
                }
            }

            AnimatedVisibility(visible = isBusy || statusText != null) {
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
                            text = statusText ?: "切換中…",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        if (isBusy) {
                            LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }

            if (cards.isEmpty()) {
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "尚未新增門禁卡，請先打開「Pixel NFC 門禁卡」App 感應新增卡片。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(20.dp)
                    )
                }
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    items(cards, key = { it.id }) { card ->
                        val isActive = isMounted && activeId == card.id
                        val (start, end) = ExpressiveCardPalettes[card.colorIndex.coerceIn(0, ExpressiveCardPalettes.lastIndex)]

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(
                                    if (isActive) Modifier.border(
                                        2.5.dp,
                                        MaterialTheme.colorScheme.primary,
                                        RoundedCornerShape(24.dp)
                                    ) else Modifier
                                )
                                .clip(RoundedCornerShape(24.dp))
                                .background(Brush.linearGradient(listOf(start, end)))
                                .clickable(enabled = !isBusy) {
                                    scope.launch {
                                        isBusy = true
                                        statusText = "正在切換至「${card.name}」…"
                                        when (val res = NfcEmulationEngine.activateCard(card)) {
                                            is EmulationResult.Success -> {
                                                activeId = card.id
                                                isMounted = true
                                                onCardActivated(card.id)
                                                statusText = "已切換：${card.name}（${card.uid}）"
                                                delay(450)
                                                onDismiss()
                                            }
                                            is EmulationResult.Failure -> {
                                                statusText = res.reason
                                                isBusy = false
                                            }
                                        }
                                    }
                                }
                                .padding(horizontal = 18.dp, vertical = 16.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(38.dp)
                                        .clip(CircleShape)
                                        .background(Color.White.copy(alpha = 0.22f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        Icons.Rounded.Contactless,
                                        contentDescription = null,
                                        tint = Color.White,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }
                                Column {
                                    Text(
                                        text = card.name,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = Color.White
                                    )
                                    Text(
                                        text = card.uid,
                                        style = MonoUidStyle.copy(fontSize = 13.sp),
                                        color = Color.White.copy(alpha = 0.9f)
                                    )
                                }
                            }

                            if (isActive) {
                                Icon(
                                    Icons.Rounded.CheckCircle,
                                    contentDescription = "模擬中",
                                    tint = Color.White,
                                    modifier = Modifier.size(26.dp)
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(2.dp))
        }
    }
}
