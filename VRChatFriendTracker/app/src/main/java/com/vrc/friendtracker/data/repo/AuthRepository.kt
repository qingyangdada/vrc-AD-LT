package com.vrc.friendtracker.data.repo

import android.util.Base64
import com.vrc.friendtracker.data.api.Network
import com.vrc.friendtracker.data.api.VrChatApiService
import com.vrc.friendtracker.data.api.dto.ApiErrorBody
import com.vrc.friendtracker.data.api.dto.TwoFactorAuthCode
import com.vrc.friendtracker.data.api.dto.UserDto
import com.vrc.friendtracker.data.db.HistoryDao
import com.vrc.friendtracker.data.security.TokenStore
import retrofit2.HttpException
import java.net.URLEncoder

sealed class LoginResult {
    data class Success(val user: UserDto) : LoginResult()
    data class NeedsTwoFactor(val methods: List<String>) : LoginResult()
    data class Failed(val message: String) : LoginResult()
}

class AuthRepository(
    private val api: VrChatApiService,
    private val tokenStore: TokenStore,
    private val settingsRepo: SettingsRepo,
    private val historyDao: HistoryDao,
) {

    /** In-memory only; never persisted. Used to finish the login after 2FA. */
    @Volatile
    private var pendingBasicAuth: String? = null

    @Volatile
    private var pendingMethod: String? = null

    suspend fun login(username: String, password: String): LoginResult {
        val basic = buildBasicAuth(username, password)
        // Fresh attempt: drop the half-finished 2FA state and the previous
        // session. Keeping a stale "auth" cookie here can make a challenge
        // response look like a completed session and is not sent by the login
        // request anyway. Keep twoFactorAuth: it is VRChat's remember-this-device
        // cookie and lets a later login skip 2FA without storing the base32 secret.
        tokenStore.pendingAuthToken = null
        tokenStore.authToken = null
        pendingBasicAuth = null
        pendingMethod = null
        tokenStore.username = username
        settingsRepo.logDiagnostic("LOGIN", "尝试登录账号 $username")
        return try {
            val user = api.login(basic)
            // 2FA accounts get HTTP 200 with requiresTwoFactorAuth in the body.
            val methods = user.requiresTwoFactorAuth.orEmpty().filter { it in SUPPORTED_METHODS }
            if (methods.isNotEmpty()) {
                // Network parks the challenge Set-Cookie in the pending slot.
                // Do not replace it with the normal-session slot: doing that
                // erased the 2FA cookie and made verify return Missing Credentials.
                if (tokenStore.pendingAuthToken == null) {
                    tokenStore.pendingAuthToken = tokenStore.authToken
                }
                tokenStore.authToken = null
                pendingBasicAuth = basic
                pendingMethod = methods.first()
                settingsRepo.logDiagnostic("LOGIN", "需要两步验证(200 响应): $methods")
                return LoginResult.NeedsTwoFactor(methods)
            }
            pendingBasicAuth = null
            pendingMethod = null
            settingsRepo.setOwnDisplayName(user.displayName)
            settingsRepo.logDiagnostic("LOGIN", "登录成功, displayName=${user.displayName}")
            LoginResult.Success(user)
        } catch (e: HttpException) {
            val body = e.response()?.errorBody()?.string()
            settingsRepo.logDiagnostic("LOGIN", "HTTP ${e.code()} body=${body?.take(200)}")
            if (e.code() == 401) {
                val methods = parseRequiresTwoFactor(body)
                if (methods.isNotEmpty()) {
                    pendingBasicAuth = basic
                    pendingMethod = methods.firstOrNull { it in SUPPORTED_METHODS } ?: "totp"
                    settingsRepo.logDiagnostic("LOGIN", "需要两步验证: $methods")
                    return LoginResult.NeedsTwoFactor(methods)
                }
                LoginResult.Failed("用户名或密码错误")
            } else if (e.code() == 429) {
                LoginResult.Failed("请求过于频繁，请稍后再试")
            } else {
                LoginResult.Failed("登录失败 (HTTP ${e.code()})")
            }
        } catch (e: Exception) {
            settingsRepo.logDiagnostic("LOGIN", "异常: ${e.message ?: e.javaClass.simpleName}")
            LoginResult.Failed("网络错误：${e.message ?: "未知"}")
        }
    }

    /** Verifies a 2FA code, then finishes the cookie handshake with GET /auth/user. */
    suspend fun verifyTwoFactor(code: String, method: String? = null): LoginResult {
        val basic = pendingBasicAuth ?: return LoginResult.Failed("登录状态已失效，请重新输入账号密码")
        val effectiveMethod = method?.takeIf { it in SUPPORTED_METHODS } ?: pendingMethod ?: "totp"
        pendingMethod = effectiveMethod
        // The 2FA challenge cookie lives in the pending slot. If it was lost
        // (app killed, another response overwrote it, stale install), fetch a
        // fresh challenge with the same credentials before verifying the code.
        if (tokenStore.pendingAuthToken == null) {
            settingsRepo.logDiagnostic("LOGIN", "2FA 挑战 cookie 丢失，重新发起登录以获取…")
            try {
                val challenge = api.login(basic)
                val methods = challenge.requiresTwoFactorAuth.orEmpty().filter { it in SUPPORTED_METHODS }
                if (methods.isEmpty()) {
                    // No 2FA needed any more: the login already established a session.
                    if (challenge.id.isBlank()) {
                        settingsRepo.logDiagnostic("LOGIN", "重新登录未返回有效账号信息")
                        return LoginResult.Failed("登录状态异常，请重新输入账号密码")
                    }
                    pendingBasicAuth = null
                    pendingMethod = null
                    settingsRepo.setOwnDisplayName(challenge.displayName)
                    settingsRepo.logDiagnostic("LOGIN", "重新登录直接成功（无需 2FA）")
                    return LoginResult.Success(challenge)
                }
                settingsRepo.logDiagnostic("LOGIN", "重新拿到 2FA 挑战: $methods")
            } catch (e: Exception) {
                settingsRepo.logDiagnostic("LOGIN", "重新发起登录失败: ${e.message ?: e.javaClass.simpleName}")
            }
            if (tokenStore.pendingAuthToken == null) {
                return LoginResult.Failed("两步验证会话已过期，请重新点击登录再获取验证码")
            }
        }
        return try {
            val body = TwoFactorAuthCode(code.trim())
            when (effectiveMethod) {
                "otp" -> api.verifyOtp(body)
                "emailOtp" -> api.verifyEmailOtp(body)
                else -> api.verifyTotp(body)
            }
            settingsRepo.logDiagnostic("LOGIN", "2FA($effectiveMethod) 验证通过, 获取账号信息…")
            // Match VRCX: after verify, GET /auth/user with the handshake
            // cookies. A second Basic-auth login is not part of the official flow.
            pendingBasicAuth = null
            pendingMethod = null
            finishLogin()
        } catch (e: HttpException) {
            val errBody = e.response()?.errorBody()?.string()
            settingsRepo.logDiagnostic("LOGIN", "2FA($effectiveMethod) 验证 HTTP ${e.code()} body=${errBody?.take(160)}")
            if (e.code() == 401) {
                val msg = parseErrorMessage(errBody)
                if (msg.contains("Missing Credentials")) LoginResult.Failed("登录会话已失效，请返回重新输入账号密码")
                else if (msg.contains("Invalid")) LoginResult.Failed("验证码错误或已过期，请确认使用的验证方式")
                else LoginResult.Failed("验证码验证失败 (HTTP 401)")
            } else if (e.code() == 429) {
                LoginResult.Failed("请求过于频繁，请稍后再试")
            } else {
                LoginResult.Failed("验证失败 (HTTP ${e.code()})")
            }
        } catch (e: Exception) {
            LoginResult.Failed("网络错误：${e.message ?: "未知"}")
        }
    }

    suspend fun logout() {
        settingsRepo.logDiagnostic("AUTH", "退出登录")
        try {
            api.logout()
        } catch (_: Exception) {
            // Ignore network errors; the local session is cleared regardless.
        }
        // History is kept across logins, so park the notification cursor at the
        // newest event before prefs are wiped: otherwise the next login would
        // re-deliver every recent event as a brand new notification.
        val maxEventId = runCatching { historyDao.maxId() }.getOrDefault(0L)
        val autoLoginWasEnabled = settingsRepo.autoLoginEnabled.value
        tokenStore.clear()
        settingsRepo.clear()
        // Logging out always deletes the saved password. Keep the user's
        // auto-login preference itself so a deliberate "off" stays off.
        settingsRepo.setAutoLoginEnabled(autoLoginWasEnabled)
        settingsRepo.setNotifyCursor(maxEventId)
        pendingBasicAuth = null
        pendingMethod = null
    }

    private suspend fun finishLogin(): LoginResult {
        // The cookie confirmed by the 2FA verify response is the real session
        // cookie. Promote it before GET /auth/user, which sends cookies only.
        val pending = tokenStore.pendingAuthToken
        if (pending != null) {
            tokenStore.authToken = pending
            tokenStore.pendingAuthToken = null
            settingsRepo.logDiagnostic("LOGIN", "沿用 2FA 会话 cookie")
        }
        return try {
            val user = api.getCurrentUser()
            val remainingMethods = user.requiresTwoFactorAuth.orEmpty()
                .filter { it in SUPPORTED_METHODS }
            if (user.id.isBlank() || remainingMethods.isNotEmpty()) {
                settingsRepo.logDiagnostic("LOGIN", "2FA 后未取得有效账号信息 (id=${user.id})")
                return LoginResult.Failed("两步验证已完成，但会话没有建立，请重新登录")
            }
            // twoFactorToken is kept as the remember-this-device cookie.
            settingsRepo.setOwnDisplayName(user.displayName)
            settingsRepo.logDiagnostic("LOGIN", "2FA 后登录成功, displayName=${user.displayName}")
            LoginResult.Success(user)
        } catch (e: HttpException) {
            settingsRepo.logDiagnostic("LOGIN", "2FA 后获取账号信息 HTTP ${e.code()}")
            if (e.code() == 401) LoginResult.Failed("两步验证已完成，但登录会话未建立，请重新登录")
            else LoginResult.Failed("登录失败 (HTTP ${e.code()})")
        } catch (e: Exception) {
            LoginResult.Failed("网络错误：${e.message ?: "未知"}")
        }
    }

    private fun parseErrorMessage(body: String?): String {
        if (body.isNullOrBlank()) return ""
        return try {
            Network.json.decodeFromString<ApiErrorBody>(body).error?.message ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun parseRequiresTwoFactor(body: String?): List<String> {
        if (body.isNullOrBlank()) return emptyList()
        return try {
            Network.json.decodeFromString<ApiErrorBody>(body).error?.requiresTwoFactorAuth ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun buildBasicAuth(username: String, password: String): String {
        val raw = "${URLEncoder.encode(username, "UTF-8")}:${URLEncoder.encode(password, "UTF-8")}"
        return "Basic " + Base64.encodeToString(raw.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
    }

    companion object {
        private val SUPPORTED_METHODS = setOf("totp", "otp", "emailOtp")
    }
}
