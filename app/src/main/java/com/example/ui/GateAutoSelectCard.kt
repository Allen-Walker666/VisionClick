package com.example.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.theme.GateTierDiamondColor
import com.example.ui.theme.GateTierGoldColor
import com.example.ui.theme.GateTierOrangeColor
import com.example.ui.theme.GateTierPurpleColor
import com.example.ui.theme.MonoChipTextStyle
import com.example.vision.GateConfig
import com.example.vision.GateTier
import kotlin.math.roundToInt

private const val SLIDER_MIN_COOLDOWN_MS = 500f
private const val SLIDER_MAX_COOLDOWN_MS = 10_000f
private const val COOLDOWN_STEP_MS = 500L

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GateAutoSelectCard(
    gateConfig: GateConfig,
    onToggleEnabled: (Boolean) -> Unit,
    onCooldownChange: (Long) -> Unit,
    onResetZones: () -> Unit,
) {
    val cardAlpha by
        animateFloatAsState(
            targetValue = if (gateConfig.isEnabled) 1f else 0.72f,
            animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
            label = "gate_card_alpha",
        )
    val borderColor by
        animateColorAsState(
            targetValue =
                if (gateConfig.isEnabled) {
                    MaterialTheme.colorScheme.tertiary.copy(alpha = 0.45f)
                } else {
                    MaterialTheme.colorScheme.outlineVariant
                },
            label = "gate_card_border",
        )

    var sliderCooldown by
        remember(gateConfig.cooldownMs) {
            mutableFloatStateOf(
                gateConfig.cooldownMs.toFloat().coerceIn(SLIDER_MIN_COOLDOWN_MS, SLIDER_MAX_COOLDOWN_MS)
            )
        }

    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, borderColor),
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth().alpha(cardAlpha).testTag("gate_auto_select_card"),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.15f),
                    modifier = Modifier.size(42.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.AutoAwesome,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }

                Text(
                    text = stringResource(R.string.gate_card_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )

                Switch(
                    checked = gateConfig.isEnabled,
                    onCheckedChange = onToggleEnabled,
                    modifier = Modifier.testTag("gate_auto_switch"),
                )
            }

            // Rank priority visual strip: Фиолетовые < Золотые < Оранжевые < Бриллиантовые
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        GateRankBadge(label = GateTier.PURPLE.displayName, dotColor = GateTierPurpleColor)
                        GateRankChevron()
                        GateRankBadge(label = GateTier.GOLD.displayName, dotColor = GateTierGoldColor)
                        GateRankChevron()
                        GateRankBadge(label = GateTier.ORANGE.displayName, dotColor = GateTierOrangeColor)
                        GateRankChevron()
                        GateRankBadge(label = GateTier.DIAMOND.displayName, dotColor = GateTierDiamondColor)
                    }
                    Text(
                        text = stringResource(R.string.gate_card_rank_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // Cooldown configuration
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Timer,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.tertiary,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = stringResource(R.string.gate_card_cooldown_label),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = {
                                val next =
                                    (gateConfig.cooldownMs - COOLDOWN_STEP_MS).coerceAtLeast(
                                        GateConfig.MIN_COOLDOWN_MS
                                    )
                                onCooldownChange(next)
                            },
                            enabled = gateConfig.cooldownMs > GateConfig.MIN_COOLDOWN_MS,
                            modifier =
                                Modifier.minimumInteractiveComponentSize()
                                    .testTag("gate_cooldown_minus_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Remove,
                                contentDescription = stringResource(R.string.gate_card_decrease_cooldown_cd),
                                modifier = Modifier.size(18.dp),
                            )
                        }

                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.14f),
                        ) {
                            Text(
                                text =
                                    stringResource(
                                        R.string.gate_card_cooldown_value,
                                        sliderCooldown.roundToInt(),
                                    ),
                                style = MonoChipTextStyle,
                                color = MaterialTheme.colorScheme.tertiary,
                                modifier =
                                    Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                        .testTag("gate_cooldown_value_text"),
                            )
                        }

                        IconButton(
                            onClick = {
                                val next =
                                    (gateConfig.cooldownMs + COOLDOWN_STEP_MS).coerceAtMost(
                                        GateConfig.MAX_COOLDOWN_MS
                                    )
                                onCooldownChange(next)
                            },
                            enabled = gateConfig.cooldownMs < GateConfig.MAX_COOLDOWN_MS,
                            modifier =
                                Modifier.minimumInteractiveComponentSize()
                                    .testTag("gate_cooldown_plus_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Add,
                                contentDescription = stringResource(R.string.gate_card_increase_cooldown_cd),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }

                Slider(
                    value = sliderCooldown,
                    onValueChange = { raw ->
                        val snapped = ((raw / COOLDOWN_STEP_MS).roundToInt() * COOLDOWN_STEP_MS).toFloat()
                        sliderCooldown = snapped.coerceIn(SLIDER_MIN_COOLDOWN_MS, SLIDER_MAX_COOLDOWN_MS)
                    },
                    onValueChangeFinished = { onCooldownChange(sliderCooldown.roundToInt().toLong()) },
                    valueRange = SLIDER_MIN_COOLDOWN_MS..SLIDER_MAX_COOLDOWN_MS,
                    steps = 18,
                    colors =
                        SliderDefaults.colors(
                            thumbColor = MaterialTheme.colorScheme.tertiary,
                            activeTrackColor = MaterialTheme.colorScheme.tertiary,
                        ),
                    modifier = Modifier.fillMaxWidth().testTag("gate_cooldown_slider"),
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            // Calibrated zones footer & tip
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text =
                            stringResource(
                                R.string.gate_card_zones_summary,
                                (gateConfig.leftGateRect.left * 100f).roundToInt(),
                                (gateConfig.leftGateRect.right * 100f).roundToInt(),
                                (gateConfig.rightGateRect.left * 100f).roundToInt(),
                                (gateConfig.rightGateRect.right * 100f).roundToInt(),
                            ),
                        style = MonoChipTextStyle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = stringResource(R.string.gate_card_calibration_tip),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                TextButton(
                    onClick = onResetZones,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    modifier =
                        Modifier.minimumInteractiveComponentSize()
                            .testTag("gate_reset_zones_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.RestartAlt,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = stringResource(R.string.gate_card_reset_zones),
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(start = 4.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun GateRankBadge(label: String, dotColor: Color) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(dotColor))
        Text(
            text = label,
            style = MonoChipTextStyle,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun GateRankChevron() {
    Text(
        text = "<",
        style = MonoChipTextStyle,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
