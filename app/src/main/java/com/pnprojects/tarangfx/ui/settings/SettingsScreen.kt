package com.pnprojects.tarangfx.ui.settings

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.pnprojects.tarangfx.BuildConfig
import com.pnprojects.tarangfx.data.prefs.AppSettings
import com.pnprojects.tarangfx.data.prefs.SettingsRepository
import com.pnprojects.tarangfx.domain.model.Codec
import com.pnprojects.tarangfx.domain.model.ExportConfig
import com.pnprojects.tarangfx.ui.components.ChipRow
import com.pnprojects.tarangfx.ui.components.InfoDialog
import com.pnprojects.tarangfx.ui.components.ScreenTopBar
import com.pnprojects.tarangfx.ui.components.SelectPill
import com.pnprojects.tarangfx.ui.components.card
import com.pnprojects.tarangfx.ui.theme.AppColors
import com.pnprojects.tarangfx.update.AppUpdates
import com.pnprojects.tarangfx.update.UpdatePrefs
import com.pnprojects.tarangfx.update.UpdateState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Switch
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repo: SettingsRepository,
    private val updates: AppUpdates,
    private val updatePrefs: UpdatePrefs,
) : ViewModel() {
    val settings = repo.settings.stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())
    val update: StateFlow<UpdateState> = updates.state
    val autoCheck: StateFlow<Boolean> = updatePrefs.autoCheck.stateIn(viewModelScope, SharingStarted.Eagerly, true)

    /** Result of a check the person asked for here ("Up to date", or why it failed). */
    private val _updateMessage = MutableStateFlow<String?>(null)
    val updateMessage: StateFlow<String?> = _updateMessage.asStateFlow()
    private var asked = false

    init {
        viewModelScope.launch {
            updates.state.collect { st ->
                if (!asked) return@collect
                when (st) {
                    is UpdateState.UpToDate -> { asked = false; _updateMessage.value = "Up to date (version ${st.currentVersion})." }
                    is UpdateState.Failed -> if (st.release == null) { asked = false; _updateMessage.value = "${st.error.title}. ${st.error.message}" }
                    is UpdateState.Available -> asked = false   // the update sheet opens by itself
                    else -> Unit
                }
            }
        }
    }

    /** With a known release the sheet reopens (no network); otherwise a check runs now. */
    fun onUpdateRowTapped() {
        if (updates.state.value.release != null) {
            updates.reopenPrompt()
        } else {
            asked = true
            updates.checkNow()
        }
    }

    fun setAutoCheck(on: Boolean) = viewModelScope.launch { updatePrefs.write { it.copy(autoCheck = on) } }
    fun dismissUpdateMessage() { _updateMessage.value = null }
    fun setCodec(c: Codec) = viewModelScope.launch { repo.setDefaultCodec(c) }
    fun setBitrate(b: Int) = viewModelScope.launch { repo.setDefaultBitrate(b) }

    /** Clears waveform caches and stale export staging files (never touches published outputs). */
    fun clearCache(onDone: (Long) -> Unit) = viewModelScope.launch {
        val freed = withContext(Dispatchers.IO) {
            listOf(File(context.cacheDir, "peaks"), File(context.cacheDir, "exports")).sumOf { dir ->
                dir.walkBottomUp().filter { it.isFile }.sumOf { f -> f.length().also { f.delete() } }
            }
        }
        onDone(freed)
    }
}

