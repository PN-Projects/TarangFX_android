package com.pnprojects.tarangfx.ui.update

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.pnprojects.tarangfx.ui.components.PrimaryButton
import com.pnprojects.tarangfx.ui.components.card
import com.pnprojects.tarangfx.ui.theme.AppColors
import com.pnprojects.tarangfx.ui.theme.AppShapes
import com.pnprojects.tarangfx.update.AppRelease
import com.pnprojects.tarangfx.update.UpdateState
import java.util.Locale

/** Actions the sheet can trigger; kept as plain lambdas so the sheet is a pure function of state. */
class UpdateSheetActions(
    val update: () -> Unit,
    val later: () -> Unit,
    val hide: () -> Unit,
    val cancel: () -> Unit,
    val allowInstalls: () -> Unit,
    val openUrl: (String) -> Unit,
)

private fun mb(bytes: Long) = String.format(Locale.US, "%.0f MB", bytes / 1_048_576.0)

private fun UpdateState.isBusy() =
    this is UpdateState.Downloading || this is UpdateState.Verifying || this is UpdateState.ReadyToInstall || this is UpdateState.Installing

/** One sheet for the whole pipeline: offer -> permission -> download -> verify -> install. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppUpdateSheet(state: UpdateState, currentVersion: String, releasesPageUrl: String, actions: UpdateSheetActions) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val release: AppRelease? = state.release
    ModalBottomSheet(
        onDismissRequest = { if (state.isBusy()) actions.hide() else actions.later() },
        sheetState = sheetState,
        containerColor = AppColors.Surface,
        shape = AppShapes.Sheet,
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Update available", style = MaterialTheme.typography.titleLarge)
            if (release != null) {
                Text("TarangFX ${release.version} · you have $currentVersion", style = MaterialTheme.typography.bodyMedium, color = AppColors.TextSecondary)
                if (release.highlights.isNotEmpty()) {
                    Column(Modifier.card()) {
                        Text("What's new", style = MaterialTheme.typography.titleSmall)
                        Spacer(Modifier.height(6.dp))
                        release.highlights.take(5).forEach { Text("•  $it", style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }
            Body(state, actions)
            if (release != null) {
                // Every state offers the manual way: the release page on GitHub.
                Text(
                    "Download from GitHub instead",
                    style = MaterialTheme.typography.bodyMedium.copy(textDecoration = TextDecoration.Underline),
                    color = AppColors.Crimson,
                    modifier = Modifier.clickable(role = Role.Button) { actions.openUrl(release.pageUrl) },
                )
                Text(release.pageUrl, style = MaterialTheme.typography.bodySmall, color = AppColors.TextDisabled)
            } else {
                TextButton(onClick = { actions.openUrl(releasesPageUrl) }) { Text("Open the releases page", color = AppColors.Crimson) }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun Body(state: UpdateState, a: UpdateSheetActions) {
    when (state) {
        is UpdateState.Available -> {
            val apk = state.release.apk
            if (apk != null) {
                Note("Downloads ${mb(apk.sizeBytes)} from GitHub. Use Wi-Fi if your data is limited.")
                PrimaryButton("Update now", onClick = a.update)
            } else {
                Note("This release has no ready-made download for this phone.")
                PrimaryButton("Open the release on GitHub") { a.openUrl(state.release.pageUrl) }
            }
            Secondary("Later", a.later)
        }
        is UpdateState.NeedsInstallPermission -> {
            Note(
                "Android needs your OK before TarangFX can install its own updates. Tap below, turn on " +
                    "\"Allow from this source\", then come back. The update continues by itself.",
            )
            PrimaryButton("Allow installs", onClick = a.allowInstalls)
            Note("Rather not? Download the latest version from GitHub instead.")
        }
        is UpdateState.Downloading -> {
            LinearProgressIndicator(
                progress = { state.percent / 100f },
                modifier = Modifier.fillMaxWidth(),
                color = AppColors.Crimson,
                trackColor = AppColors.SurfaceVariant,
            )
            Note("${state.percent}% · ${mb(state.downloadedBytes)} of ${mb(state.totalBytes)}")
            Note("You can keep using the app while this downloads.")
            Secondary("Cancel download", a.cancel)
            Secondary("Hide", a.hide)
        }
        is UpdateState.Verifying -> {
            LinearProgressIndicator(Modifier.fillMaxWidth(), color = AppColors.Crimson, trackColor = AppColors.SurfaceVariant)
            Note("Checking the download matches the published release…")
        }
        is UpdateState.ReadyToInstall -> {
            Note("Downloaded and checked.")
            PrimaryButton("Install", onClick = a.update)
        }
        is UpdateState.Installing -> {
            Note("Android will ask you to confirm. It then closes the app to finish; open it again from your home screen.")
            Secondary("Open the installer again", a.update)
        }
        is UpdateState.Failed -> {
            Column(Modifier.fillMaxWidth().background(AppColors.CrimsonContainer, RoundedCornerShape(14.dp)).padding(14.dp)) {
                Text(state.error.title, style = MaterialTheme.typography.titleSmall)
                Text(state.error.message, style = MaterialTheme.typography.bodySmall, color = AppColors.TextSecondary)
            }
            if (state.error.retryable) PrimaryButton("Try again", onClick = a.update)
        }
        UpdateState.Checking -> LinearProgressIndicator(Modifier.fillMaxWidth(), color = AppColors.Crimson, trackColor = AppColors.SurfaceVariant)
        UpdateState.Idle, is UpdateState.UpToDate -> Note("TarangFX is up to date.")
    }
}

@Composable
private fun Note(text: String) = Text(text, style = MaterialTheme.typography.bodyMedium, color = AppColors.TextSecondary)

@Composable
private fun Secondary(text: String, onClick: () -> Unit) =
    TextButton(onClick = onClick, modifier = Modifier.fillMaxWidth()) { Text(text, color = AppColors.TextPrimary) }
