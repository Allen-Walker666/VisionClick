package com.example.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.model.ClickRule
import com.example.ui.theme.MonoChipTextStyle
import kotlin.math.roundToInt

private val EDIT_COOLDOWN_PRESETS_MS = listOf(1000L, 3000L, 5000L)

@Composable
fun EditRuleDialog(
    rule: ClickRule,
    onDismiss: () -> Unit,
    onSaveRule: (ClickRule) -> Unit,
    onResetGateZones: () -> Unit = {},
) {
    var name by rememberSaveable(rule.id) { mutableStateOf(rule.name) }
    var triggerText by rememberSaveable(rule.id) { mutableStateOf(rule.triggerText) }
    var actionText by rememberSaveable(rule.id) { mutableStateOf(rule.actionText) }
    var cooldownInput by rememberSaveable(rule.id) { mutableStateOf(rule.cooldownMs.toString()) }
    var matchThreshold by rememberSaveable(rule.id) {
        mutableFloatStateOf(
            rule.matchThreshold.coerceIn(
                ClickRule.MIN_MATCH_THRESHOLD,
                ClickRule.MAX_MATCH_THRESHOLD,
            )
        )
    }
    var attemptedSubmit by rememberSaveable(rule.id) { mutableStateOf(false) }
    var gateFramesResetDone by rememberSaveable(rule.id) { mutableStateOf(false) }

    val parsedCooldown = cooldownInput.trim().toLongOrNull()
    val isCooldownValid =
        parsedCooldown != null &&
            parsedCooldown in ClickRule.MIN_COOLDOWN_MS..ClickRule.MAX_COOLDOWN_MS
    val isActionValid = rule.isTemplateRule || actionText.isNotBlank()

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("edit_rule_dialog"),
        icon = {
            Icon(
                imageVector = Icons.Rounded.Tune,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.secondary,
            )
        },
        title = {
            Text(
                text = stringResource(R.string.dialog_edit_rule_title),
                style = MaterialTheme.typography.titleLarge,
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.field_rule_name)) },
                    singleLine = true,
                    keyboardOptions =
                        KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                    modifier = Modifier.fillMaxWidth().testTag("edit_rule_name_input"),
                )

                OutlinedTextField(
                    value = triggerText,
                    onValueChange = { triggerText = it },
                    label = { Text(stringResource(R.string.field_trigger_text)) },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Rounded.Visibility,
                            contentDescription = null,
                        )
                    },
                    supportingText = {
                        Text(stringResource(R.string.field_trigger_text_hint))
                    },
                    singleLine = true,
                    keyboardOptions =
                        KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                    modifier = Modifier.fillMaxWidth().testTag("edit_rule_trigger_input"),
                )

                if (!rule.isTemplateRule) {
                    OutlinedTextField(
                        value = actionText,
                        onValueChange = { actionText = it },
                        label = { Text(stringResource(R.string.field_action_text)) },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Rounded.TouchApp,
                                contentDescription = null,
                            )
                        },
                        isError = attemptedSubmit && !isActionValid,
                        supportingText =
                            if (attemptedSubmit && !isActionValid) {
                                { Text(stringResource(R.string.error_field_required)) }
                            } else {
                                null
                            },
                        singleLine = true,
                        keyboardOptions =
                            KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                        modifier = Modifier.fillMaxWidth().testTag("edit_rule_action_input"),
                    )
                }

                if (rule.isTemplateRule) {
                    val thresholdPercent = (matchThreshold * 100f).roundToInt()
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.field_match_threshold_title),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text =
                                    stringResource(
                                        R.string.field_match_threshold_value,
                                        thresholdPercent,
                                    ),
                                style = MonoChipTextStyle,
                                color = MaterialTheme.colorScheme.secondary,
                            )
                        }

                        Slider(
                            value = matchThreshold,
                            onValueChange = { raw ->
                                matchThreshold = ((raw * 100f).roundToInt() / 100f)
                                    .coerceIn(
                                        ClickRule.MIN_MATCH_THRESHOLD,
                                        ClickRule.MAX_MATCH_THRESHOLD,
                                    )
                            },
                            valueRange = ClickRule.MIN_MATCH_THRESHOLD..ClickRule.MAX_MATCH_THRESHOLD,
                            steps = 44,
                            colors =
                                SliderDefaults.colors(
                                    thumbColor = MaterialTheme.colorScheme.secondary,
                                    activeTrackColor = MaterialTheme.colorScheme.secondary,
                                ),
                            modifier =
                                Modifier.fillMaxWidth().testTag("edit_rule_threshold_slider"),
                        )

                        Text(
                            text = stringResource(R.string.field_match_threshold_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                OutlinedTextField(
                    value = cooldownInput,
                    onValueChange = { raw -> cooldownInput = raw.filter { it.isDigit() }.take(5) },
                    label = { Text(stringResource(R.string.field_cooldown_ms)) },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Rounded.Timer,
                            contentDescription = null,
                        )
                    },
                    isError = attemptedSubmit && !isCooldownValid,
                    supportingText = {
                        Text(
                            text =
                                if (attemptedSubmit && !isCooldownValid) {
                                    stringResource(R.string.error_cooldown_invalid)
                                } else {
                                    stringResource(R.string.field_cooldown_hint)
                                }
                        )
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth().testTag("edit_rule_cooldown_input"),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    EDIT_COOLDOWN_PRESETS_MS.forEach { preset ->
                        val selected = parsedCooldown == preset
                        FilterChip(
                            selected = selected,
                            onClick = { cooldownInput = preset.toString() },
                            label = {
                                Text(
                                    text = stringResource(R.string.rule_cooldown_format, preset),
                                    style = MonoChipTextStyle,
                                )
                            },
                        )
                    }
                }

                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                )

                OutlinedButton(
                    onClick = {
                        onResetGateZones()
                        gateFramesResetDone = true
                    },
                    modifier =
                        Modifier.fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("edit_rule_reset_gate_frames_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.RestartAlt,
                        contentDescription = null,
                    )
                    Text(
                        text = stringResource(R.string.gate_card_reset_zones),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }

                if (gateFramesResetDone) {
                    Text(
                        text = stringResource(R.string.snackbar_gate_zones_reset),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    attemptedSubmit = true
                    val cooldown = parsedCooldown
                    if (
                        isActionValid &&
                            cooldown != null &&
                            cooldown in ClickRule.MIN_COOLDOWN_MS..ClickRule.MAX_COOLDOWN_MS
                    ) {
                        val trimmedTrigger = triggerText.trim()
                        val trimmedAction = actionText.trim()
                        val effectiveName =
                            name.trim().ifBlank {
                                if (rule.isTemplateRule) {
                                    rule.name
                                } else if (trimmedTrigger.isNotEmpty()) {
                                    "$trimmedTrigger → $trimmedAction"
                                } else {
                                    "→ $trimmedAction"
                                }
                            }
                        onSaveRule(
                            rule.copy(
                                name = effectiveName,
                                triggerText = trimmedTrigger,
                                actionText = if (rule.isTemplateRule) "" else trimmedAction,
                                cooldownMs = cooldown,
                                matchThreshold = matchThreshold,
                            )
                        )
                    }
                },
                modifier = Modifier.heightIn(min = 48.dp).testTag("edit_rule_save_button"),
            ) {
                Text(stringResource(R.string.action_save_rule))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp).testTag("edit_rule_cancel_button"),
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}
