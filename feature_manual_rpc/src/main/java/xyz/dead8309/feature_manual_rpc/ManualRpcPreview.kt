package xyz.dead8309.feature_manual_rpc

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.collectAsState
import com.himyjan.kizzy.feature_rpc_base.RpcManager
import com.himyjan.kizzy.feature_rpc_base.RpcManager.RpcType
import com.himyjan.kizzy.ui.components.RpcField
import com.himyjan.kizzy.ui.components.RpcFieldWithCompletions
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.himyjan.kizzy.data.rpc.Constants
import com.himyjan.kizzy.domain.model.rpc.RpcConfig
import com.himyjan.kizzy.resources.R
import com.himyjan.kizzy.feature_profile.ui.component.ActivityRow




private val DISCORD_BG = Color(0xFF313338)
private val DISCORD_CARD = Color(0xFF2B2D31)
private val DISCORD_TEXT = Color(0xFFDBDBDB)
private val DISCORD_SUBTEXT = Color(0xFFB5BAC1)

@Composable
fun ManualRpcPreview(
    state: UiState,
    modifier: Modifier = Modifier,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }

    val resolvedType = state.activityType.ifBlank { "0" }
    val headerLabel = remember(resolvedType) {
        Constants.ACTIVITY_TYPE.entries
            .firstOrNull { it.value.toString() == resolvedType }
            ?.key
            ?.uppercase()
            ?: "PLAYING A GAME"
    }

    val rpcConfig = RpcConfig(
        name = state.templateName.ifEmpty { "App Name" },
        details = state.templateDetails,
        state = state.templateState,
        type = resolvedType,
        largeImage = state.largeImage,
        smallImage = state.smallImage,
        largeText = state.albumName,
        smallText = state.playbackStatusText,
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(DISCORD_BG)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "PREVIEW",
                style = MaterialTheme.typography.labelSmall.copy(
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.sp,
                    color = DISCORD_SUBTEXT,
                ),
                modifier = Modifier.weight(1f)
            )
            Icon(
                imageVector = if (expanded) ImageVector.vectorResource(R.drawable.ic_keyboard_arrow_up) else ImageVector.vectorResource(R.drawable.ic_keyboard_arrow_down),
                contentDescription = null,
                tint = DISCORD_SUBTEXT,
            )
        }

        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(),
            exit = shrinkVertically(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(DISCORD_CARD)
                    .padding(bottom = 8.dp)
            ) {
                Text(
                    text = headerLabel,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.8.sp,
                        color = DISCORD_TEXT,
                        fontSize = 11.sp,
                    ),
                    modifier = Modifier.padding(start = 20.dp, top = 12.dp, bottom = 4.dp)
                )
                ActivityRow(
                    rpcConfig = rpcConfig,
                    showTs = false,
                    special = null,
                )
            }
        }

        Spacer(modifier = Modifier.height(4.dp))
    }
}

@Preview(name = "ManualRpcPreview")
@Composable
fun ManualRpcPreviewPreview() {
    ManualRpcPreview(
        state = UiState(
            templateName = "Discord",
            templateDetails = "Listening to Spotify",
            templateState = "Lo-fi Beats",
        ),
        modifier = Modifier.fillMaxWidth(),
    )
}
