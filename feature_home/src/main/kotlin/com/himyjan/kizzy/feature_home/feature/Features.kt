/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * Features.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *****************************************************************
 *
 */

package com.himyjan.kizzy.feature_home.feature

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import com.himyjan.kizzy.ui.frosted.components.FrostedAlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.RichTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Switch
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.himyjan.kizzy.preference.RpcInstance
import com.himyjan.kizzy.resources.R
import com.himyjan.kizzy.ui.components.KSwitch

/**
 * Renders a list of [HomeFeature] cards, an "Add RPC" action card, and a dialog
 * for creating new RPC instance clones.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun Features(
    homeItems: List<HomeFeature> = emptyList(),
    instances: List<RpcInstance> = emptyList(),
    onValueUpdate: (Int) -> Unit = {},
    onAddInstance: (RpcInstance) -> Unit = {},
    onDeleteInstance: (String) -> Unit = {},
    onReorder: (List<RpcInstance>) -> Unit = {},
) {
    val uriHandler = LocalUriHandler.current

    var showAddRpcDialog by remember { mutableStateOf(false) }
    var selectedRpcType by remember { mutableStateOf<String?>(null) }

    val mediaRpcLabel = stringResource(R.string.media_rpc)
    val manualRpcLabel = stringResource(R.string.manual_rpc)
    val customRpcLabel = stringResource(R.string.custom_rpc)
    val learnMoreText = stringResource(R.string.learn_more)

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        homeItems.forEachIndexed { idx, item ->
            val isBuiltIn = !item.isDeletable

            // Built-in items stay anchored; only user-created clone items can move up/down.
            val canMoveUp = !isBuiltIn && idx > 0 && homeItems[idx - 1].isDeletable
            val canMoveDown = !isBuiltIn && idx < homeItems.lastIndex && homeItems[idx + 1].isDeletable

            val moveItemBy: (Int) -> Unit = { delta ->
                val updatedInstances = instances.toMutableList()
                val currentIdx = updatedInstances.indexOfFirst { it.id == item.instanceId }
                val targetIdx = currentIdx + delta
                if (currentIdx >= 0 && targetIdx in updatedInstances.indices) {
                    val moved = updatedInstances.removeAt(currentIdx)
                    updatedInstances.add(targetIdx, moved)
                    onReorder(updatedInstances)
                }
            }

            val deleteAction: () -> Unit = {
                item.onDelete()
                onDeleteInstance(item.instanceId)
            }

            val toggleAction: () -> Unit = {
                item.onCheckedChange(!item.isChecked)
                onValueUpdate(idx)
            }

            val card: @Composable () -> Unit = {
                FeatureCard(
                    feature = item,
                    onToggle = toggleAction,
                    onDelete = deleteAction,
                    isDeletable = item.isDeletable,
                    canMoveUp = canMoveUp,
                    canMoveDown = canMoveDown,
                    onMoveUp = { moveItemBy(-1) },
                    onMoveDown = { moveItemBy(1) },
                )
            }

            if (item.tooltipText.isNotBlank()) {
                TooltipBox(
                    positionProvider = TooltipDefaults.rememberTooltipPositionProvider(
                        positioning = TooltipAnchorPosition.Above,
                    ),
                    state = rememberTooltipState(),
                    tooltip = {
                        RichTooltip(
                            title = {
                                Text(item.title, style = MaterialTheme.typography.titleMedium)
                            },
                            text = { Text(item.tooltipText) },
                            action = {
                                if (item.featureDocsLink.isNotBlank()) {
                                    TextButton(onClick = { uriHandler.openUri(item.featureDocsLink) }) {
                                        Text(text = learnMoreText)
                                    }
                                }
                            },
                        )
                    },
                    content = card,
                )
            } else {
                card()
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            FeatureCard(
                feature = HomeFeature(
                    title = "Add RPC",
                    icon = R.drawable.ic_home_add_rpc,
                    route = null,
                    isChecked = false,
                    showSwitch = false,
                    isAddButton = true,
                    tooltipText = "Add a new RPC instance (Media, Manual, or Custom)",
                ),
                onToggle = {},
                onDelete = {},
                isDeletable = false,
                canMoveUp = false,
                canMoveDown = false,
                onMoveUp = {},
                onMoveDown = {},
                onClick = { showAddRpcDialog = true },

            )
        }
    }

    if (showAddRpcDialog) {
        val dismissAddDialog = {
            showAddRpcDialog = false
            selectedRpcType = null
        }

        FrostedAlertDialog(
            onDismissRequest = dismissAddDialog,
            title = { Text(text = stringResource(R.string.home_add_rpc)) },
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(R.string.add_rpc_select_type),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    RpcTypeRow("media_rpc", mediaRpcLabel, selectedRpcType) { selectedRpcType = it }
                    RpcTypeRow("manual_rpc", manualRpcLabel, selectedRpcType) { selectedRpcType = it }
                    RpcTypeRow("custom_rpc", customRpcLabel, selectedRpcType) { selectedRpcType = it }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = selectedRpcType != null,
                    onClick = {
                        val type = selectedRpcType ?: return@TextButton
                        dismissAddDialog()
                        val label = when (type) {
                            "media_rpc" -> mediaRpcLabel
                            "manual_rpc" -> manualRpcLabel
                            "custom_rpc" -> customRpcLabel
                            else -> type
                        }
                        onAddInstance(
                            RpcInstance(
                                id = RpcInstance.newId(type),
                                type = type,
                                label = label,
                            ),
                        )
                    },
                ) {
                    Text(text = stringResource(android.R.string.ok))
                }
            },
            dismissButton = {
                TextButton(onClick = dismissAddDialog) {
                    Text(text = stringResource(android.R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun RpcTypeRow(
    type: String,
    label: String,
    selectedRpcType: String?,
    onSelect: (String) -> Unit,
) {
    val isSelected = selectedRpcType == type
    val iconRes = when (type) {
        "media_rpc" -> R.drawable.ic_media_rpc
        "manual_rpc" -> R.drawable.ic_manual_rpc
        "custom_rpc" -> R.drawable.ic_custom_rpc
        else -> R.drawable.ic_home_add_rpc
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onSelect(type) }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = ImageVector.vectorResource(iconRes),
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = if (isSelected) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.weight(1f))
        if (isSelected) {
            Text(text = "✓", color = MaterialTheme.colorScheme.primary)
        }
    }
    HorizontalDivider(modifier = Modifier.fillMaxWidth())
}

@Composable
private fun FeatureCard(
    feature: HomeFeature,
    onToggle: () -> Unit,
    onDelete: () -> Unit,
    isDeletable: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onClick: () -> Unit = {},
) {
    val containerColor = if (feature.isChecked) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.secondaryContainer
    }
    val contentColor = if (feature.isChecked) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSecondaryContainer
    }

    val brush = remember(containerColor) {
        Brush.linearGradient(
            listOf(
                containerColor,
                containerColor.copy(alpha = 0.8f),
                containerColor.copy(alpha = 0.6f),
            ),
        )
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .height(84.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(brush = brush)
            .clickable {
                if (feature.isAddButton) {
                    onClick()
                } else {
                    feature.route?.let { feature.onClick(it) }
                }
            }
            .padding(start = 22.dp, end = 18.dp, top = 16.dp, bottom = 16.dp),
    ) {
        Icon(
            painter = painterResource(id = feature.icon),
            contentDescription = null,
            modifier = Modifier.size(40.dp),
        )
        Spacer(modifier = Modifier.width(20.dp))
        Text(
            text = feature.title,
            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.W500),
            color = contentColor,
            modifier = Modifier.weight(1f),
        )
        if (feature.showSwitch) {
            Spacer(modifier = Modifier.width(12.dp))
            if (feature.isSwitching) {
                // Show loading indicator while RPC start/stop is in progress.
                CircularWavyProgressIndicator(
                    modifier = Modifier.size(20.dp).padding(start = 12.dp),
                )
            } else {
                Switch(
                    checked = feature.isChecked,
                    onCheckedChange = { onToggle() },
                    modifier = Modifier.padding(start = 12.dp),
                )
            }
        }
        if (isDeletable && !feature.isAddButton) {
            Spacer(modifier = Modifier.width(12.dp))
            Column(
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (canMoveUp) {
                    IconButton(
                        onClick = onMoveUp,
                        modifier = Modifier.size(32.dp),
                    ) {
                        Text(text = "\u2191")
                    }
                }
                if (canMoveDown) {
                    IconButton(
                        onClick = onMoveDown,
                        modifier = Modifier.size(32.dp),
                    ) {
                        Text(text = "\u2193")
                    }
                }
            }
            Spacer(modifier = Modifier.width(12.dp))
            IconButton(
                onClick = onDelete,
                modifier = Modifier.size(36.dp),
            ) {
                Text(text = "\u2716", color = MaterialTheme.colorScheme.error)
            }
        }
    }
}