@Composable
fun SettingsScreen(onBack: () -> Unit, vm: SettingsViewModel = hiltViewModel()) {
    val s by vm.settings.collectAsStateWithLifecycle()
    val update by vm.update.collectAsStateWithLifecycle()
    val autoCheck by vm.autoCheck.collectAsStateWithLifecycle()
    val updateMessage by vm.updateMessage.collectAsStateWithLifecycle()
    var cleared by remember { mutableStateOf<Long?>(null) }
    Column(Modifier.fillMaxSize().background(AppColors.Canvas)) {
        ScreenTopBar("Settings", onBack)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
            Column(Modifier.card()) {
                Text("Default export format", style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(8.dp))
                ChipRow(Codec.entries, { it.label }, s.defaultCodec) { vm.setCodec(it) }
                Spacer(Modifier.height(12.dp))
                Text("Default bitrate (lossy formats)", style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(8.dp))
                ChipRow(ExportConfig.BITRATES, { "$it kbps" }, s.defaultBitrate) { vm.setBitrate(it) }
            }
            Spacer(Modifier.height(16.dp))
            Column(Modifier.card()) {
                Text("Storage", style = MaterialTheme.typography.titleSmall)
                Text("Exports are saved to Music/TarangFX. Waveform caches can be rebuilt at any time.", style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                SelectPill("Clear cache", false) { vm.clearCache { cleared = it } }
            }
            Spacer(Modifier.height(16.dp))
            Column(Modifier.card()) {
                Text("Privacy", style = MaterialTheme.typography.titleSmall)
                Text(
                    "All audio processing, including AI denoising, runs on this device; your audio never leaves it. " +
                        "TarangFX goes online for one thing only: checking GitHub for a newer version (at most once a day, " +
                        "and you can switch that off below) and downloading an update you approve. No analytics, no ads, " +
                        "no accounts. App data is excluded from cloud backup.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Spacer(Modifier.height(16.dp))
            Column(Modifier.card()) {
                Text("About", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Version ${BuildConfig.VERSION_NAME}\n" +
                        "TarangFX is free software under the GNU AGPL v3.0 or later. Source code: " +
                        "github.com/PN-Projects/TarangFX_android\n\n" +
                        "Open-source components: FFmpeg (LGPL 2.1+), LAME (LGPL), libopus/libvorbis/libogg (BSD), " +
                        "Rubber Band Library (GPL 2+), TagLib (LGPL 2.1 / MPL 1.1), Google Oboe (Apache 2.0), " +
                        "ONNX Runtime (MIT), GTCRN (MIT), DeepFilterNet3 (MIT / Apache 2.0), nlohmann/json (MIT), " +
                        "Plus Jakarta Sans (OFL 1.1).\n\nMade with ♥ at PN-projects by TeamPrabodhNandini",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Spacer(Modifier.height(16.dp))
            // Updates stay the last card so "Check for updates" is always the final row.
            Column(Modifier.card()) {
                Text("Updates", style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(8.dp))
                Row(
                    Modifier.fillMaxWidth()
                        .toggleable(value = autoCheck, onValueChange = { vm.setAutoCheck(it) }, role = Role.Switch)
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Check automatically", style = MaterialTheme.typography.bodyLarge)
                        Text("Once a day. Always asks before downloading", style = MaterialTheme.typography.bodySmall, color = AppColors.TextSecondary)
                    }
                    Switch(checked = autoCheck, onCheckedChange = null)
                }
                Spacer(Modifier.height(8.dp))
                val (value, subtitle) = updateRowText(update, BuildConfig.VERSION_NAME)
                Row(
                    Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = vm::onUpdateRowTapped).padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Check for updates", style = MaterialTheme.typography.bodyLarge)
                        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = AppColors.TextSecondary)
                    }
                    Text(value, style = MaterialTheme.typography.labelLarge, color = AppColors.Crimson)
                }
            }
        }
    }
    cleared?.let { InfoDialog("Cache cleared", "Freed ${it / 1024} KB.") { cleared = null } }
    updateMessage?.let { InfoDialog("Updates", it) { vm.dismissUpdateMessage() } }
}

/** Value + subtitle of the "Check for updates" row for every update state. */
internal fun updateRowText(st: UpdateState, current: String): Pair<String, String> = when (st) {
    UpdateState.Idle -> "Check" to "You have version $current"
    UpdateState.Checking -> "Checking…" to "You have version $current"
    is UpdateState.UpToDate -> "Check" to "Up to date · version $current"
    is UpdateState.Available -> "Update" to "Version ${st.release.version} is available"
    is UpdateState.NeedsInstallPermission -> "Update" to "Version ${st.release.version} · allow installs to continue"
    is UpdateState.Downloading -> "${st.percent}%" to "Downloading version ${st.release.version}"
    is UpdateState.Verifying -> "Checking…" to "Checking version ${st.release.version}"
    is UpdateState.ReadyToInstall -> "Install" to "Version ${st.release.version} is downloaded"
    is UpdateState.Installing -> "Installing…" to "Confirm in Android's installer"
    is UpdateState.Failed -> (if (st.error.retryable) "Retry" else "Details") to st.error.title
}
