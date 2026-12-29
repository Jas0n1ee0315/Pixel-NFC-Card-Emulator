package com.pixel.nfccard.wear.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Contactless
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TitleCard

@Composable
fun WearScreen(viewModel: WearViewModel) {
    val state by viewModel.uiState.collectAsState()
    val listState = rememberScalingLazyListState()
    val isSimulating = state.status?.isBindMounted == true && state.status?.activeUid != null

    MaterialTheme {
        AppScaffold {
            ScreenScaffold(
                scrollState = listState,
                edgeButton = {
                    if (isSimulating) {
                        EdgeButton(
                            onClick = { viewModel.stopEmulation() },
                            enabled = !state.isBusy
                        ) {
                            Icon(
                                Icons.Rounded.StopCircle,
                                contentDescription = "停止模擬",
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text("停止模擬")
                        }
                    } else {
                        EdgeButton(
                            onClick = { viewModel.syncFromPhone() },
                            enabled = !state.isBusy
                        ) {
                            Icon(
                                Icons.Rounded.Sync,
                                contentDescription = "從手機同步",
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text("同步手機")
                        }
                    }
                }
            ) { contentPadding ->
                ScalingLazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    state = listState,
                    contentPadding = PaddingValues(
                        top = contentPadding.calculateTopPadding() + 8.dp,
                        bottom = contentPadding.calculateBottomPadding() + 24.dp,
                        start = 10.dp,
                        end = 10.dp
                    ),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    item {
                        ListHeader {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(
                                    text = "NFC 門禁卡",
                                    style = MaterialTheme.typography.titleMedium
                                )
                                val sub = when {
                                    state.isBusy -> state.bannerMessage ?: "處理中…"
                                    isSimulating -> "模擬中 ${state.status?.activeUid}"
                                    state.status?.hasRoot == false -> "需要 Root 權限"
                                    else -> "FeliCa 共存 · 點擊切換"
                                }
                                Text(
                                    text = sub,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (isSimulating) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }

                    if (state.isBusy) {
                        item {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 8.dp),
                                horizontalArrangement = Arrangement.Center
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(28.dp))
                            }
                        }
                    }

                    if (state.cards.isEmpty()) {
                        item {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = "尚無同步門禁卡\n請先在手機端感應新增",
                                    style = MaterialTheme.typography.bodySmall,
                                    textAlign = TextAlign.Center,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                FilledTonalButton(
                                    onClick = { viewModel.syncFromPhone() },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("立即同步")
                                }
                            }
                        }
                    } else {
                        items(state.cards, key = { it.id }) { card ->
                            val isActive = state.activeCardId == card.id && isSimulating
                            TitleCard(
                                onClick = { viewModel.toggleCard(card) },
                                enabled = !state.isBusy,
                                title = {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        if (isActive) {
                                            Icon(
                                                imageVector = Icons.Rounded.Contactless,
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                        Text(
                                            text = card.name,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                },
                                colors = if (isActive) {
                                    CardDefaults.cardColors(
                                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                        titleColor = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                } else {
                                    CardDefaults.cardColors()
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = card.uid,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 13.sp
                                )
                                if (isActive) {
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        text = "● 模擬中（再點一次停止）",
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
