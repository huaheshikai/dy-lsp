package io.github.twyora.douyinenhancer.ui.content.home

import android.annotation.SuppressLint
import android.app.Application
import android.content.ComponentName
import android.content.pm.PackageManager
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation3.runtime.NavKey
import com.highcapable.yukihookapi.YukiHook
import com.highcapable.yukihookapi.runtime.bridge.FrameworkServiceBridge
import io.github.twyora.douyinenhancer.R
import io.github.twyora.douyinenhancer.config.ConfigManager
import io.github.twyora.douyinenhancer.ui.event.SnackEvent
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class HomeContentViewModel(application: Application) : AndroidViewModel(application) {
    private val launcherAlias = ComponentName(
        application,
        "io.github.twyora.douyinenhancer.ui.MainActivityAlias"
    )

    val uiState: StateFlow<HomeContentUiState>
        field = MutableStateFlow(
            HomeContentUiState(
                launcherIconHidden = false,
                moduleActivationState = false
            )
        )

    val snackFlow: SharedFlow<SnackEvent>
        field = MutableSharedFlow<SnackEvent>(
            extraBufferCapacity = 1,
            onBufferOverflow = BufferOverflow.DROP_OLDEST
        )

    val triggerOpenUrl: SharedFlow<Int>
        field = MutableSharedFlow<Int>(extraBufferCapacity = 1)

    val triggerNavigation: SharedFlow<NavKey>
        field = MutableSharedFlow<NavKey>(extraBufferCapacity = 1)

    val versionClickCount: StateFlow<Int>
        field = MutableStateFlow(0)

    private var frameworkSrvSubscription: FrameworkServiceBridge? = null
    private val moduleActivationState = MutableStateFlow(false)

    private val hiddenFeatureEnabled: StateFlow<Boolean> =
        ConfigManager.misc.hiddenFeatureEnabled.observe().stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = ConfigManager.misc.hiddenFeatureEnabled.defValue
        )

    init {
        frameworkSrvSubscription = YukiHook.Status.observeFrameworkService { available ->
            moduleActivationState.value = available
        }
        viewModelScope.launch {
            moduleActivationState.collect { active ->
                uiState.update {
                    it.copy(moduleActivationState = active)
                }
            }
        }

        viewModelScope.launch {
            uiState.update {
                it.copy(
                    launcherIconHidden = getApplication<Application>().packageManager.getComponentEnabledSetting(
                        launcherAlias
                    ) == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                )
            }
        }
    }

    @SuppressLint("EmptySuperCall")
    override fun onCleared() {
        super.onCleared()
        frameworkSrvSubscription?.unregister()
        frameworkSrvSubscription = null
    }

    fun setLauncherIconHidden(hidden: Boolean) {
        runCatching {
            getApplication<Application>().packageManager.setComponentEnabledSetting(
                launcherAlias,
                if (hidden) {
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                } else {
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                },
                PackageManager.DONT_KILL_APP
            )
        }.onSuccess {
            uiState.update {
                it.copy(launcherIconHidden = hidden)
            }
        }
    }

    fun requestOpenUrl(@StringRes resId: Int) {
        triggerOpenUrl.tryEmit(resId)
    }

    fun requestNavigation(navKey: NavKey) {
        triggerNavigation.tryEmit(navKey)
    }

    fun onVersionClick() {
        if (hiddenFeatureEnabled.value) {
            sendSnack(SnackEvent(R.string.pref_misc_enable_hidden_features_already_enabled))
            return
        }
        val count = ++versionClickCount.value
        if (count == HIDDEN_FEATURE_TRIGGER_CLICK_COUNT) {
            setHiddenFeatureState(true)
            sendSnack(SnackEvent(R.string.pref_misc_enable_hidden_features_restart_required))
        } else if (count >= HIDDEN_FEATURE_HINT_FROM_CLICK_COUNT) {
            sendSnack(
                SnackEvent(
                    R.string.pref_misc_enable_hidden_features_steps_remaining,
                    listOf(HIDDEN_FEATURE_TRIGGER_CLICK_COUNT - count)
                )
            )
        }
    }

    fun setHiddenFeatureState(enabled: Boolean) {
        ConfigManager.misc.hiddenFeatureEnabled.value = enabled
    }

    fun sendSnack(event: SnackEvent) {
        snackFlow.tryEmit(event)
    }

    companion object {
        private const val HIDDEN_FEATURE_TRIGGER_CLICK_COUNT = 20
        private const val HIDDEN_FEATURE_HINT_FROM_CLICK_COUNT = 17
    }
}
