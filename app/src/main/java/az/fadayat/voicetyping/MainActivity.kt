package az.fadayat.voicetyping

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import az.fadayat.voicetyping.domain.MonthlyUsageStats
import az.fadayat.voicetyping.domain.TranscriptionConfig
import az.fadayat.voicetyping.domain.TranscriptionLanguage
import az.fadayat.voicetyping.domain.TranscriptionMode
import az.fadayat.voicetyping.ui.ApiKeyVerificationState
import az.fadayat.voicetyping.ui.MainUiEvent
import az.fadayat.voicetyping.ui.MainUiState
import az.fadayat.voicetyping.ui.MainViewModel
import az.fadayat.voicetyping.ui.theme.VoiceTypingTheme
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            VoiceTypingTheme {
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                val snackbarHostState = remember { SnackbarHostState() }
                var pendingBluetoothSnapshot by remember { mutableStateOf<TranscriptionConfig?>(null) }
                val microphoneLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission(),
                ) { viewModel.refresh() }
                val bluetoothLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission(),
                ) { granted ->
                    val pending = pendingBluetoothSnapshot
                    pendingBluetoothSnapshot = null
                    if (granted && pending != null) {
                        viewModel.saveTranscriptionSettings(pending.copy(preferBluetoothMic = true), false)
                    } else if (!granted) {
                        viewModel.showMessage(getString(R.string.error_bluetooth_permission))
                    }
                }

                LaunchedEffect(Unit) {
                    viewModel.events.collect { event ->
                        when (event) {
                            is MainUiEvent.Message -> snackbarHostState.showSnackbar(event.value)
                        }
                    }
                }

                VoiceTypingScreen(
                    state = state,
                    snackbarHostState = snackbarHostState,
                    onSaveApiKey = viewModel::saveApiKey,
                    onClearApiKey = viewModel::clearApiKey,
                    onVerifyApiKey = viewModel::verifyApiKey,
                    onSaveTranscriptionSettings = viewModel::saveTranscriptionSettings,
                    onEnableBluetoothMic = { snapshot ->
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                            ContextCompat.checkSelfPermission(
                                this@MainActivity,
                                Manifest.permission.BLUETOOTH_CONNECT,
                            ) != PackageManager.PERMISSION_GRANTED
                        ) {
                            pendingBluetoothSnapshot = snapshot
                            bluetoothLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
                        } else {
                            viewModel.saveTranscriptionSettings(
                                snapshot.copy(preferBluetoothMic = true),
                                false,
                            )
                        }
                    },
                    onResetUsageStats = viewModel::resetUsageStats,
                    onRequestMicrophone = {
                        microphoneLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    },
                    onOpenKeyboardSettings = {
                        startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
                    },
                    onChooseKeyboard = {
                        getSystemService(InputMethodManager::class.java).showInputMethodPicker()
                    },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refresh()
    }
}

