package com.pnprojects.tarangfx.ui.update

import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pnprojects.tarangfx.update.AppUpdates
import com.pnprojects.tarangfx.update.UpdateState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Activity-level update shell: owns the sheet's visibility and forwards the person's choices. */
@HiltViewModel
class UpdateViewModel @Inject constructor(private val updates: AppUpdates) : ViewModel() {
    val state: StateFlow<UpdateState> = updates.state
    val installConfirmations: Flow<Intent> = updates.installConfirmations
    val releasesPageUrl: String get() = updates.releasesPageUrl

    private val sheetVisible = MutableStateFlow(false)
    val updateSheet: StateFlow<Boolean> = sheetVisible.asStateFlow()

    private var started = false

    init {
        viewModelScope.launch { updates.prompts.collect { sheetVisible.value = true } }
    }

    /** Called once the launch intro has finished, so the sheet never covers it. */
    fun start() {
        if (started) return
        started = true
        updates.checkAutomatically()
    }

    fun onResumed() = updates.onAppResumed()
    fun update() = updates.update()
    fun cancel() = updates.cancel()
    fun installPermissionSettings(): Intent = updates.installPermissionSettings()

    /** "Later", or swiping away an offer: snooze it. */
    fun onSheetClosed() {
        sheetVisible.value = false
        if (state.value is UpdateState.Available) updates.later()
    }

    /** While downloading or installing, closing only hides the sheet; nothing is snoozed. */
    fun onHideSheet() {
        sheetVisible.value = false
    }
}
