package com.example.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.theme.MonoChipTextStyle
import com.example.vlm.VlmConfig

/**
 * UI state for the manual "Тест запроса VLM" connectivity probe.
 */
sealed interface VlmTestUiState {
    data object Idle : VlmTestUiState

    data object Testing : VlmTestUiState

    data class Success(val message: String) : VlmTestUiState

    data class Error(val message: String) : VlmTestUiState
}

/**
 * UI state for fetching available Google Gemini models via the configured API key.
 */
data class VlmModelsUiState(
    val isLoading: Boolean = false,
    val models: List<String> = emptyList(),
    val errorMessage: String? = null,
    val hasLoaded: Boolean = false,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VlmSettingsCard(
    vlmConfig: VlmConfig,
    testState: VlmTestUiState,
    modelsState: VlmModelsUiState,
    onToggleUseVlm: (Boolean) -> Unit,
    onProviderChange: (String) -> Unit,
    onApiKeyChange: (String) -> Unit,
    onModelNameChange: (String) -> Unit,
    onSelectModelPreset: (String) -> Unit,
    onFetchAvailableModels: () -> Unit,
    onEndpointChange: (String) -> Unit,
    onSystemPromptChange: (String) -> Unit,
    onResetPrompt: () -> Unit,
    onTestConnection: () -> Unit,
) {
    var apiKeyVisible by rememberSaveable { mutableStateOf(false) }

    val borderColor by
        animateColorAsState(
            targetValue =
                if (vlmConfig.useVlmMode) {
                    MaterialTheme.colorScheme.secondary.copy(alpha = 0.45f)
                } else {
                    MaterialTheme.colorScheme.outlineVariant
                },
            label = "vlm_card_border",
        )

    val modeTint =
        if (vlmConfig.useVlmMode) {
            MaterialTheme.colorScheme.secondary
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        }

    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, borderColor),
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth().testTag("vlm_settings_card"),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = modeTint.copy(alpha = 0.14f),
                    modifier = Modifier.size(44.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.AutoAwesome,
                            contentDescription = null,
                            tint = modeTint,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = stringResource(R.string.vlm_card_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text =
                            stringResource(
                                if (vlmConfig.useVlmMode) {
                                    R.string.vlm_mode_vlm_label
                                } else {
                                    R.string.vlm_mode_local_label
                                }
                            ),
                        style = MonoChipTextStyle,
                        color = modeTint,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Switch(
                    checked = vlmConfig.useVlmMode,
                    onCheckedChange = onToggleUseVlm,
                    modifier = Modifier.testTag("vlm_mode_switch"),
                )
            }

            AnimatedVisibility(
                visible = !vlmConfig.useVlmMode,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically(),
            ) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.vlm_mode_local_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    )
                }
            }

            AnimatedVisibility(
                visible = vlmConfig.useVlmMode,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically(),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
                    )

                    // Provider selector
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = stringResource(R.string.vlm_provider_label),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilterChip(
                                selected = vlmConfig.isGemini,
                                onClick = { onProviderChange(VlmConfig.PROVIDER_GEMINI) },
                                label = {
                                    Text(
                                        text = stringResource(R.string.vlm_provider_gemini),
                                        maxLines = 1,
                                    )
                                },
                                colors =
                                    FilterChipDefaults.filterChipColors(
                                        selectedContainerColor =
                                            MaterialTheme.colorScheme.secondary.copy(alpha = 0.20f),
                                        selectedLabelColor = MaterialTheme.colorScheme.secondary,
                                    ),
                                modifier =
                                    Modifier.weight(1f)
                                        .heightIn(min = 48.dp)
                                        .testTag("vlm_provider_gemini"),
                            )
                            FilterChip(
                                selected = !vlmConfig.isGemini,
                                onClick = {
                                    onProviderChange(VlmConfig.PROVIDER_OPENAI_COMPATIBLE)
                                },
                                label = {
                                    Text(
                                        text = stringResource(R.string.vlm_provider_openai),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                colors =
                                    FilterChipDefaults.filterChipColors(
                                        selectedContainerColor =
                                            MaterialTheme.colorScheme.secondary.copy(alpha = 0.20f),
                                        selectedLabelColor = MaterialTheme.colorScheme.secondary,
                                    ),
                                modifier =
                                    Modifier.weight(1f)
                                        .heightIn(min = 48.dp)
                                        .testTag("vlm_provider_openai"),
                            )
                        }
                    }

                    // Masked multi-key API Key field (up to 3 lines, comma or newline separated)
                    OutlinedTextField(
                        value = vlmConfig.apiKey,
                        onValueChange = onApiKeyChange,
                        label = { Text(stringResource(R.string.vlm_api_key_label)) },
                        placeholder = { Text(stringResource(R.string.vlm_api_key_placeholder)) },
                        supportingText = {
                            Text(
                                text = stringResource(R.string.vlm_api_key_supporting_hint),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        singleLine = false,
                        minLines = 1,
                        maxLines = 3,
                        visualTransformation =
                            if (apiKeyVisible) {
                                VisualTransformation.None
                            } else {
                                PasswordVisualTransformation()
                            },
                        trailingIcon = {
                            IconButton(
                                onClick = { apiKeyVisible = !apiKeyVisible },
                                modifier =
                                    Modifier.minimumInteractiveComponentSize()
                                        .testTag("vlm_api_key_visibility_toggle"),
                            ) {
                                Icon(
                                    imageVector =
                                        if (apiKeyVisible) {
                                            Icons.Rounded.VisibilityOff
                                        } else {
                                            Icons.Rounded.Visibility
                                        },
                                    contentDescription =
                                        stringResource(R.string.vlm_api_key_toggle_cd),
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth().testTag("vlm_api_key_input"),
                    )

                    // Model name + quick presets
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = vlmConfig.modelName,
                            onValueChange = onModelNameChange,
                            label = { Text(stringResource(R.string.vlm_model_label)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().testTag("vlm_model_input"),
                        )

                        Text(
                            text = stringResource(R.string.vlm_model_presets_label),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        Row(
                            modifier =
                                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            VlmConfig.MODEL_PRESETS.forEach { preset ->
                                val selected = vlmConfig.modelName.trim() == preset
                                FilterChip(
                                    selected = selected,
                                    onClick = { onSelectModelPreset(preset) },
                                    label = {
                                        Text(
                                            text = preset,
                                            style = MonoChipTextStyle,
                                            maxLines = 1,
                                        )
                                    },
                                    colors =
                                        FilterChipDefaults.filterChipColors(
                                            selectedContainerColor =
                                                MaterialTheme.colorScheme.primary.copy(
                                                    alpha = 0.18f
                                                ),
                                            selectedLabelColor = MaterialTheme.colorScheme.primary,
                                        ),
                                    modifier =
                                        Modifier.heightIn(min = 48.dp)
                                            .testTag("vlm_preset_$preset"),
                                )
                            }
                        }

                        // Live Google Gemini models fetcher button + selectable models list
                        OutlinedButton(
                            onClick = onFetchAvailableModels,
                            enabled = !modelsState.isLoading,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                            border =
                                BorderStroke(
                                    1.dp,
                                    MaterialTheme.colorScheme.secondary.copy(alpha = 0.45f),
                                ),
                            modifier =
                                Modifier.fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .testTag("vlm_fetch_models_button"),
                        ) {
                            if (modelsState.isLoading) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.secondary,
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = stringResource(R.string.vlm_models_loading),
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Rounded.CloudDownload,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.secondary,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = stringResource(R.string.vlm_action_fetch_models),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.secondary,
                                )
                            }
                        }

                        modelsState.errorMessage?.let { fetchError ->
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.error.copy(alpha = 0.14f),
                                border =
                                    BorderStroke(
                                        1.dp,
                                        MaterialTheme.colorScheme.error.copy(alpha = 0.35f),
                                    ),
                                modifier =
                                    Modifier.fillMaxWidth().testTag("vlm_models_error"),
                            ) {
                                Row(
                                    modifier =
                                        Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.WarningAmber,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Text(
                                        text = fetchError,
                                        style = MonoChipTextStyle,
                                        color = MaterialTheme.colorScheme.error,
                                        maxLines = 3,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }

                        if (modelsState.hasLoaded && modelsState.errorMessage == null) {
                            if (modelsState.models.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.vlm_models_empty),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                Surface(
                                    shape = MaterialTheme.shapes.small,
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                    border =
                                        BorderStroke(
                                            1.dp,
                                            MaterialTheme.colorScheme.outlineVariant,
                                        ),
                                    modifier =
                                        Modifier.fillMaxWidth().testTag("vlm_fetched_models_list"),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text =
                                                stringResource(
                                                    R.string.vlm_models_loaded_label,
                                                    modelsState.models.size,
                                                ),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.secondary,
                                        )
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            modelsState.models.forEach { fetchedModel ->
                                                val isSelected =
                                                    vlmConfig.modelName.trim() == fetchedModel
                                                FilterChip(
                                                    selected = isSelected,
                                                    onClick = { onSelectModelPreset(fetchedModel) },
                                                    label = {
                                                        Text(
                                                            text = fetchedModel,
                                                            style = MonoChipTextStyle,
                                                            maxLines = 1,
                                                        )
                                                    },
                                                    colors =
                                                        FilterChipDefaults.filterChipColors(
                                                            selectedContainerColor =
                                                                MaterialTheme.colorScheme.primary
                                                                    .copy(alpha = 0.20f),
                                                            selectedLabelColor =
                                                                MaterialTheme.colorScheme.primary,
                                                        ),
                                                    modifier =
                                                        Modifier.heightIn(min = 48.dp)
                                                            .testTag("vlm_fetched_$fetchedModel"),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Custom Endpoint
                    OutlinedTextField(
                        value = vlmConfig.customEndpoint,
                        onValueChange = onEndpointChange,
                        label = { Text(stringResource(R.string.vlm_endpoint_label)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("vlm_endpoint_input"),
                    )

                    // Connection test button + inline status
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(
                            onClick = onTestConnection,
                            enabled = testState !is VlmTestUiState.Testing,
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                            colors =
                                ButtonDefaults.filledTonalButtonColors(
                                    containerColor =
                                        MaterialTheme.colorScheme.secondary.copy(alpha = 0.18f),
                                    contentColor = MaterialTheme.colorScheme.secondary,
                                ),
                            modifier =
                                Modifier.fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .testTag("vlm_test_button"),
                        ) {
                            if (testState is VlmTestUiState.Testing) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.secondary,
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = stringResource(R.string.vlm_test_running),
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Rounded.CloudDone,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = stringResource(R.string.vlm_action_test),
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            }
                        }

                        when (testState) {
                            is VlmTestUiState.Success -> {
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                                    border =
                                        BorderStroke(
                                            1.dp,
                                            MaterialTheme.colorScheme.primary.copy(alpha = 0.35f),
                                        ),
                                    modifier =
                                        Modifier.fillMaxWidth().testTag("vlm_test_result_success"),
                                ) {
                                    Row(
                                        modifier =
                                            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.CheckCircle,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Text(
                                            text = testState.message,
                                            style = MonoChipTextStyle,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    }
                                }
                            }
                            is VlmTestUiState.Error -> {
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = MaterialTheme.colorScheme.error.copy(alpha = 0.14f),
                                    border =
                                        BorderStroke(
                                            1.dp,
                                            MaterialTheme.colorScheme.error.copy(alpha = 0.35f),
                                        ),
                                    modifier =
                                        Modifier.fillMaxWidth().testTag("vlm_test_result_error"),
                                ) {
                                    Row(
                                        modifier =
                                            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.WarningAmber,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Text(
                                            text = testState.message,
                                            style = MonoChipTextStyle,
                                            color = MaterialTheme.colorScheme.error,
                                            maxLines = 3,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                            else -> Unit
                        }
                    }

                    // Multiline system prompt editor + reset button
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.vlm_prompt_label),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = onResetPrompt,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                modifier =
                                    Modifier.heightIn(min = 48.dp)
                                        .testTag("vlm_reset_prompt_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = stringResource(R.string.vlm_action_reset_prompt),
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }

                        OutlinedTextField(
                            value = vlmConfig.systemPrompt,
                            onValueChange = onSystemPromptChange,
                            minLines = 4,
                            maxLines = 8,
                            modifier = Modifier.fillMaxWidth().testTag("vlm_prompt_input"),
                        )
                    }
                }
            }
        }
    }
}
