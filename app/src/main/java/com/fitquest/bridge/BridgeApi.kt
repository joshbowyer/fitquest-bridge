package com.fitquest.bridge

import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * HTTP client for the FitQuest server.
 *
 * Two responsibilities:
 *  1. Login — POST /auth/device-login with username + password
 *     (and optional TOTP code). Returns a Bearer token on success.
 *  2. Upload — POST /import/batch with a JSON body containing the
 *     FIT file's base64 content. Bearer auth.
 *
 * File reads: the walker either reads via `su` (on rooted
 * devices, where Android's scoped storage blocks the unprivileged
 * process) or directly from a `File` (on non-rooted devices
 * pointed at a public dir). Both code paths end up here with
 * raw bytes that get base64-encoded and POSTed.
 */
class BridgeApi(private val settings: Settings) {

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    /**
     * Result of a device-login attempt. We model the four meaningful
     * outcomes (success, wrong creds, TOTP required, network) as a
     * sealed class so the UI can show specific copy per case.
     */
    sealed class LoginResult {
        data class Success(val username: String) : LoginResult()
        data object InvalidCredentials : LoginResult()
        data object RequiresTotp : LoginResult()
        data class NetworkError(val message: String) : LoginResult()
    }

    fun login(
        serverUrl: String,
        username: String,
        password: String,
        totpCode: String? = null,
    ): LoginResult {
        val normalized = serverUrl.trimEnd('/')
        val url = "$normalized/auth/device-login"
        val payload = JSONObject().apply {
            put("identifier", username)
            put("password", password)
            if (!totpCode.isNullOrBlank()) put("totpCode", totpCode)
        }.toString()

        val request = Request.Builder()
            .url(url)
            .addHeader("Content-Type", "application/json")
            .addHeader("User-Agent", "FitQuestBridge/0.1 (Android)")
            .post(payload.toRequestBody("application/json".toMediaType()))
            .build()

        return try {
            http.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    val json = JSONObject(body)
                    val token = json.getString("token")
                    val userJson = json.optJSONObject("user")
                    val usernameOut = userJson?.optString("username", username) ?: username
                    settings.setCredentials(usernameOut, token)
                    settings.setServer(normalized)
                    LoginResult.Success(usernameOut)
                } else if (response.code == 401 && body.contains("\"requiresTotp\":true")) {
                    LoginResult.RequiresTotp
                } else if (response.code == 401) {
                    LoginResult.InvalidCredentials
                } else {
                    val errMsg = buildString {
                        append("HTTP ${response.code}")
                        append(" at $url")
                        val structured = try { JSONObject(body).optString("error", "") }
                                         catch (e: Exception) { "" }
                        if (structured.isNotEmpty()) {
                            append(" — $structured")
                        } else if (body.isNotEmpty()) {
                            append(" — ${body.take(120)}")
                        }
                    }
                    LoginResult.NetworkError(errMsg)
                }
            }
        } catch (e: java.io.IOException) {
            LoginResult.NetworkError(e.localizedMessage ?: "Network error")
        }
    }

    /**
     * POST a single FIT file to /import/batch with pre-read bytes.
     * The walker reads the file (via su on rooted devices, or via
     * `File.readBytes` on non-rooted) and hands the raw bytes here.
     * The bridge just base64-encodes + POSTs.
     *
     * Returns true on a 2xx response, false otherwise. The caller
     * is expected to log + retry on false; we don't throw because
     * the caller is in a polling coroutine we don't want to crash
     * on a single bad file.
     */
    fun uploadFitFromBytes(filename: String, bytes: ByteArray): Boolean {
        val serverUrl = settings.serverUrl ?: return false
        val token = settings.bearerToken ?: return false
        return postBytes(serverUrl, token, filename, bytes)
    }

    /**
     * Convenience overload that reads from a `File` directly. On
     * rooted devices the bridge usually has the walker read via
     * su and call [uploadFitFromBytes] instead, so this is the
     * non-rooted / public-dir code path.
     */
    fun uploadFitFromFile(file: File): Boolean {
        val bytes = try {
            file.readBytes()
        } catch (e: Exception) {
            return false
        } ?: return false
        return uploadFitFromBytes(file.name, bytes)
    }

    private fun postBytes(
        serverUrl: String,
        token: String,
        filename: String,
        bytes: ByteArray,
    ): Boolean {
        val payload = JSONObject().apply {
            val arr = org.json.JSONArray()
            val fileObj = JSONObject().apply {
                put("filename", filename)
                put("contentBase64", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
            }
            arr.put(fileObj)
            put("files", arr)
            // Tag every upload with `source: "BRIDGE"` so the
            // server can distinguish bridge uploads from web
            // drops on the /import page. The /import/batch
            // endpoint reads this and stamps the resulting
            // Workout rows with importSource = BRIDGE.
            //
            // The server defaults to "WEB" when the field is
            // missing, so this is forward-compatible with older
            // server versions that don't know about importSource.
            put("source", "BRIDGE")
        }.toString()

        val url = "$serverUrl/import/batch"
        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $token")
            .addHeader("Content-Type", "application/json")
            .addHeader("User-Agent", "FitQuestBridge/0.1 (Android)")
            .post(payload.toRequestBody("application/json".toMediaType()))
            .build()

        return try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    val body = response.body?.string().orEmpty()
                    Log.w(
                        "FitQuestBridge",
                        "upload failed for $filename: HTTP ${response.code} body=$body",
                    )
                }
                response.isSuccessful
            }
        } catch (e: Exception) {
            Log.w(
                "FitQuestBridge",
                "upload threw for $filename: ${e.javaClass.simpleName}: ${e.message}",
            )
            false
        }
    }

    /**
     * Revoke the current Bearer token. Best-effort — we always
     * clear local credentials even if the server call fails, so a
     * lost phone can be wiped from /settings → devices without
     * round-tripping through the bridge.
     */
    fun logout() {
        val serverUrl = settings.serverUrl ?: run { settings.clear(); return }
        val token = settings.bearerToken ?: run { settings.clear(); return }
        try {
            val request = Request.Builder()
                .url("$serverUrl/auth/device-logout")
                .addHeader("Authorization", "Bearer $token")
                .addHeader("User-Agent", "FitQuestBridge/0.1 (Android)")
                .post("{}".toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(request).execute().close()
        } catch (_: Exception) {
            // Best-effort; clear locally regardless.
        }
        settings.clear()
    }
}