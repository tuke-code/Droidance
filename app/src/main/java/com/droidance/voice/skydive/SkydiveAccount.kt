// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0
package com.droidance.voice.skydive

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@Serializable
data class SkydiveWorkspace(
    val id: String,
    val title: String,
    val role: String = "",
    val isDefault: Boolean = false
)

@Serializable
data class SkydiveAccountProfile(
    val accountId: String? = null,
    val email: String = "",
    val displayName: String = "",
    val planType: String = "",
    val workspaceName: String = "",
    val workspaces: List<SkydiveWorkspace> = emptyList(),
    val expiresAtMs: Long = 0L
) {
    val label: String
        get() = displayName.ifBlank { email.ifBlank { accountId.orEmpty().take(12) } }
}

internal data class SkydiveCredentials(
    val accessToken: String,
    val accountId: String?
) {
    override fun toString() = "SkydiveCredentials(redacted)"
}

/** Public-client PKCE ChatGPT OAuth session stored under Android Keystore AES-GCM. */
object SkydiveAccount {
    internal const val RETURN_SCHEME = "droidance-skydive"
    internal const val RETURN_HOST = "complete"
    private const val RETURN_URI = "$RETURN_SCHEME://$RETURN_HOST"
    private const val ISSUER = "https://auth.openai.com"
    private const val CLIENT_ID = "app_EMoamEEZ73f0CkXaXp7hrann"
    private const val CALLBACK_HOST = "127.0.0.1"
    private const val CALLBACK_PORT = 1455
    private const val CALLBACK_PATH = "/auth/callback"
    private const val CALLBACK_URI = "http://$CALLBACK_HOST:$CALLBACK_PORT$CALLBACK_PATH"
    private const val CALLBACK_TIMEOUT_MS = 170_000L
    private const val KEYSTORE_ALIAS = "droidance.skydive.login"
    private const val FILE_NAME = "skydive_account.enc"
    private val ACCOUNT_FORMAT = Regex("[A-Za-z0-9_-]{1,128}")
    private val format = Json { ignoreUnknownKeys = true }
    private val lock = Any()
    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    @Serializable
    private data class StoredSession(
        val accessToken: String,
        val refreshToken: String,
        val idToken: String = "",
        val accountId: String? = null,
        val expiresAtMs: Long = 0L,
        val profile: SkydiveAccountProfile = SkydiveAccountProfile()
    ) {
        override fun toString() = "StoredSession(redacted)"
    }

    sealed class LoginError(message: String) : Exception(message) {
        class Cancelled : LoginError("Sign-in cancelled")
        class Timeout : LoginError("Sign-in timed out")
        class BrowserUnavailable : LoginError("No browser available")
        class PortBusy : LoginError("Local sign-in port is busy")
        class InvalidCallback : LoginError("Invalid callback URL")
        class ExchangeFailed(val statusCode: Int) : LoginError("Token exchange failed ($statusCode)")
    }

    private data class PendingLogin(
        val state: String,
        val verifier: String,
        val authorizeUrl: String,
        val codeSignal: CompletableDeferred<String> = CompletableDeferred()
    )

    private val _profile = MutableStateFlow<SkydiveAccountProfile?>(null)
    val profile: StateFlow<SkydiveAccountProfile?> = _profile.asStateFlow()

    private val _pendingUrl = MutableStateFlow<String?>(null)
    val pendingUrl: StateFlow<String?> = _pendingUrl.asStateFlow()

    @Volatile private var activeServer: ServerSocket? = null
    @Volatile private var activeLogin: PendingLogin? = null

    private fun storeFile(context: Context) = AtomicFile(context.applicationContext.noBackupFilesDir.resolve(FILE_NAME))
    private fun cipher() = Cipher.getInstance("AES/GCM/NoPadding")

