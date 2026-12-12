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
import androidx.compose.material.icons.rounded.AddCircleOutline
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.model.ClickRule
import com.example.ui.theme.MonoChipTextStyle

private val COOLDOWN_PRESETS_MS = listOf(1000L, 3000L, 5000L)

@Composable
fun AddRuleDialog(
    onDismiss: () -> Unit,
    onSaveRule: (name: String, triggerText: String, actionText: String, cooldownMs: Long) -> Unit,
) {
    var name by rememberSaveable { mutableStateOf("") }
    var triggerText by rememberSaveable { mutableStateOf("") }
    var actionText by rememberSaveable { mutableStateOf("") }
    var cooldownInput by rememberSaveable {
        mutableStateOf(ClickRule.DEFAULT_COOLDOWN_MS.toString())
    }
    var attemptedSubmit by rememberSaveable { mutableStateOf(false) }

    val parsedCooldown = cooldownInput.trim().toLongOrNull()
    val isCooldownValid =
        parsedCooldown != null &&
            parsedCooldown in ClickRule.MIN_COOLDOWN_MS..ClickRule.MAX_COOLDOWN_MS
    val isActionValid = actionText.isNotBlank()

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("add_rule_dialog"),
        icon = {
            Icon(
                imageVector = Icons.Rounded.AddCircleOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
        },
        title = {
            Text(
                text = stringResource(R.string.dialog_add_rule_title),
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
                    placeholder = { Text(stringResource(R.string.field_rule_name_placeholder)) },
                    singleLine = true,
                    keyboardOptions =
                        KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                    modifier = Modifier.fillMaxWidth().testTag("rule_name_input"),
                )

                OutlinedTextField(
                    value = triggerText,
                    onValueChange = { triggerText = it },
                    label = { Text(stringResource(R.string.field_trigger_text)) },
                    placeholder = { Text(stringResource(R.string.field_trigger_text_placeholder)) },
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
                    modifier = Modifier.fillMaxWidth().testTag("rule_trigger_input"),
                )

                OutlinedTextField(
                    value = actionText,
                    onValueChange = { actionText = it },
                    label = { Text(stringResource(R.string.field_action_text)) },
                    placeholder = { Text(stringResource(R.string.field_action_text_placeholder)) },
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
                    modifier = Modifier.fillMaxWidth().testTag("rule_action_input"),
                )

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
                    modifier = Modifier.fillMaxWidth().testTag("rule_cooldown_input"),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    COOLDOWN_PRESETS_MS.forEach { preset ->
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
                            modifier = Modifier.testTag("cooldown_preset_$preset"),
                        )
                    }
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
                                if (trimmedTrigger.isNotEmpty()) {
                                    "$trimmedTrigger → $trimmedAction"
                                } else {
                                    "→ $trimmedAction"
                                }
                            }
                        onSaveRule(
                            effectiveName,
                            trimmedTrigger,
                            trimmedAction,
                            cooldown,
                        )
                    }
                },
                modifier = Modifier.heightIn(min = 48.dp).testTag("save_rule_button"),
            ) {
                Text(stringResource(R.string.action_save_rule))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp).testTag("cancel_rule_button"),
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}
