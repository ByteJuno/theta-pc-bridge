package io.github.bytejuno.theta.plugin.pcbridge

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.bytejuno.thetacore.sdk.ui.ThetaCard
import io.github.bytejuno.thetacore.sdk.ui.ThetaDivider
import io.github.bytejuno.thetacore.sdk.ui.ThetaHintText
import io.github.bytejuno.thetacore.sdk.ui.ThetaLinkRow
import io.github.bytejuno.thetacore.sdk.ui.ThetaSectionTitle
import io.github.bytejuno.thetacore.sdk.ui.ThetaStatusBadge
import io.github.bytejuno.thetacore.sdk.ui.ThetaSwitchRow
import io.github.bytejuno.thetacore.sdk.ui.ThetaUi

/**
 * Thin plugin-local aliases over Theta SDK's unified ThetaUi components so PC Bridge
 * automatically inherits Miuix / Material 3 Expressive styling, AMOLED surfaces,
 * frosted headers, and haptics from the host.
 */
@Composable
internal fun MiuixCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) = ThetaCard(modifier = modifier, content = content)

@Composable
internal fun MiuixSectionTitle(text: String) = ThetaSectionTitle(text = text)

@Composable
internal fun MiuixHintText(text: String) = ThetaHintText(text = text)

@Composable
internal fun MiuixDivider(insetStart: Dp = ThetaUi.tokens.pageInset) =
    ThetaDivider(insetStart = insetStart)

@Composable
internal fun MiuixStatusBadge(
    label: String,
    positive: Boolean = false,
    danger: Boolean = false,
) {
    if (!danger) {
        ThetaStatusBadge(label = label, positive = positive)
        return
    }
    val tokens = ThetaUi.tokens
    Surface(shape = tokens.statusShape, color = tokens.errorContainer) {
        Box(modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = tokens.onErrorContainer,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
internal fun MiuixArrowRow(
    title: String,
    summary: String? = null,
    valueText: String? = null,
    valueColor: Color = ThetaUi.tokens.onSurfaceVariant,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    ThetaLinkRow(
        title = title,
        onClick = onClick,
        summary = summary,
        enabled = enabled,
        trailingContent = if (!valueText.isNullOrBlank()) {
            {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = valueText,
                        style = MaterialTheme.typography.labelMedium,
                        color = valueColor,
                        maxLines = 1,
                        softWrap = false,
                    )
                    Text(
                        text = "›",
                        style = MaterialTheme.typography.titleMedium,
                        color = ThetaUi.tokens.onSurfaceVariant.copy(alpha = 0.6f),
                    )
                }
            }
        } else {
            null
        },
    )
}

@Composable
internal fun MiuixSwitchRow(
    title: String,
    summary: String? = null,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) = ThetaSwitchRow(
    title = title,
    checked = checked,
    onCheckedChange = onCheckedChange,
    subtitle = summary,
    enabled = enabled,
)