    private fun secretKey(create: Boolean): SecretKey? = KeyStore.getInstance("AndroidKeyStore").run {
        load(null)
        (getKey(KEYSTORE_ALIAS, null) as SecretKey?) ?: if (!create) null else {
            KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
                init(
                    KeyGenParameterSpec.Builder(
                        KEYSTORE_ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                    )
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .build()
                )
                generateKey()
            }
        }
    }

    private fun readSession(context: Context): StoredSession? = synchronized(lock) {
        val file = storeFile(context)
        if (!file.baseFile.exists()) return null
        return runCatching {
            val bytes = file.readFully()
            if (bytes.size <= 12) return null
            val key = secretKey(create = false) ?: return null
            val c = cipher()
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
            val plain = c.doFinal(bytes, 12, bytes.size - 12).decodeToString()
            format.decodeFromString<StoredSession>(plain)
        }.getOrNull()
    }

    private fun writeSession(context: Context, session: StoredSession) = synchronized(lock) {
        val key = checkNotNull(secretKey(create = true))
        val c = cipher()
        c.init(Cipher.ENCRYPT_MODE, key)
        val ciphertext = c.doFinal(format.encodeToString(session).encodeToByteArray())
        check(c.iv.size == 12)
        val file = storeFile(context)
        val out = file.startWrite()
        try {
            out.write(c.iv)
            out.write(ciphertext)
            file.finishWrite(out)
        } catch (failure: Throwable) {
            file.failWrite(out)
            throw failure
        }
        _profile.value = session.profile
    }

    fun isSignedIn(context: Context): Boolean = synchronized(lock) {
        storeFile(context).baseFile.exists() && loadProfile(context) != null
    }

    fun loadProfile(context: Context): SkydiveAccountProfile? {
        val current = readSession(context)?.profile
        _profile.value = current
        return current
    }

    fun cancelPendingLogin() {
        activeLogin?.codeSignal?.cancel()
        activeLogin = null
        _pendingUrl.value = null
        runCatching { activeServer?.close() }
        activeServer = null
    }

    fun signOut(context: Context) {
        cancelPendingLogin()
        synchronized(lock) {
            storeFile(context).delete()
            runCatching {
                KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(KEYSTORE_ALIAS)
            }
            _profile.value = null
        }
    }

    /** Switches preferred workspace routing ID when the user picks one from JWT organizations. */
    fun selectWorkspace(context: Context, workspaceId: String) {
        synchronized(lock) {
            val session = readSession(context) ?: return
            val target = session.profile.workspaces.firstOrNull { it.id == workspaceId } ?: return
            if (!ACCOUNT_FORMAT.matches(target.id)) return
            val updated = session.copy(
                accountId = target.id,
                profile = session.profile.copy(accountId = target.id, workspaceName = target.title)
            )
            writeSession(context, updated)
        }
    }

    private fun base64Url(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun randomToken(): String = base64Url(ByteArray(32).also { SecureRandom().nextBytes(it) })

    internal fun buildAuthorizeUri(
        state: String,
        codeChallenge: String,
        switching: Boolean,
        currentWorkspaceId: String?
    ): Uri {
        val builder = Uri.parse("$ISSUER/oauth/authorize").buildUpon()
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("client_id", CLIENT_ID)
            .appendQueryParameter("redirect_uri", CALLBACK_URI)
            .appendQueryParameter("scope", "openid profile email offline_access")
            .appendQueryParameter("state", state)
            .appendQueryParameter("code_challenge", codeChallenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("id_token_add_organizations", "true")
            .appendQueryParameter("codex_cli_simplified_flow", "true")
            .appendQueryParameter("originator", "skydroid")
        if (switching) {
            builder.appendQueryParameter("prompt", "select_account")
            currentWorkspaceId?.takeIf(ACCOUNT_FORMAT::matches)?.let {
                builder.appendQueryParameter("current_workspace_id", it)
            }
        }
        return builder.build()
    }

    internal fun parseCallbackCode(rawInput: String, expectedState: String): String? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null
        val normalized = when {
            trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.startsWith("?") -> "$CALLBACK_URI$trimmed"
            trimmed.startsWith("code=", ignoreCase = true) ||
                trimmed.startsWith("state=", ignoreCase = true) -> "$CALLBACK_URI?$trimmed"
            else -> return null
        }
        val query = normalized.substringAfter('?', "")
        if (query.isEmpty()) return null
        val params = query.substringBefore('#').split('&').mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx <= 0) return@mapNotNull null
            val key = java.net.URLDecoder.decode(pair.substring(0, idx), Charsets.UTF_8.name())
            val value = java.net.URLDecoder.decode(pair.substring(idx + 1), Charsets.UTF_8.name())
            key to value
        }.toMap()
        if (params["error"] != null) return null
        if (params["state"] != expectedState) return null
        return params["code"]?.takeIf { it.isNotBlank() }
    }

    /**
     * Completes an active sign-in session from a manually pasted callback URL
     * (for example after authorizing in another browser or on another device).
     */
    fun submitManualCallback(rawInput: String): Boolean {
        val current = activeLogin ?: return false
        val code = parseCallbackCode(rawInput, current.state) ?: return false
        val accepted = current.codeSignal.complete(code)
        if (accepted) {
            runCatching { activeServer?.close() }
            activeServer = null
        }
        return accepted
    }

    /** Re-opens the current pending OAuth URL in the external system browser. */
    fun reopenPendingBrowser(context: Context, activity: Activity?): Boolean {
        val url = _pendingUrl.value ?: return false
        return runCatching {
            openExternalBrowser(activity ?: context, Uri.parse(url))
            true
        }.getOrDefault(false)
    }

    /**
     * Starts a fresh PKCE OAuth session and local loopback listener.
     * When [launchBrowser] is true, opens the full external system browser (avoiding
     * restricted Custom Tabs that may trip Cloudflare checks).
     * When [launchBrowser] is false, generates and exposes the link via [pendingUrl]
     * so the user can copy and authorize in any browser or device.
     */
    suspend fun login(
        context: Context,
        activity: Activity?,
        switching: Boolean = false,
        launchBrowser: Boolean = true,
        titleSuccess: String,
        titleCancelled: String,
        returnHint: String,
        onLinkReady: (String) -> Unit = {}
    ): SkydiveAccountProfile = withContext(Dispatchers.IO) {
        cancelPendingLogin()
        val state = randomToken()
        val verifier = randomToken()
        val challenge = base64Url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        val currentWorkspace = if (switching) readSession(context)?.accountId else null
        val authorizeUri = buildAuthorizeUri(state, challenge, switching, currentWorkspace)
        val authorizeUrl = authorizeUri.toString()
        val pending = PendingLogin(state = state, verifier = verifier, authorizeUrl = authorizeUrl)
        activeLogin = pending
        _pendingUrl.value = authorizeUrl
        onLinkReady(authorizeUrl)

        val code = try {
            receiveAuthorizationCode(
                context = context,
                activity = activity,
                uri = authorizeUri,
                pending = pending,
                launchBrowser = launchBrowser,
                titleSuccess = titleSuccess,
                titleCancelled = titleCancelled,
                returnHint = returnHint
            )
        } finally {
            if (activeLogin === pending) {
                activeLogin = null
                _pendingUrl.value = null
            }
        }

        val session = exchangeToken(
            context = context,
            form = FormBody.Builder()
                .add("grant_type", "authorization_code")
                .add("code", code)
                .add("redirect_uri", CALLBACK_URI)
                .add("code_verifier", verifier)
                .add("client_id", CLIENT_ID)
                .build(),
            previous = null
        )
        session.profile
    }

    private suspend fun receiveAuthorizationCode(
        context: Context,
        activity: Activity?,
        uri: Uri,
        pending: PendingLogin,
        launchBrowser: Boolean,
        titleSuccess: String,
        titleCancelled: String,
        returnHint: String
    ): String {
        val server = ServerSocket()
        var bound = false
        try {
            server.reuseAddress = true
            try {
                server.bind(InetSocketAddress(CALLBACK_HOST, CALLBACK_PORT))
                bound = true
            } catch (_: IOException) {
                // Only fail immediately when we cannot listen AND the user didn't choose copy-link mode.
                if (launchBrowser) throw LoginError.PortBusy()
            }
            if (bound) activeServer = server
            if (launchBrowser) {
                withContext(Dispatchers.Main) {
                    openExternalBrowser(activity ?: context, uri)
                }
            }
            if (!bound) {
                // Still allow completing via pasted callback URL even when port 1455 is busy.
                return pending.codeSignal.await()
            }
            val deadline = SystemClock.elapsedRealtime() + CALLBACK_TIMEOUT_MS
            while (SystemClock.elapsedRealtime() < deadline) {
                if (pending.codeSignal.isCompleted) return pending.codeSignal.await()
                val remaining = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1L).toInt()
                val socket = try {
                    server.soTimeout = minOf(remaining, 1_500)
                    server.accept()
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (e: SocketException) {
                    if (pending.codeSignal.isCompleted) return pending.codeSignal.await()
                    if (server.isClosed) throw LoginError.Cancelled()
                    throw e
                }
                socket.use { client ->
                    client.soTimeout = 3000
                    val requestLine = readRequestLine(client, deadline) ?: return@use
                    if (!requestLine.startsWith("GET $CALLBACK_PATH?")) {
                        sendSimpleResponse(client, 404, "Not found", redirectReturn = false)
                        return@use
                    }
                    val target = requestLine.split(" ").getOrNull(1) ?: return@use
                    val parsed = Uri.parse(target)
                    if (parsed.getQueryParameter("state") != pending.state) {
                        sendSimpleResponse(client, 400, "Invalid state", redirectReturn = false)
                        return@use
                    }
                    val code = parsed.getQueryParameter("code")?.takeIf {
                        it.isNotBlank() && parsed.getQueryParameter("error") == null
                    }
                    if (code != null) {
                        sendHtmlCallbackResponse(
                            client,
                            success = true,
                            title = titleSuccess,
                            hint = returnHint,
                            autoRedirect = true
                        )
                        pending.codeSignal.complete(code)
                        return code
                    }
                    sendHtmlCallbackResponse(
                        client,
                        success = false,
                        title = titleCancelled,
                        hint = returnHint,
                        autoRedirect = true
                    )
                    throw LoginError.Cancelled()
                }
            }
            if (pending.codeSignal.isCompleted) return pending.codeSignal.await()
            throw LoginError.Timeout()
        } catch (cancel: CancellationException) {
            if (pending.codeSignal.isCompleted && !pending.codeSignal.isCancelled) {
                return pending.codeSignal.await()
            }
            throw cancel
        } finally {
            if (activeServer === server) activeServer = null
            runCatching { server.close() }
        }
    }

    /** Opens the full external system browser directly so cookies, passkeys, and Cloudflare trust work normally. */
    private fun openExternalBrowser(context: Context, uri: Uri) {
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (runCatching { context.startActivity(intent) }.isFailure) {
            throw LoginError.BrowserUnavailable()
        }
    }

    private fun readRequestLine(socket: java.net.Socket, deadline: Long): String? = runCatching {
        val input = socket.getInputStream().buffered()
        buildString {
            while (length < 16384 && SystemClock.elapsedRealtime() < deadline) {
                val ch = input.read()
                if (ch < 0 || ch == '\n'.code) break
                if (ch != '\r'.code) append(ch.toChar())
            }
        }
    }.getOrNull()

    private fun sendSimpleResponse(socket: java.net.Socket, code: Int, text: String, redirectReturn: Boolean) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        runCatching {
            val out = socket.getOutputStream()
            val status = if (redirectReturn) "302 Found\r\nLocation: $RETURN_URI" else "$code ${if (code == 404) "Not Found" else "Bad Request"}"
            out.write(
                (
                    "HTTP/1.1 $status\r\n" +
                        "Cache-Control: no-store\r\n" +
                        "Referrer-Policy: no-referrer\r\n" +
                        "Content-Type: text/plain; charset=utf-8\r\n" +
                        "Connection: close\r\n" +
                        "Content-Length: ${bytes.size}\r\n\r\n"
                    ).toByteArray(Charsets.UTF_8)
            )
            out.write(bytes)
            out.flush()
        }
    }

    private fun sendHtmlCallbackResponse(
        socket: java.net.Socket,
        success: Boolean,
        title: String,
        hint: String,
        autoRedirect: Boolean
    ) {
        val escTitle = escapeHtml(title)
        val escHint = escapeHtml(hint)
        val accent = if (success) "#111111" else "#6B7280"
        val badge = if (success) "&#10003;" else "&#215;"
        val redirectTag = if (autoRedirect) {
            "<meta http-equiv=\"refresh\" content=\"0;url=$RETURN_URI\">"
        } else ""
        val html = """
            <!doctype html>
            <html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
            <title>$escTitle</title>$redirectTag
            <style>
              body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;
                   font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,sans-serif;
                   background:#F7F7F8;color:#111111;padding:24px;box-sizing:border-box}
              .card{max-width:340px;width:100%;background:#FFFFFF;border:1px solid #E5E7EB;
                    border-radius:20px;padding:28px 24px;text-align:center;box-shadow:0 8px 30px rgba(0,0,0,.05)}
              .badge{width:48px;height:48px;margin:0 auto 16px;border-radius:50%;background:$accent;
                     color:#FFFFFF;font-size:24px;line-height:48px;font-weight:600}
              h1{font-size:18px;font-weight:600;margin:0 0 8px}
              p{font-size:14px;color:#6B7280;margin:0 0 20px;line-height:1.5}
              a{display:inline-block;padding:10px 20px;border-radius:999px;background:#111111;
                color:#FFFFFF;text-decoration:none;font-size:14px;font-weight:500}
            </style></head>
            <body><div class="card"><div class="badge">$badge</div><h1>$escTitle</h1>
            <p>$escHint</p><a href="$RETURN_URI">Droidance</a></div></body></html>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        runCatching {
            val out = socket.getOutputStream()
            val header = "HTTP/1.1 200 OK\r\n" +
                "Cache-Control: no-store\r\n" +
                "Referrer-Policy: no-referrer\r\n" +
                "Content-Type: text/html; charset=utf-8\r\n" +
                "Connection: close\r\n" +
                "Content-Length: ${html.size}\r\n\r\n"
            out.write(header.toByteArray(Charsets.UTF_8))
            out.write(html)
            out.flush()
        }
    }

    private fun escapeHtml(value: String): String = buildString(value.length) {
        for (ch in value) {
            when (ch) {
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '&' -> append("&amp;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }

    internal fun access(context: Context, forceRefresh: Boolean = false): SkydiveCredentials {
        val current = synchronized(lock) { readSession(context) }
            ?: throw IOException("ChatGPT sign-in required")
        if (!forceRefresh && current.expiresAtMs > System.currentTimeMillis() + 60_000L) {
            return SkydiveCredentials(current.accessToken, current.accountId)
        }
        val refreshed = exchangeToken(
            context = context,
            form = FormBody.Builder()
                .add("grant_type", "refresh_token")
                .add("refresh_token", current.refreshToken)
                .add("client_id", CLIENT_ID)
                .build(),
            previous = current
        )
        return SkydiveCredentials(refreshed.accessToken, refreshed.accountId)
    }

    private fun exchangeToken(context: Context, form: FormBody, previous: StoredSession?): StoredSession {
        val request = Request.Builder()
            .url("$ISSUER/oauth/token")
            .post(form)
            .header("Accept", "application/json")
            .build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw LoginError.ExchangeFailed(response.code)
            val body = response.body?.string().orEmpty()
            if (body.length > 262_144) throw IOException("Oversized token response")
            val json = JSONObject(body)
            val accessToken = json.getString("access_token").also { require(it.isNotBlank()) }
            val refreshToken = json.optString("refresh_token").ifBlank { previous?.refreshToken.orEmpty() }
            val idToken = json.optString("id_token").ifBlank { previous?.idToken.orEmpty() }
            val expiresAtMs = System.currentTimeMillis() + json.optLong("expires_in", 3600L) * 1000L
            val parsedProfile = parseProfile(
                accessToken = accessToken,
                idToken = idToken,
                preferredAccountId = previous?.accountId,
                expiresAtMs = expiresAtMs
            )
            val session = StoredSession(
                accessToken = accessToken,
                refreshToken = refreshToken,
                idToken = idToken,
                accountId = parsedProfile.accountId,
                expiresAtMs = expiresAtMs,
                profile = parsedProfile
            )
            writeSession(context, session)
            return session
        }
    }

    internal fun decodeJwtPayload(jwt: String): JSONObject? {
        val parts = jwt.split('.', limit = 4)
        if (parts.size != 3) return null
        return runCatching {
            val decoded = java.util.Base64.getUrlDecoder().decode(parts[1]).decodeToString()
            JSONObject(decoded)
        }.getOrNull()
    }

    internal fun parseProfile(
        accessToken: String,
        idToken: String,
        preferredAccountId: String?,
        expiresAtMs: Long
    ): SkydiveAccountProfile {
        val accessClaims = decodeJwtPayload(accessToken)
        val idClaims = decodeJwtPayload(idToken)
        val accessAuth = accessClaims?.optJSONObject("https://api.openai.com/auth")
        val idAuth = idClaims?.optJSONObject("https://api.openai.com/auth")
        val accessProfile = accessClaims?.optJSONObject("https://api.openai.com/profile")

        val email = idClaims?.optString("email").orEmpty()
            .ifBlank { accessProfile?.optString("email").orEmpty() }
        val name = idClaims?.optString("name").orEmpty()
            .ifBlank { accessProfile?.optString("name").orEmpty() }

        val tokenAccountId = listOf(accessAuth, idAuth)
            .firstNotNullOfOrNull { auth ->
                (auth?.opt("chatgpt_account_id") as? String)?.takeIf(ACCOUNT_FORMAT::matches)
            }
        val planType = listOf(accessAuth, idAuth)
            .firstNotNullOfOrNull { auth ->
                auth?.optString("chatgpt_plan_type")?.takeIf { it.isNotBlank() }
            }.orEmpty()

        val workspaces = buildList {
            val orgs = idAuth?.optJSONArray("organizations") ?: accessAuth?.optJSONArray("organizations")
            if (orgs != null) {
                for (i in 0 until orgs.length()) {
                    val org = orgs.optJSONObject(i) ?: continue
                    val id = org.optString("id").takeIf(ACCOUNT_FORMAT::matches) ?: continue
                    val title = org.optString("title").ifBlank { id.take(12) }
                    add(
                        SkydiveWorkspace(
                            id = id,
                            title = title,
                            role = org.optString("role"),
                            isDefault = org.optBoolean("is_default", false)
                        )
                    )
                }
            }
        }
        val accountId = tokenAccountId
            ?: preferredAccountId?.takeIf(ACCOUNT_FORMAT::matches)
            ?: workspaces.firstOrNull { it.isDefault }?.id
            ?: workspaces.firstOrNull()?.id
        val workspaceName = workspaces.firstOrNull { it.id == accountId }?.title.orEmpty()
        return SkydiveAccountProfile(
            accountId = accountId,
            email = email,
            displayName = name,
            planType = planType,
            workspaceName = workspaceName,
            workspaces = workspaces,
            expiresAtMs = expiresAtMs
        )
    }
}
