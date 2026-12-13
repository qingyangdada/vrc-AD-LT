package com.vrc.friendtracker.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.vrc.friendtracker.VrApp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class SettingsViewModel(private val app: VrApp) : ViewModel() {

    val username: String? = app.tokenStore.username
    val displayName: StateFlow<String?> = app.settingsRepo.ownDisplayName

    val darkMode: StateFlow<Boolean> = app.settingsRepo.darkMode
    val friendCoverEnabled: StateFlow<Boolean> = app.settingsRepo.friendCoverEnabled
    val monitorEnabled: StateFlow<Boolean> = app.settingsRepo.monitorEnabled
    val autoLoginEnabled: StateFlow<Boolean> = app.settingsRepo.autoLoginEnabled
    val lastSyncAt: StateFlow<Long> = app.settingsRepo.lastSyncAt
    val diagnostics: StateFlow<List<String>> = app.settingsRepo.diagnostics

    private val _watchedFriendCount = MutableStateFlow(0)
    val watchedFriendCount: StateFlow<Int> = _watchedFriendCount.asStateFlow()

    init {
        refreshWatchedCount()
    }

    /** Number of friends with the per-friend bell reminder enabled. */
    fun refreshWatchedCount() {
        viewModelScope.launch {
            _watchedFriendCount.value = app.database.friendDao().getWatched().size
        }
    }

    fun setDarkMode(enabled: Boolean) = app.settingsRepo.setDarkMode(enabled)

    fun setFriendCoverEnabled(enabled: Boolean) = app.settingsRepo.setFriendCoverEnabled(enabled)

    fun hasSavedCredentials(): Boolean = app.tokenStore.hasSavedCredentials

    fun setAutoLoginEnabled(enabled: Boolean) {
        app.settingsRepo.setAutoLoginEnabled(enabled)
        if (!enabled) {
            app.tokenStore.clearSavedCredentials()
            app.settingsRepo.logDiagnostic("AUTH", "设置中关闭自动登录，已删除保存的账号密码")
        }
    }

    /** Master switch for the real-time monitor foreground service. */
    fun setMonitorEnabled(enabled: Boolean): Boolean {
        app.settingsRepo.setMonitorEnabled(enabled)
        val started = if (enabled) app.startMonitorService() else {
            app.stopMonitorService()
            true
        }
        refreshWatchedCount()
        return started
    }
    /**
     * Probes /auth/user with the stored cookie. Used from 设置 → 诊断 to check,
     * after switching Wi-Fi/mobile data, whether the session survived without
     * waiting for the 5s sync loop to hit a 401.
     */
    suspend fun checkSession(): String {
        return try {
            val user = app.api.getCurrentUser()
            app.settingsRepo.logDiagnostic("AUTH", "会话自检: 有效 (${user.displayName})")
            "会话有效：${user.displayName}"
        } catch (e: retrofit2.HttpException) {
            app.settingsRepo.logDiagnostic("AUTH", "会话自检: HTTP ${e.code()}")
            if (e.code() == 401) "会话已失效（HTTP 401），需要重新登录"
            else "接口异常（HTTP ${e.code()}）"
        } catch (e: Exception) {
            app.settingsRepo.logDiagnostic("AUTH", "会话自检失败: ${e.message ?: e.javaClass.simpleName}")
            "网络错误：${e.message ?: "未知"}"
        }
    }

    fun clearDiagnostics() = app.settingsRepo.clearDiagnostics()

    fun clearFailedImageHosts() = app.settingsRepo.clearFailedImageHosts()

    fun logout(onDone: () -> Unit) {
        viewModelScope.launch {
            app.authRepository.logout()
            app.onLogout()
            onDone()
        }
    }
}