@Composable
fun VoiceTypingScreen(
    state: MainUiState,
    snackbarHostState: SnackbarHostState,
    onSaveApiKey: (String) -> Unit,
    onClearApiKey: () -> Unit,
    onSaveTranscriptionSettings: (TranscriptionConfig, Boolean) -> Unit,
    onRequestMicrophone: () -> Unit,
    onOpenKeyboardSettings: () -> Unit,
    onChooseKeyboard: () -> Unit,
    modifier: Modifier = Modifier,
    onVerifyApiKey: () -> Unit = {},
    onEnableBluetoothMic: ((TranscriptionConfig) -> Unit)? = null,
    onResetUsageStats: () -> Unit = {},
) {
    var apiKey by rememberSaveable { mutableStateOf("") }
    var testDictationText by rememberSaveable { mutableStateOf("") }
    var language by rememberSaveable(state.transcriptionConfig.language) {
        mutableStateOf(state.transcriptionConfig.language)
    }
    var mode by rememberSaveable(state.transcriptionConfig.mode) {
        mutableStateOf(state.transcriptionConfig.mode)
    }
    var codeSwitchingEnglish by rememberSaveable(state.transcriptionConfig.codeSwitchingEnglish) {
        mutableStateOf(state.transcriptionConfig.codeSwitchingEnglish)
    }
    var autoReturnKeyboard by rememberSaveable(state.transcriptionConfig.autoReturnToPreviousKeyboard) {
        mutableStateOf(state.transcriptionConfig.autoReturnToPreviousKeyboard)
    }
    var autoStartOnOpen by rememberSaveable(state.transcriptionConfig.autoStartOnOpen) {
        mutableStateOf(state.transcriptionConfig.autoStartOnOpen)
    }
    var showLivePreview by rememberSaveable(state.transcriptionConfig.showLivePreview) {
        mutableStateOf(state.transcriptionConfig.showLivePreview)
    }
    var preferBluetoothMic by rememberSaveable(state.transcriptionConfig.preferBluetoothMic) {
        mutableStateOf(state.transcriptionConfig.preferBluetoothMic)
    }
    var vocabulary by rememberSaveable(state.transcriptionConfig.customVocabulary) {
        mutableStateOf(state.transcriptionConfig.customVocabulary.joinToString("\n"))
    }

    fun currentConfigSnapshot(): TranscriptionConfig = TranscriptionConfig(
        language = language,
        mode = mode,
        customVocabulary = vocabulary.lines(),
        codeSwitchingEnglish = codeSwitchingEnglish,
        autoReturnToPreviousKeyboard = autoReturnKeyboard,
        autoStartOnOpen = autoStartOnOpen,
        showLivePreview = showLivePreview,
        preferBluetoothMic = preferBluetoothMic,
    ).normalized()

    Scaffold(
        modifier = modifier.fillMaxSize(),
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background,
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.headlineLarge,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = stringResource(R.string.screen_intro),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            StatusCard(state)

            SectionCard(title = stringResource(R.string.section_api_key)) {
                if (state.hasApiKey) {
                    Text(stringResource(R.string.api_key_saved))
                    ApiKeyVerificationBadge(state.apiKeyVerificationState)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedButton(
                            onClick = onVerifyApiKey,
                            enabled = state.apiKeyVerificationState != ApiKeyVerificationState.VERIFYING,
                        ) {
                            Text(
                                stringResource(
                                    if (state.apiKeyVerificationState == ApiKeyVerificationState.VERIFYING) {
                                        R.string.api_key_verifying
                                    } else {
                                        R.string.api_key_verify
                                    },
                                ),
                            )
                        }
                        TextButton(onClick = onClearApiKey) {
                            Text(stringResource(R.string.api_key_delete))
                        }
                    }
                } else {
                    OutlinedTextField(
                        value = apiKey,
                        onValueChange = { apiKey = it.trim() },
                        label = { Text(stringResource(R.string.api_key_label)) },
                        supportingText = { Text(stringResource(R.string.api_key_supporting)) },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        onClick = {
                            onSaveApiKey(apiKey)
                            apiKey = ""
                        },
                        enabled = apiKey.length >= 20,
                    ) {
                        Text(stringResource(R.string.api_key_save))
                    }
                }
            }

            SectionCard(title = stringResource(R.string.section_phone_setup)) {
                SetupRow(
                    title = stringResource(R.string.setup_microphone_title),
                    explanation = stringResource(R.string.setup_microphone_explanation),
                    ready = state.hasMicrophonePermission,
                    actionLabel = stringResource(R.string.setup_microphone_action),
                    onClick = onRequestMicrophone,
                )
                SetupRow(
                    title = stringResource(R.string.setup_ime_title),
                    explanation = stringResource(R.string.setup_ime_explanation),
                    ready = state.isImeEnabled,
                    actionLabel = stringResource(R.string.setup_ime_action),
                    onClick = onOpenKeyboardSettings,
                )
                SetupRow(
                    title = stringResource(R.string.setup_active_title),
                    explanation = stringResource(R.string.setup_active_explanation),
                    ready = state.isImeSelected,
                    actionLabel = stringResource(R.string.setup_active_action),
                    onClick = onChooseKeyboard,
                    actionEnabled = state.canChooseKeyboard,
                )
            }

            Button(
                onClick = onChooseKeyboard,
                enabled = state.canChooseKeyboard,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
            ) {
                Text(
                    stringResource(
                        if (state.isImeSelected) R.string.change_keyboard else R.string.choose_keyboard,
                    ),
                )
            }

            SectionCard(title = stringResource(R.string.section_transcription)) {
                LanguageSelector(
                    selected = language,
                    onSelected = { selected ->
                        language = selected
                        onSaveTranscriptionSettings(
                            currentConfigSnapshot().copy(language = selected),
                            false,
                        )
                    },
                )
                if (language != TranscriptionLanguage.AUTO && language != TranscriptionLanguage.ENGLISH) {
                    ToggleRow(
                        title = stringResource(R.string.code_switching_title),
                        description = stringResource(R.string.code_switching_description),
                        checked = codeSwitchingEnglish,
                        onCheckedChange = { enabled ->
                            codeSwitchingEnglish = enabled
                            onSaveTranscriptionSettings(
                                currentConfigSnapshot().copy(codeSwitchingEnglish = enabled),
                                false,
                            )
                        },
                    )
                }
                Text(
                    text = stringResource(R.string.mode_label),
                    style = MaterialTheme.typography.labelLarge,
                )
                TranscriptionMode.entries.forEach { candidate ->
                    ModeOption(
                        mode = candidate,
                        selected = mode == candidate,
                        onClick = {
                            mode = candidate
                            onSaveTranscriptionSettings(
                                currentConfigSnapshot().copy(mode = candidate),
                                false,
                            )
                        },
                    )
                }
                OutlinedTextField(
                    value = vocabulary,
                    onValueChange = { vocabulary = it },
                    label = { Text(stringResource(R.string.vocabulary_label)) },
                    supportingText = {
                        Text(
                            stringResource(
                                if (mode == TranscriptionMode.SMART) {
                                    R.string.vocabulary_supporting_smart_note
                                } else {
                                    R.string.vocabulary_supporting
                                },
                            ),
                        )
                    },
                    minLines = 3,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth(),
                )
                TextButton(
                    onClick = {
                        val merged = TranscriptionConfig.normalizeVocabulary(
                            vocabulary.lines() + TranscriptionConfig.SUGGESTED_TECH_VOCABULARY,
                        )
                        vocabulary = merged.joinToString("\n")
                    },
                ) {
                    Text(stringResource(R.string.vocabulary_add_tech))
                }
                ToggleRow(
                    title = stringResource(R.string.auto_return_title),
                    description = stringResource(R.string.auto_return_description),
                    checked = autoReturnKeyboard,
                    onCheckedChange = { enabled ->
                        autoReturnKeyboard = enabled
                        onSaveTranscriptionSettings(
                            currentConfigSnapshot().copy(autoReturnToPreviousKeyboard = enabled),
                            false,
                        )
                    },
                )
                ToggleRow(
                    title = stringResource(R.string.auto_start_title),
                    description = stringResource(R.string.auto_start_description),
                    checked = autoStartOnOpen,
                    onCheckedChange = { enabled ->
                        autoStartOnOpen = enabled
                        onSaveTranscriptionSettings(
                            currentConfigSnapshot().copy(autoStartOnOpen = enabled),
                            false,
                        )
                    },
                )
                ToggleRow(
                    title = stringResource(R.string.live_preview_title),
                    description = stringResource(R.string.live_preview_description),
                    checked = showLivePreview,
                    onCheckedChange = { enabled ->
                        showLivePreview = enabled
                        onSaveTranscriptionSettings(
                            currentConfigSnapshot().copy(showLivePreview = enabled),
                            false,
                        )
                    },
                )
                ToggleRow(
                    title = stringResource(R.string.bluetooth_mic_title),
                    description = stringResource(R.string.bluetooth_mic_description),
                    checked = preferBluetoothMic,
                    onCheckedChange = { enabled ->
                        if (!enabled) {
                            preferBluetoothMic = false
                            onSaveTranscriptionSettings(
                                currentConfigSnapshot().copy(preferBluetoothMic = false),
                                false,
                            )
                        } else if (onEnableBluetoothMic != null) {
                            onEnableBluetoothMic(currentConfigSnapshot())
                        } else {
                            preferBluetoothMic = true
                            onSaveTranscriptionSettings(
                                currentConfigSnapshot().copy(preferBluetoothMic = true),
                                false,
                            )
                        }
                    },
                )
                Button(
                    onClick = {
                        onSaveTranscriptionSettings(currentConfigSnapshot(), true)
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.transcription_settings_save))
                }
            }

            state.monthlyUsage?.let { usage ->
                UsageStatsCard(
                    usage = usage,
                    onReset = onResetUsageStats,
                )
            }

            SectionCard(title = stringResource(R.string.section_test_box)) {
                OutlinedTextField(
                    value = testDictationText,
                    onValueChange = { testDictationText = it },
                    label = { Text(stringResource(R.string.test_box_label)) },
                    placeholder = { Text(stringResource(R.string.test_box_placeholder)) },
                    minLines = 3,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (testDictationText.isNotEmpty()) {
                    TextButton(onClick = { testDictationText = "" }) {
                        Text(stringResource(R.string.test_box_clear))
                    }
                }
            }

            Text(
                text = stringResource(R.string.privacy_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun UsageStatsCard(
    usage: MonthlyUsageStats,
    onReset: () -> Unit,
    modifier: Modifier = Modifier,
) {
    SectionCard(
        title = stringResource(R.string.section_monthly_usage),
        modifier = modifier,
    ) {
        Text(
            text = stringResource(
                R.string.usage_stats_summary,
                usage.yearMonth,
                usage.totalMinutes,
                usage.estimatedCostUsd,
                usage.requestCount,
            ),
            fontWeight = FontWeight.Medium,
        )
        Text(
            text = stringResource(R.string.usage_stats_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (usage.requestCount > 0) {
            TextButton(onClick = onReset) {
                Text(stringResource(R.string.usage_stats_reset))
            }
        }
    }
}

@Composable
private fun ApiKeyVerificationBadge(state: ApiKeyVerificationState) {
    val message = when (state) {
        ApiKeyVerificationState.IDLE -> return
        ApiKeyVerificationState.VERIFYING -> stringResource(R.string.api_key_verifying)
        ApiKeyVerificationState.VALID -> stringResource(R.string.api_key_status_valid)
        ApiKeyVerificationState.INVALID_KEY -> stringResource(R.string.error_api_key_invalid_short)
        ApiKeyVerificationState.QUOTA_EXCEEDED -> stringResource(R.string.error_quota)
        ApiKeyVerificationState.NETWORK_ERROR -> stringResource(R.string.error_network)
        ApiKeyVerificationState.SERVICE_UNAVAILABLE -> stringResource(R.string.error_service_unavailable)
        ApiKeyVerificationState.UNKNOWN_ERROR -> stringResource(R.string.api_key_status_unknown)
    }
    val color = when (state) {
        ApiKeyVerificationState.VALID -> MaterialTheme.colorScheme.primary
        ApiKeyVerificationState.VERIFYING -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.error
    }
    Text(
        text = message,
        style = MaterialTheme.typography.bodySmall,
        fontWeight = FontWeight.Medium,
        color = color,
    )
}

@Composable
private fun ToggleRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium)
            Text(
                description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LanguageSelector(
    selected: TranscriptionLanguage,
    onSelected: (TranscriptionLanguage) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = it },
        modifier = modifier.fillMaxWidth(),
    ) {
        OutlinedTextField(
            value = languageName(selected),
            onValueChange = {},
            readOnly = true,
            label = { Text(stringResource(R.string.language_label)) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier
                .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                .fillMaxWidth(),
        )
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            TranscriptionLanguage.entries.forEach { language ->
                DropdownMenuItem(
                    text = { Text(languageName(language)) },
                    onClick = {
                        onSelected(language)
                        expanded = false
                    },
                )
            }
        }
    }
}

@Composable
private fun ModeOption(
    mode: TranscriptionMode,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val title = when (mode) {
        TranscriptionMode.VERBATIM -> stringResource(R.string.mode_verbatim)
        TranscriptionMode.SMART -> stringResource(R.string.mode_smart)
    }
    val description = when (mode) {
        TranscriptionMode.VERBATIM -> stringResource(R.string.mode_verbatim_description)
        TranscriptionMode.SMART -> stringResource(R.string.mode_smart_description)
    }
    Column(modifier = modifier.fillMaxWidth()) {
        FilterChip(
            selected = selected,
            onClick = onClick,
            label = { Text(title) },
        )
        Text(
            text = description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun languageName(language: TranscriptionLanguage): String = stringResource(
    when (language) {
        TranscriptionLanguage.AUTO -> R.string.language_auto
        TranscriptionLanguage.AZERBAIJANI -> R.string.language_azerbaijani
        TranscriptionLanguage.ENGLISH -> R.string.language_english
        TranscriptionLanguage.TURKISH -> R.string.language_turkish
        TranscriptionLanguage.RUSSIAN -> R.string.language_russian
        TranscriptionLanguage.ARABIC -> R.string.language_arabic
    },
)

@Composable
private fun StatusCard(state: MainUiState, modifier: Modifier = Modifier) {
    val title: String
    val subtitle: String
    when {
        state.isReady -> {
            title = stringResource(R.string.status_ready_title)
            subtitle = stringResource(R.string.status_ready_subtitle)
        }
        state.canChooseKeyboard -> {
            title = stringResource(R.string.status_choose_title)
            subtitle = stringResource(R.string.status_choose_subtitle)
        }
        else -> {
            title = stringResource(R.string.status_setup_title)
            subtitle = stringResource(R.string.status_setup_subtitle)
        }
    }
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
        shape = RoundedCornerShape(20.dp),
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(subtitle, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun SectionCard(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(20.dp),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.semantics { heading() },
            )
            content()
        }
    }
}

@Composable
private fun SetupRow(
    title: String,
    explanation: String,
    ready: Boolean,
    actionLabel: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    actionEnabled: Boolean = true,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Surface(
            modifier = Modifier.size(12.dp),
            shape = CircleShape,
            color = if (ready) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            content = {},
        )
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium)
            Text(
                explanation,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        OutlinedButton(onClick = onClick, enabled = !ready && actionEnabled) {
            Text(if (ready) stringResource(R.string.setup_ready) else actionLabel)
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun VoiceTypingScreenPreview() {
    VoiceTypingTheme {
        VoiceTypingScreen(
            state = MainUiState(hasApiKey = true, hasMicrophonePermission = true),
            snackbarHostState = remember { SnackbarHostState() },
            onSaveApiKey = {},
            onClearApiKey = {},
            onVerifyApiKey = {},
            onSaveTranscriptionSettings = { _, _ -> },
            onRequestMicrophone = {},
            onOpenKeyboardSettings = {},
            onChooseKeyboard = {},
        )
    }
}
