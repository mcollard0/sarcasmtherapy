package com.sarcasmtherapy.app.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.sarcasmtherapy.app.data.AppConfig
import com.sarcasmtherapy.app.data.DiscoveredModelCatalog
import com.sarcasmtherapy.app.domain.TherapyMode
import java.util.Locale

private const val INITIAL_VISIBLE_CHIPS = 6

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsBottomSheet(
    currentApiKey: String,
    currentConfig: AppConfig,
    discoveredCatalog: DiscoveredModelCatalog?,
    isLoadingModels: Boolean,
    modelCatalogMessage: String?,
    onRefreshModels: (apiKeyDraft: String) -> Unit,
    onDismiss: () -> Unit,
    onResetDefaults: () -> AppConfig,
    onSave: (apiKey: String, config: AppConfig) -> Unit
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var apiKey by remember(currentApiKey) { mutableStateOf(currentApiKey) }
    var showKey by remember { mutableStateOf(false) }
    var therapyMode by remember(currentConfig.therapyMode) { mutableStateOf(currentConfig.therapyMode) }
    var modelName by remember(currentConfig.model) { mutableStateOf(currentConfig.model) }
    var liveModelName by remember(currentConfig.liveModel) { mutableStateOf(currentConfig.liveModel) }
    var liveVoiceName by remember(currentConfig.liveVoice) { mutableStateOf(currentConfig.liveVoice) }
    var temperature by remember(currentConfig.temperature) { mutableFloatStateOf(currentConfig.temperature) }
    var topP by remember(currentConfig.topP) { mutableFloatStateOf(currentConfig.topP) }

    var expandAllTextModels by remember { mutableStateOf(false) }
    var expandAllLiveModels by remember { mutableStateOf(false) }

    // Auto-fetch when Settings opens if API key is present and catalog hasn't been fetched yet
    LaunchedEffect(Unit) {
        if (apiKey.isNotBlank() && discoveredCatalog == null && !isLoadingModels) {
            onRefreshModels(apiKey)
        }
    }

    // Keep draft model IDs synced if auto-detect updated the active config from an unsupported ID
    LaunchedEffect(currentConfig.model, currentConfig.liveModel) {
        modelName = currentConfig.model
        liveModelName = currentConfig.liveModel
    }

    val allTextModelIds = remember(discoveredCatalog) {
        discoveredCatalog?.textModels?.map { it.id }?.takeIf { it.isNotEmpty() }
            ?: AppConfig.SUGGESTED_MODELS
    }
    val allLiveModelIds = remember(discoveredCatalog) {
        discoveredCatalog?.liveModels?.map { it.id }?.takeIf { it.isNotEmpty() }
            ?: AppConfig.SUGGESTED_LIVE_MODELS
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .navigationBarsPadding()
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = "Configuration & Gemini API",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )

            // 1. Gemini API Key + Provider Model Auto-Detect Bar
            Text(
                text = "Gemini API Key",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary
            )
            OutlinedTextField(
                value = apiKey,
                onValueChange = { apiKey = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Paste Google AI Studio API Key") },
                placeholder = { Text("AIza...") },
                singleLine = true,
                visualTransformation = if (showKey) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Password
                ),
                trailingIcon = {
                    IconButton(onClick = { showKey = !showKey }) {
                        Icon(
                            imageVector = if (showKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                            contentDescription = if (showKey) "Hide API key" else "Show API key"
                        )
                    }
                }
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Stored locally on-device (encrypted).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                TextButton(
                    onClick = {
                        val intent = Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse("https://aistudio.google.com/apikey")
                        )
                        context.startActivity(intent)
                    }
                ) {
                    Text("Get API Key")
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                        contentDescription = null,
                        modifier = Modifier.padding(start = 4.dp)
                    )
                }
            }

            // Provider Model Auto-Discovery Status & Refresh Action
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        if (isLoadingModels) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Default.AutoAwesome,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Text(
                            text = modelCatalogMessage
                                ?: if (apiKey.isBlank()) "Enter API key to auto-detect provider models"
                                else "Tap Detect to query available models from Gemini API",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(
                        onClick = { onRefreshModels(apiKey) },
                        enabled = apiKey.isNotBlank() && !isLoadingModels
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(if (discoveredCatalog == null) "Detect" else "Refresh")
                    }
                }
            }

            HorizontalDivider()

            // 2. Config-backed DBT / CBT Switch
            Text(
                text = "Therapy Modality (config.json switch)",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary
            )
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                TherapyMode.entries.forEachIndexed { index, mode ->
                    SegmentedButton(
                        selected = therapyMode == mode,
                        onClick = { therapyMode = mode },
                        shape = SegmentedButtonDefaults.itemShape(
                            index = index,
                            count = TherapyMode.entries.size
                        )
                    ) {
                        Text("${mode.label} · ${mode.fullTitle.substringBefore(" Therapy")}")
                    }
                }
            }
            Text(
                text = if (therapyMode == TherapyMode.DBT) {
                    "DBT (Default): Challenges black-and-white thinking & emotional spirals using radical acceptance, wise mind, and distress tolerance—with deadpan snark."
                } else {
                    "CBT: Pokes fun at overthinking, self-pity, and rationalizations—then uses cognitive reframing to ask probing questions."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            HorizontalDivider()

            // 3. Gemini Live Voice (Auto-Detected Live Audio Models)
            Text(
                text = if (discoveredCatalog?.liveModels?.isNotEmpty() == true) {
                    "Gemini Live Voice Model (Auto-Detected)"
                } else {
                    "Gemini Live Voice Model (Native Audio WebSocket)"
                },
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary
            )
            Text(
                text = "Streams raw 16 kHz mic audio directly to Gemini Live and plays 24 kHz voice with native barge-in (no STT/TTS).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            ModelChipPicker(
                allModelIds = allLiveModelIds,
                selectedModelId = liveModelName.trim(),
                expanded = expandAllLiveModels,
                onToggleExpanded = { expandAllLiveModels = !expandAllLiveModels },
                onSelectModel = { liveModelName = it }
            )
            OutlinedTextField(
                value = liveModelName,
                onValueChange = { liveModelName = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Live Voice Model ID") },
                singleLine = true
            )

            Text(
                text = "Live Voice Persona",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                AppConfig.SUGGESTED_LIVE_VOICES.forEach { voice ->
                    FilterChip(
                        selected = liveVoiceName.equals(voice, ignoreCase = true),
                        onClick = { liveVoiceName = voice },
                        label = { Text(voice) }
                    )
                }
            }

            HorizontalDivider()

            // 4. Text Chat Model (Auto-Detected Text Models) & Sampling
            Text(
                text = if (discoveredCatalog?.textModels?.isNotEmpty() == true) {
                    "Text Chat Model (Auto-Detected)"
                } else {
                    "Text Chat Model & Sampling"
                },
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary
            )
            ModelChipPicker(
                allModelIds = allTextModelIds,
                selectedModelId = modelName.trim(),
                expanded = expandAllTextModels,
                onToggleExpanded = { expandAllTextModels = !expandAllTextModels },
                onSelectModel = { modelName = it }
            )
            OutlinedTextField(
                value = modelName,
                onValueChange = { modelName = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Text Model ID") },
                singleLine = true
            )

            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Temperature (Snark Creativity)", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        String.format(Locale.US, "%.2f", temperature),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Slider(
                    value = temperature,
                    onValueChange = { temperature = it },
                    valueRange = 0.0f..2.0f
                )
            }

            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Top-P", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        String.format(Locale.US, "%.2f", topP),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Slider(
                    value = topP,
                    onValueChange = { topP = it },
                    valueRange = 0.1f..1.0f
                )
            }

            Spacer(modifier = Modifier.height(4.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        val defaults = onResetDefaults()
                        therapyMode = defaults.therapyMode
                        modelName = defaults.model
                        liveModelName = defaults.liveModel
                        liveVoiceName = defaults.liveVoice
                        temperature = defaults.temperature
                        topP = defaults.topP
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Reset Config")
                }
                Button(
                    onClick = {
                        onSave(
                            apiKey,
                            AppConfig(
                                therapyMode = therapyMode,
                                model = modelName.trim().ifEmpty { AppConfig.DEFAULT_MODEL },
                                liveModel = liveModelName.trim().ifEmpty { AppConfig.DEFAULT_LIVE_MODEL },
                                liveVoice = liveVoiceName.trim().ifEmpty { AppConfig.DEFAULT_LIVE_VOICE },
                                temperature = temperature,
                                topP = topP
                            )
                        )
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Save & Apply")
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModelChipPicker(
    allModelIds: List<String>,
    selectedModelId: String,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onSelectModel: (String) -> Unit
) {
    val visibleIds = remember(allModelIds, selectedModelId, expanded) {
        if (expanded || allModelIds.size <= INITIAL_VISIBLE_CHIPS) {
            allModelIds
        } else {
            val top = allModelIds.take(INITIAL_VISIBLE_CHIPS).toMutableList()
            if (selectedModelId.isNotEmpty() && selectedModelId in allModelIds && selectedModelId !in top) {
                top.add(selectedModelId)
            }
            top
        }
    }
    val hiddenCount = (allModelIds.size - visibleIds.size).coerceAtLeast(0)

    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        visibleIds.forEach { preset ->
            FilterChip(
                selected = selectedModelId == preset,
                onClick = { onSelectModel(preset) },
                label = { Text(preset) }
            )
        }
        if (allModelIds.size > INITIAL_VISIBLE_CHIPS) {
            AssistChip(
                onClick = onToggleExpanded,
                label = {
                    Text(
                        if (expanded) "Show top $INITIAL_VISIBLE_CHIPS"
                        else "+$hiddenCount more"
                    )
                }
            )
        }
    }
}
