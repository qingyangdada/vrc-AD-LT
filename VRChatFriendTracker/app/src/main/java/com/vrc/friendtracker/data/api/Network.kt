package com.vrc.friendtracker.data.api

import com.vrc.friendtracker.data.security.TokenStore
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.util.concurrent.TimeUnit

object Network {
    /** Serialises cookie writes: several requests finish concurrently and a
     *  stale response must never overwrite a newer session cookie. */
    private val cookieLock = Any()

    const val BASE_URL = "https://api.vrchat.cloud/api/1/"
    const val USER_AGENT = "VRCFD/1.8.7 (personal friend tracker)"

    val json: Json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        explicitNulls = false
    }

    fun createApi(tokenStore: TokenStore): VrChatApiService {
        val client = OkHttpClient.Builder()
            // A stalled request must not hold the 5s presence loop for half a
            // minute. Uploads keep a longer write budget separately.
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val original = chain.request()
                val isLoginAttempt = original.header("Authorization") != null
                val isVerify2fa = original.url.encodedPath.contains("twofactorauth/")
                val request = original.newBuilder()
                    .header("User-Agent", USER_AGENT)
                    .apply {
                        // Login/verify use the pending 2FA cookie; regular calls use the real session.
                        val authCookie = when {
                            isLoginAttempt || isVerify2fa -> tokenStore.pendingAuthToken
                            else -> tokenStore.authToken
                        }
                        val cookies = buildList {
                            if (authCookie != null) add("auth=$authCookie")
                            // VRCX keeps the whole cookie jar, not just "auth".
                            // twoFactorAuth is the remember-this-device cookie
                            // and belongs on normal API requests too.
                            val twoFactor = tokenStore.twoFactorToken
                            if (twoFactor != null) add("twoFactorAuth=$twoFactor")
                        }
                        if (cookies.isNotEmpty()) header("Cookie", cookies.joinToString("; "))
                    }
                    .build()
                val response = chain.proceed(request)
                captureCookies(response, tokenStore, request)
                logResponse(request, response)
                response
            }
            .build()
        return Retrofit.Builder()
            .baseUrl(BASE_URL)
            .client(client)
            .addConverterFactory(json.asConverterFactory("application/json; charset=utf-8".toMediaType()))
            .build()
            .create(VrChatApiService::class.java)
    }

    /**
     * Persists auth / twoFactorAuth cookies received via Set-Cookie headers.
     *
     * VRChat refreshes the "auth" cookie on ordinary authenticated responses
     * too (sliding session), not just at login. Keeping only the cookie from
     * the login response left the app sending a stale value, which is what
     * produced the "session rejected right after login" / "switching networks
     * logs me out" 401s. Like VRCX, every response now updates the stored
     * session cookie; only the 2FA challenge response is parked in the
     * pending slot.
     */
    private fun captureCookies(response: Response, tokenStore: TokenStore, request: Request) {
        try {
            val isLoginAttempt = request.header("Authorization") != null
            val isVerify2fa = request.url.encodedPath.contains("twofactorauth/")
            // A 2FA challenge (login 401 / 200 with requiresTwoFactorAuth) and the
            // verify call that finishes it both belong to the pending stage: the
            // challenge cookie must stay in pending until AuthRepository promotes
            // it and confirms the session with GET /auth/user.
            val isChallenge =
                (isLoginAttempt && (response.code == 401 || loginNeedsTwoFactor(response))) ||
                (isVerify2fa && tokenStore.pendingAuthToken != null)
            for (cookie in response.headers("Set-Cookie")) {
                val nameValue = cookie.substringBefore(';').trim()
                val split = nameValue.split('=', limit = 2)
                if (split.size != 2) continue
                val name = split[0]
                val value = split[1]
                if (value.isBlank()) continue
                synchronized(cookieLock) {
                    when (name) {
                        "auth" -> {
                            if (isChallenge) {
                                tokenStore.pendingAuthToken = value
                            } else {
                                tokenStore.authToken = value
                                // Only a completed login may clear the challenge slot.
                                // Ordinary background responses (sync, monitor) also
                                // rotate "auth" and used to wipe the pending 2FA cookie,
                                // which made the code verification fail with
                                // "Missing Credentials".
                                if (isLoginAttempt) tokenStore.pendingAuthToken = null
                                // Keep twoFactorAuth: it is VRChat's remember-this-device
                                // cookie, so a later manual login skips the 2FA prompt.
                            }
                            ApiDiagnostics.log("Set-Cookie auth=…${value.takeLast(8)}")
                        }
                        "twoFactorAuth" -> {
                            tokenStore.twoFactorToken = value
                            ApiDiagnostics.log("Set-Cookie twoFactorAuth=…${value.takeLast(8)}")
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Never let cookie handling break the request flow.
        }
    }

    /** True when a 200 login response is really a 2FA challenge. */
    private fun loginNeedsTwoFactor(response: Response): Boolean {
        return try {
            if (!response.isSuccessful) return false
            val body = response.peekBody(32 * 1024).string()
            val marker = "\"requiresTwoFactorAuth\""
            val idx = body.indexOf(marker)
            if (idx < 0) return false
            val rest = body.substring(idx + marker.length).trimStart().removePrefix(":").trimStart()
            rest.startsWith("[") && !rest.startsWith("[]")
        } catch (_: Exception) {
            false
        }
    }

    private fun logResponse(request: Request, response: Response) {
        try {
            val path = request.url.encodedPath
            val relevant = path.endsWith("/auth/user") ||
                path.contains("twofactor") ||
                path.contains("friends") ||
                path.contains("/users/") ||
                path.contains("/worlds/")
            if (response.isSuccessful) {
                if (relevant && (path.endsWith("/auth/user") || path.contains("twofactor"))) {
                    ApiDiagnostics.log("HTTP ${response.code} ${request.method} ${path} ✓")
                }
                if (path.endsWith("/auth/user")) logAuthUserShape(response)
            } else {
                val body = try {
                    response.peekBody(300).string().replace('\n', ' ').take(200)
                } catch (_: Exception) {
                    ""
                }
                ApiDiagnostics.log("HTTP ${response.code} ${request.method} ${path} ← $body")
            }
        } catch (_: Exception) {
            // logging must never break requests
        }
    }

    /**
     * VRChat answers /auth/user with a reduced copy of the account: bio may be
     * empty and presence may read "offline" while the game is running. Logging
     * what the raw body actually contains makes that visible in 诊断信息.
     */
    private fun logAuthUserShape(response: Response) {
        try {
            val body = response.peekBody(16_384).string()
            fun field(name: String): String? =
                Regex("\"$name\"\\s*:\\s*\"([^\"]*)\"").find(body)?.groupValues?.get(1)
            val bioLen = field("bio")?.length
            ApiDiagnostics.log(
                "AUTH/RAW: bio=${if (bioLen == null) "字段缺失" else "${bioLen}字"} · " +
                    "location=${field("location") ?: "无"} · state=${field("state") ?: "无"}",
            )
        } catch (_: Exception) {
            // diagnostics must never break requests
        }
    }
}
