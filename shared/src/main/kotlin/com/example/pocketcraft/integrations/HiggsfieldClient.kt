package com.example.pocketcraft.integrations

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

@Serializable
enum class HiggsfieldAuthMode(val label: String) {
    OAUTH("Account-Login (OAuth 2.0)"),
    API_KEY("Cloud API-Key"),
    BEARER_TOKEN("Manuelles Token"),
}

@Serializable
data class HiggsfieldConfig(
    val mcpEndpoint: String = "https://mcp.higgsfield.ai/mcp",
    val authMode: HiggsfieldAuthMode = HiggsfieldAuthMode.OAUTH,
    val accessToken: String? = null,
    val refreshToken: String? = null,
    val expiresAtEpochMs: Long = 0L,
    val clientId: String? = null,
    val apiKeyId: String = "",
    val apiKeySecret: String = "",
    val manualBearerToken: String = "",
    val tokenEndpoint: String = "https://mcp.higgsfield.ai/oauth2/token",
    val lastUserInfo: String? = null,
) {
    val isConnected: Boolean
        get() = when (authMode) {
            HiggsfieldAuthMode.OAUTH -> !accessToken.isNullOrBlank()
            HiggsfieldAuthMode.API_KEY -> apiKeyId.isNotBlank() && apiKeySecret.isNotBlank()
            HiggsfieldAuthMode.BEARER_TOKEN -> manualBearerToken.isNotBlank()
        }
}

data class HiggsfieldToolInfo(
    val name: String,
    val description: String,
    val inputSchemaJson: String = "{}",
)

data class HiggsfieldToolResult(
    val isError: Boolean,
    val text: String,
    val mediaUrls: List<String>,
    val rawJson: String,
)

/**
 * Vollständiger Higgsfield-MCP-Client (OAuth 2.0 PKCE + Streamable HTTP MCP + Cloud API-Key Fallback).
 *
 * Läuft ohne externe HTTP-Bibliotheken nur mit `java.net.HttpURLConnection` & `ServerSocket`,
 * funktioniert daher identisch auf Android (Pixel 9), macOS, Linux und Headless-Servern.
 */
object HiggsfieldClient {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private val rpcId = AtomicInteger(1)
    private val oauthScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var pendingOAuthRedirect: CompletableDeferred<String>? = null
    private val urlRegex = Regex("""https?://[^\s"'<>)\]}]+""", RegexOption.IGNORE_CASE)
    private val mediaExtRegex = Regex("""\.(png|jpe?g|webp|mp4|mov|webm)(\?|$)""", RegexOption.IGNORE_CASE)

    /** Leitet einen Android-Deep-Link (`pocketcraft://oauth/callback?code=...`) an den wartenden OAuth-Flow weiter. */
    fun handleOAuthRedirectUrl(url: String): Boolean {
        val deferred = pendingOAuthRedirect ?: return false
        if (!url.startsWith("pocketcraft://oauth/callback", ignoreCase = true)) return false
        return deferred.complete(url)
    }

    fun configFile(appDataDir: File): File =
        File(File(appDataDir, "integrations").apply { mkdirs() }, "higgsfield.json")

    fun loadConfig(appDataDir: File): HiggsfieldConfig {
        val file = configFile(appDataDir)
        if (!file.isFile) return HiggsfieldConfig()
        return runCatching {
            json.decodeFromString(HiggsfieldConfig.serializer(), file.readText())
        }.getOrDefault(HiggsfieldConfig())
    }

    fun saveConfig(appDataDir: File, config: HiggsfieldConfig) {
        val file = configFile(appDataDir)
        file.parentFile?.mkdirs()
        file.writeText(json.encodeToString(HiggsfieldConfig.serializer(), config))
        // Auf POSIX-Systemen Zugriffsrechte für Credentials einschränken
        runCatching {
            file.setReadable(false, false)
            file.setWritable(false, false)
            file.setReadable(true, true)
            file.setWritable(true, true)
        }
    }

    fun logout(appDataDir: File): HiggsfieldConfig {
        val cleared = HiggsfieldConfig(
            mcpEndpoint = loadConfig(appDataDir).mcpEndpoint,
            authMode = HiggsfieldAuthMode.OAUTH,
        )
        saveConfig(appDataDir, cleared)
        return cleared
    }

    /** Erzeugt einen kryptographisch sicheren PKCE `code_verifier` (RFC 7636). */
    fun generateCodeVerifier(): String {
        val bytes = ByteArray(48)
        SecureRandom().nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /** Berechnet die S256 `code_challenge` aus einem `code_verifier`. */
    fun computeCodeChallengeS256(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(verifier.toByteArray(StandardCharsets.US_ASCII))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    /** Parst OAuth-Discovery-Antworten oder liefert die offiziellen Higgsfield-Defaults. */
    private data class OAuthMetadata(
        val authorizationEndpoint: String,
        val tokenEndpoint: String,
        val registrationEndpoint: String,
    )

    private fun discoverOAuthMetadata(mcpEndpoint: String): OAuthMetadata {
        val base = mcpEndpoint.removeSuffix("/").removeSuffix("/mcp")
        val candidates = listOf(
            "$base/.well-known/oauth-authorization-server",
            "https://mcp.higgsfield.ai/.well-known/oauth-authorization-server",
        )
        for (url in candidates) {
            val res = httpGet(url)
            if (res != null && res.first in 200..299) {
                val parsed = runCatching { json.parseToJsonElement(res.second).jsonObject }.getOrNull()
                if (parsed != null) {
                    val auth = parsed["authorization_endpoint"]?.jsonPrimitive?.contentOrNull
                    val tok = parsed["token_endpoint"]?.jsonPrimitive?.contentOrNull
                    val reg = parsed["registration_endpoint"]?.jsonPrimitive?.contentOrNull
                    if (!auth.isNullOrBlank() && !tok.isNullOrBlank()) {
                        return OAuthMetadata(
                            authorizationEndpoint = auth,
                            tokenEndpoint = tok,
                            registrationEndpoint = reg ?: "$base/oauth2/register",
                        )
                    }
                }
            }
        }
        return OAuthMetadata(
            authorizationEndpoint = "$base/oauth2/authorize",
            tokenEndpoint = "$base/oauth2/token",
            registrationEndpoint = "$base/oauth2/register",
        )
    }

    /**
     * Führt den vollständigen OAuth 2.0 Authorization-Code-Flow mit PKCE aus.
     * - Auf Android (`preferCustomScheme = true`) wird zuerst der stabile Deep-Link
     *   `pocketcraft://oauth/callback` per Dynamic Client Registration genutzt, damit der
     *   Android-App-Freezer keinen lokalen Socket abwürgen kann.
     * - Lehnt der Server Custom-Schemes ab (oder auf Desktop), fällt der Flow automatisch auf
     *   einen robusten Loopback-`ServerSocket` mit Schleife (ignoriert leere Preconnect-/Favicon-Requests) zurück.
     * Der gesamte Flow läuft in [oauthScope], sodass Hintergrundwechsel/Dialog-Recomposition ihn nicht abbrechen.
     */
    suspend fun startOAuthLogin(
        appDataDir: File,
        endpoint: String = "https://mcp.higgsfield.ai/mcp",
        preferCustomScheme: Boolean = false,
        openBrowser: (String) -> Boolean,
        onStatus: (String) -> Unit,
    ): Result<HiggsfieldConfig> = oauthScope.async {
        var server: ServerSocket? = null
        try {
            onStatus("Suche Higgsfield OAuth-Endpunkte…")
            val meta = discoverOAuthMetadata(endpoint)

            var useCustomScheme = false
            var redirectUri: String
            var clientId: String? = null

            if (preferCustomScheme) {
                val customUri = "pocketcraft://oauth/callback"
                onStatus("Registriere PocketCraft (Android Deep-Link)…")
                val regCustom = registerOAuthClient(meta.registrationEndpoint, customUri)
                if (regCustom != null) {
                    clientId = regCustom
                    redirectUri = customUri
                    useCustomScheme = true
                } else {
                    server = ServerSocket(0, 8, InetAddress.getLoopbackAddress()).apply {
                        soTimeout = 300_000
                    }
                    redirectUri = "http://127.0.0.1:${server.localPort}/callback"
                    onStatus("Registriere PocketCraft (Loopback)…")
                    clientId = registerOAuthClient(meta.registrationEndpoint, redirectUri)
                }
            } else {
                server = ServerSocket(0, 8, InetAddress.getLoopbackAddress()).apply {
                    soTimeout = 300_000
                }
                redirectUri = "http://127.0.0.1:${server.localPort}/callback"
                onStatus("Registriere PocketCraft als OAuth-Client…")
                clientId = registerOAuthClient(meta.registrationEndpoint, redirectUri)
            }

            if (clientId.isNullOrBlank()) {
                return@async Result.failure(
                    IllegalStateException(
                        "Dynamische Client-Registrierung bei Higgsfield fehlgeschlagen. " +
                            "Nutze alternativ den Cloud API-Key oder Bearer-Token.",
                    ),
                )
            }

            val verifier = generateCodeVerifier()
            val challenge = computeCodeChallengeS256(verifier)
            val state = generateCodeVerifier().take(24)

            val authUrl = meta.authorizationEndpoint + "?" + listOf(
                "response_type" to "code",
                "client_id" to clientId,
                "redirect_uri" to redirectUri,
                "code_challenge" to challenge,
                "code_challenge_method" to "S256",
                "state" to state,
            ).joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }

            val redirectDeferred = if (useCustomScheme) {
                CompletableDeferred<String>().also { pendingOAuthRedirect = it }
            } else {
                null
            }

            onStatus("Öffne Browser für Higgsfield-Login…")
            if (!openBrowser(authUrl)) {
                pendingOAuthRedirect = null
                return@async Result.failure(IllegalStateException("Browser konnte nicht geöffnet werden."))
            }

            val queryParams: Map<String, String> = if (redirectDeferred != null) {
                onStatus("Warte auf Higgsfield-Bestätigung (Deep-Link)…")
                val callbackUrl = try {
                    withTimeoutOrNull(300_000L) { redirectDeferred.await() }
                } finally {
                    pendingOAuthRedirect = null
                } ?: return@async Result.failure(IllegalStateException("Zeitüberschreitung beim Warten auf Higgsfield-Login."))
                parseQuery(callbackUrl.substringAfter('?', ""))
            } else {
                val activeServer = server ?: return@async Result.failure(IllegalStateException("Loopback-Server nicht gestartet."))
                onStatus("Warte auf Bestätigung im Browser (Port ${activeServer.localPort})…")
                var foundParams: Map<String, String>? = null
                val deadline = System.currentTimeMillis() + 300_000L
                while (foundParams == null && System.currentTimeMillis() < deadline) {
                    val remaining = (deadline - System.currentTimeMillis()).coerceIn(1_000L, 300_000L).toInt()
                    activeServer.soTimeout = remaining
                    val socket = activeServer.accept()
                    socket.use { client ->
                        client.soTimeout = 5_000
                        val requestLine = runCatching { client.getInputStream().bufferedReader().readLine() }.getOrNull().orEmpty()
                        val path = requestLine.split(' ').getOrNull(1).orEmpty()
                        if (!path.startsWith("/callback")) {
                            val notFound = "HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n"
                            runCatching {
                                client.getOutputStream().write(notFound.toByteArray(StandardCharsets.US_ASCII))
                                client.getOutputStream().flush()
                            }
                            return@use
                        }
                        val params = parseQuery(path.substringAfter('?', ""))
                        val ok = params.containsKey("code") && params["state"] == state
                        val bounceJs = if (preferCustomScheme && ok) {
                            "<script>setTimeout(function(){window.location='pocketcraft://oauth/done';},300);</script>"
                        } else {
                            ""
                        }
                        val body = if (ok) {
                            "<html><body style='background:#090B10;color:#E2E8F0;font-family:sans-serif;text-align:center;padding:48px'>" +
                                "<h2 style='color:#00E5FF'>✓ Mit Higgsfield verbunden</h2>" +
                                "<p>Du kannst dieses Browser-Fenster jetzt schließen und zu PocketCraft zurückkehren.</p>$bounceJs</body></html>"
                        } else {
                            "<html><body style='background:#090B10;color:#FCA5A5;font-family:sans-serif;text-align:center;padding:48px'>" +
                                "<h2>Anmeldung fehlgeschlagen</h2><p>${params["error_description"] ?: params["error"] ?: "Ungültiger State."}</p></body></html>"
                        }
                        val bytes = body.toByteArray(StandardCharsets.UTF_8)
                        val httpResp = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n" +
                            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                        client.getOutputStream().write(httpResp.toByteArray(StandardCharsets.US_ASCII))
                        client.getOutputStream().write(bytes)
                        client.getOutputStream().flush()
                        foundParams = params
                    }
                }
                foundParams ?: return@async Result.failure(IllegalStateException("Zeitüberschreitung beim Warten auf den Browser-Callback."))
            }

            val code = queryParams["code"]
            if (code.isNullOrBlank() || queryParams["state"] != state) {
                return@async Result.failure(
                    IllegalStateException(queryParams["error_description"] ?: queryParams["error"] ?: "Kein gültiger OAuth-Code erhalten."),
                )
            }

            onStatus("Tausche Login-Code gegen Zugangstoken…")
            val form = listOf(
                "grant_type" to "authorization_code",
                "code" to code,
                "redirect_uri" to redirectUri,
                "client_id" to clientId,
                "code_verifier" to verifier,
            ).joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }

            val tokResp = httpPostForm(meta.tokenEndpoint, form)
                ?: return@async Result.failure(IllegalStateException("Token-Endpunkt nicht erreichbar."))
            if (tokResp.first !in 200..299) {
                return@async Result.failure(IllegalStateException("Token-Tausch fehlgeschlagen (HTTP ${tokResp.first}): ${tokResp.second.take(240)}"))
            }
            val tokObj = json.parseToJsonElement(tokResp.second).jsonObject
            val access = tokObj["access_token"]?.jsonPrimitive?.contentOrNull
                ?: return@async Result.failure(IllegalStateException("Antwort enthält kein access_token."))
            val refresh = tokObj["refresh_token"]?.jsonPrimitive?.contentOrNull
            val expiresInSec = tokObj["expires_in"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 3600L

            val saved = HiggsfieldConfig(
                mcpEndpoint = endpoint,
                authMode = HiggsfieldAuthMode.OAUTH,
                accessToken = access,
                refreshToken = refresh,
                expiresAtEpochMs = System.currentTimeMillis() + expiresInSec * 1000L,
                clientId = clientId,
                tokenEndpoint = meta.tokenEndpoint,
                lastUserInfo = "OAuth verbunden",
            )
            saveConfig(appDataDir, saved)
            Result.success(saved)
        } catch (e: Exception) {
            pendingOAuthRedirect = null
            Result.failure(e)
        } finally {
            runCatching { server?.close() }
        }
    }.await()

    private fun registerOAuthClient(registrationEndpoint: String, redirectUri: String): String? {
        val regPayload = buildJsonObject {
            put("client_name", "PocketCraft")
            put("redirect_uris", JsonArray(listOf(JsonPrimitive(redirectUri))))
            put("grant_types", JsonArray(listOf(JsonPrimitive("authorization_code"), JsonPrimitive("refresh_token"))))
            put("response_types", JsonArray(listOf(JsonPrimitive("code"))))
            put("token_endpoint_auth_method", "none")
        }.toString()
        val regResp = httpPostJson(registrationEndpoint, regPayload, emptyMap()) ?: return null
        if (regResp.first !in 200..299) return null
        return runCatching {
            json.parseToJsonElement(regResp.second).jsonObject["client_id"]?.jsonPrimitive?.contentOrNull
        }.getOrNull()
    }

    /** Erneuert ein ablaufendes OAuth-Token automatisch, sofern ein `refresh_token` vorhanden ist. */
    suspend fun ensureValidToken(appDataDir: File): HiggsfieldConfig = withContext(Dispatchers.IO) {
        val cfg = loadConfig(appDataDir)
        if (cfg.authMode != HiggsfieldAuthMode.OAUTH) return@withContext cfg
        if (cfg.refreshToken.isNullOrBlank() || cfg.clientId.isNullOrBlank()) return@withContext cfg
        if (System.currentTimeMillis() + 60_000L < cfg.expiresAtEpochMs) return@withContext cfg

        val form = listOf(
            "grant_type" to "refresh_token",
            "refresh_token" to cfg.refreshToken,
            "client_id" to cfg.clientId,
        ).joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }
        val resp = httpPostForm(cfg.tokenEndpoint, form) ?: return@withContext cfg
        if (resp.first !in 200..299) return@withContext cfg
        val obj = runCatching { json.parseToJsonElement(resp.second).jsonObject }.getOrNull() ?: return@withContext cfg
        val newAccess = obj["access_token"]?.jsonPrimitive?.contentOrNull ?: return@withContext cfg
        val newRefresh = obj["refresh_token"]?.jsonPrimitive?.contentOrNull ?: cfg.refreshToken
        val expiresIn = obj["expires_in"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 3600L
        cfg.copy(
            accessToken = newAccess,
            refreshToken = newRefresh,
            expiresAtEpochMs = System.currentTimeMillis() + expiresIn * 1000L,
        ).also { saveConfig(appDataDir, it) }
    }

    private fun authHeaders(cfg: HiggsfieldConfig): Map<String, String> = when (cfg.authMode) {
        HiggsfieldAuthMode.OAUTH -> cfg.accessToken?.takeIf { it.isNotBlank() }
            ?.let { mapOf("Authorization" to "Bearer $it") } ?: emptyMap()
        HiggsfieldAuthMode.BEARER_TOKEN -> cfg.manualBearerToken.takeIf { it.isNotBlank() }
            ?.let { mapOf("Authorization" to "Bearer $it") } ?: emptyMap()
        HiggsfieldAuthMode.API_KEY -> if (cfg.apiKeyId.isNotBlank() && cfg.apiKeySecret.isNotBlank()) {
            mapOf("Authorization" to "Key ${cfg.apiKeyId}:${cfg.apiKeySecret}")
        } else {
            emptyMap()
        }
    }

    /**
     * Öffnet eine MCP Streamable-HTTP-Sitzung (JSON-RPC 2.0) zu `https://mcp.higgsfield.ai/mcp`.
     */
    class McpSession(
        private val endpoint: String,
        private val headers: Map<String, String>,
    ) {
        private var sessionId: String? = null

        private fun baseHeaders(): Map<String, String> = buildMap {
            putAll(headers)
            put("Accept", "application/json, text/event-stream")
            sessionId?.let { put("Mcp-Session-Id", it) }
        }

        fun initialize(): Result<Unit> {
            val payload = buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", rpcId.getAndIncrement())
                put("method", "initialize")
                put("params", buildJsonObject {
                    put("protocolVersion", "2025-03-26")
                    put("capabilities", buildJsonObject {})
                    put("clientInfo", buildJsonObject {
                        put("name", "PocketCraft")
                        put("version", "1.7.0")
                    })
                })
            }.toString()
            val resp = httpPostJsonWithHeaders(endpoint, payload, baseHeaders())
                ?: return Result.failure(IllegalStateException("Higgsfield MCP-Server nicht erreichbar."))
            if (resp.code !in 200..299) {
                return Result.failure(IllegalStateException("MCP initialize fehlgeschlagen (HTTP ${resp.code}): ${resp.body.take(260)}"))
            }
            resp.headers.entries.firstOrNull { it.key.equals("Mcp-Session-Id", ignoreCase = true) }
                ?.value?.firstOrNull()?.let { sessionId = it }

            val notif = buildJsonObject {
                put("jsonrpc", "2.0")
                put("method", "notifications/initialized")
            }.toString()
            httpPostJsonWithHeaders(endpoint, notif, baseHeaders())
            return Result.success(Unit)
        }

        fun listTools(): Result<List<HiggsfieldToolInfo>> {
            val payload = buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", rpcId.getAndIncrement())
                put("method", "tools/list")
                put("params", buildJsonObject {})
            }.toString()
            val resp = httpPostJsonWithHeaders(endpoint, payload, baseHeaders())
                ?: return Result.failure(IllegalStateException("MCP tools/list nicht erreichbar."))
            if (resp.code !in 200..299) {
                return Result.failure(IllegalStateException("MCP tools/list HTTP ${resp.code}: ${resp.body.take(240)}"))
            }
            return runCatching { parseToolsListPayload(resp.body) }
        }

        fun callTool(name: String, arguments: JsonObject): Result<HiggsfieldToolResult> {
            val payload = buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", rpcId.getAndIncrement())
                put("method", "tools/call")
                put("params", buildJsonObject {
                    put("name", name)
                    put("arguments", arguments)
                })
            }.toString()
            val resp = httpPostJsonWithHeaders(endpoint, payload, baseHeaders())
                ?: return Result.failure(IllegalStateException("MCP tools/call '$name' nicht erreichbar."))
            if (resp.code !in 200..299) {
                return Result.failure(IllegalStateException("MCP '$name' HTTP ${resp.code}: ${resp.body.take(260)}"))
            }
            return runCatching { parseToolCallPayload(resp.body) }
        }
    }

    /**
     * Extrahiert die JSON-RPC-Nutzlast sowohl aus direktem `application/json` als auch aus
     * `text/event-stream` (SSE `data: {...}` Zeilen).
     */
    fun extractJsonFromMcpBody(rawBody: String): String {
        val trimmed = rawBody.trim()
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) return trimmed
        val dataLines = trimmed.lineSequence()
            .filter { it.startsWith("data:") }
            .map { it.removePrefix("data:").trim() }
            .filter { it.isNotEmpty() && it != "[DONE]" }
            .toList()
        return dataLines.lastOrNull { it.startsWith("{") } ?: trimmed
    }

    fun parseToolsListPayload(rawBody: String): List<HiggsfieldToolInfo> {
        val body = extractJsonFromMcpBody(rawBody)
        val root = json.parseToJsonElement(body).jsonObject
        val toolsArray = root["result"]?.jsonObject?.get("tools")?.jsonArray
            ?: root["tools"]?.jsonArray
            ?: return emptyList()
        return toolsArray.mapNotNull { elem ->
            val obj = elem.jsonObject
            val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val desc = obj["description"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val schema = obj["inputSchema"]?.toString() ?: "{}"
            HiggsfieldToolInfo(name, desc, schema)
        }
    }

    fun parseToolCallPayload(rawBody: String): HiggsfieldToolResult {
        val body = extractJsonFromMcpBody(rawBody)
        val root = json.parseToJsonElement(body).jsonObject
        val errObj = root["error"]?.jsonObject
        if (errObj != null) {
            return HiggsfieldToolResult(
                isError = true,
                text = errObj["message"]?.jsonPrimitive?.contentOrNull ?: errObj.toString(),
                mediaUrls = emptyList(),
                rawJson = body,
            )
        }
        val result = root["result"]?.jsonObject ?: root
        val isError = result["isError"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
        val texts = mutableListOf<String>()
        result["content"]?.jsonArray?.forEach { item ->
            val o = item.jsonObject
            o["text"]?.jsonPrimitive?.contentOrNull?.let { texts.add(it) }
            o["url"]?.jsonPrimitive?.contentOrNull?.let { texts.add(it) }
        }
        val combinedText = if (texts.isNotEmpty()) texts.joinToString("\n") else result.toString()
        val foundUrls = urlRegex.findAll(combinedText + "\n" + body)
            .map { it.value.trimEnd('.', ',', ';') }
            .distinct()
            .filter { mediaExtRegex.containsMatchIn(it) || it.contains("cdn", ignoreCase = true) || it.contains("cloudfront", ignoreCase = true) }
            .toList()
        return HiggsfieldToolResult(isError = isError, text = combinedText, mediaUrls = foundUrls, rawJson = body)
    }

    /** Ruft die verfügbaren MCP-Tools mit automatischem Token-Refresh ab. */
    suspend fun listTools(appDataDir: File): Result<List<HiggsfieldToolInfo>> = withContext(Dispatchers.IO) {
        val cfg = ensureValidToken(appDataDir)
        if (!cfg.isConnected) return@withContext Result.failure(IllegalStateException("Bitte zuerst mit Higgsfield verbinden."))
        val session = McpSession(cfg.mcpEndpoint, authHeaders(cfg))
        session.initialize().getOrElse { return@withContext Result.failure(it) }
        session.listTools()
    }

    /** Führt ein einzelnes MCP-Tool mit JSON-Argumenten aus. */
    suspend fun callTool(
        appDataDir: File,
        toolName: String,
        argumentsJson: String,
    ): Result<HiggsfieldToolResult> = withContext(Dispatchers.IO) {
        val cfg = ensureValidToken(appDataDir)
        if (!cfg.isConnected) return@withContext Result.failure(IllegalStateException("Bitte zuerst mit Higgsfield verbinden."))
        val args = runCatching {
            val trimmed = argumentsJson.trim()
            if (trimmed.isEmpty()) buildJsonObject {} else json.parseToJsonElement(trimmed).jsonObject
        }.getOrElse { return@withContext Result.failure(IllegalArgumentException("Ungültiges JSON in Argumenten: ${it.message}")) }
        val session = McpSession(cfg.mcpEndpoint, authHeaders(cfg))
        session.initialize().getOrElse { return@withContext Result.failure(it) }
        session.callTool(toolName, args)
    }

    /** Fragt das aktuelle Credit-Guthaben über den MCP-Server ab. */
    suspend fun fetchBalance(appDataDir: File): Result<String> = withContext(Dispatchers.IO) {
        val cfg = ensureValidToken(appDataDir)
        if (!cfg.isConnected) return@withContext Result.failure(IllegalStateException("Nicht verbunden."))
        val session = McpSession(cfg.mcpEndpoint, authHeaders(cfg))
        session.initialize().getOrElse { return@withContext Result.failure(it) }
        val tools = session.listTools().getOrElse { return@withContext Result.failure(it) }
        val balanceTool = tools.firstOrNull { it.name.contains("balance", ignoreCase = true) }
            ?: return@withContext Result.success("Verbunden (${tools.size} MCP-Tools gefunden).")
        val res = session.callTool(balanceTool.name, buildJsonObject {}).getOrElse { return@withContext Result.failure(it) }
        Result.success(res.text.take(280))
    }

    /**
     * Erzeugt ein Hintergrundbild oder Hintergrundvideo über Higgsfield MCP, pollt bei asynchronen
     * Render-Jobs automatisch auf Fertigstellung und lädt die Datei lokal herunter.
     */
    suspend fun generateBackgroundMedia(
        appDataDir: File,
        prompt: String,
        mediaType: String, // "image" oder "video"
        aspectRatio: String,
        onStatus: (String) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        val cfg = ensureValidToken(appDataDir)
        if (!cfg.isConnected) return@withContext Result.failure(IllegalStateException("Bitte zuerst mit Higgsfield einloggen."))

        val session = McpSession(cfg.mcpEndpoint, authHeaders(cfg))
        onStatus("Verbinde mit Higgsfield MCP…")
        session.initialize().getOrElse { return@withContext Result.failure(it) }

        onStatus("Suche passendes Generierungs-Tool…")
        val tools = session.listTools().getOrElse { return@withContext Result.failure(it) }
        val targetTool = if (mediaType == "video") {
            tools.firstOrNull { it.name.contains("generate_video", ignoreCase = true) && !it.name.contains("batch", ignoreCase = true) }
                ?: tools.firstOrNull { it.name.contains("video", ignoreCase = true) }
        } else {
            tools.firstOrNull { it.name.contains("generate_image", ignoreCase = true) && !it.name.contains("batch", ignoreCase = true) }
                ?: tools.firstOrNull { it.name.contains("image", ignoreCase = true) }
        } ?: return@withContext Result.failure(
            IllegalStateException("Kein passendes ${mediaType}-Tool auf dem Higgsfield MCP-Server gefunden (${tools.size} Tools geprüft)."),
        )

        onStatus("Starte ${if (mediaType == "video") "Video" else "Bild"}-Generierung (${targetTool.name})…")
        // Higgsfield MCP erwartet die Argumente gekapselt unter `params` (mit `model: "auto"` als Default).
        val usesParamsEnvelope = targetTool.inputSchemaJson.contains("\"params\"")
        val genArgs = if (usesParamsEnvelope) {
            buildJsonObject {
                put("params", buildJsonObject {
                    put("model", "auto")
                    put("prompt", prompt)
                    put("aspect_ratio", aspectRatio)
                })
            }
        } else {
            buildJsonObject {
                put("prompt", prompt)
                put("aspect_ratio", aspectRatio)
            }
        }
        var res = session.callTool(targetTool.name, genArgs).getOrElse { return@withContext Result.failure(it) }
        if (res.isError) return@withContext Result.failure(IllegalStateException(res.text))

        // Falls der Job asynchron läuft, Status-Tool suchen und pollen (`jobId` oder `jobs_wait`)
        if (res.mediaUrls.isEmpty()) {
            val statusTool = tools.firstOrNull { it.name == "job_status" || it.name.contains("job_status", ignoreCase = true) }
                ?: tools.firstOrNull { it.name == "jobs_wait" || it.name.contains("jobs_wait", ignoreCase = true) }
            val jobId = Regex(""""(?:job_id|jobId|id)"\s*:\s*"([0-9a-fA-F-]{12,})"""").find(res.rawJson)?.groupValues?.get(1)
                ?: Regex(""""(?:job_id|jobId|id)"\s*:\s*"([0-9a-fA-F-]{12,})"""").find(res.text)?.groupValues?.get(1)
            if (statusTool != null && !jobId.isNullOrBlank()) {
                for (attempt in 1..24) {
                    onStatus("Higgsfield rendert… (${attempt * 5}s)")
                    delay(5_000L)
                    val pollArgs = when {
                        statusTool.name.contains("jobs_wait", ignoreCase = true) -> buildJsonObject {
                            put("jobs", JsonArray(listOf(buildJsonObject {
                                put("index", 0)
                                put("job_id", jobId)
                            })))
                            put("timeout_seconds", 10)
                        }
                        statusTool.inputSchemaJson.contains("\"jobId\"") -> buildJsonObject {
                            put("jobId", jobId)
                            put("sync", true)
                        }
                        else -> buildJsonObject { put("job_id", jobId) }
                    }
                    val poll = session.callTool(statusTool.name, pollArgs).getOrNull() ?: continue
                    if (poll.mediaUrls.isNotEmpty()) {
                        res = poll
                        break
                    }
                }
            }
        }

        val mediaUrl = res.mediaUrls.firstOrNull()
            ?: return@withContext Result.failure(
                IllegalStateException("Antwort erhalten, aber noch keine Medien-URL: ${res.text.take(260)}"),
            )

        onStatus("Lade generierte Datei herunter…")
        val downloadDir = File(appDataDir, "higgsfield_assets").apply { mkdirs() }
        val ext = when {
            mediaUrl.contains(".mp4", ignoreCase = true) -> "mp4"
            mediaUrl.contains(".webm", ignoreCase = true) -> "webm"
            mediaUrl.contains(".webp", ignoreCase = true) -> "webp"
            mediaUrl.contains(".jpg", ignoreCase = true) || mediaUrl.contains(".jpeg", ignoreCase = true) -> "jpg"
            mediaType == "video" -> "mp4"
            else -> "png"
        }
        val targetFile = File(downloadDir, "hf_${System.currentTimeMillis()}.$ext")
        downloadFile(mediaUrl, targetFile).getOrElse { return@withContext Result.failure(it) }
        onStatus("✓ Gespeichert: ${targetFile.name}")
        Result.success(targetFile)
    }

    private fun downloadFile(urlStr: String, target: File): Result<File> = runCatching {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) error("Download fehlgeschlagen (HTTP $code)")
            conn.inputStream.use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            target
        } finally {
            conn.disconnect()
        }
    }

    private data class HttpResponse(val code: Int, val body: String, val headers: Map<String, List<String>>)

    private fun httpGet(urlStr: String): Pair<Int, String>? = runCatching {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 15_000
        }
        try {
            val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
            conn.responseCode to (stream?.bufferedReader()?.use { it.readText() }.orEmpty())
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    private fun httpPostJson(urlStr: String, jsonBody: String, headers: Map<String, String>): Pair<Int, String>? =
        httpPostJsonWithHeaders(urlStr, jsonBody, headers)?.let { it.code to it.body }

    private fun httpPostJsonWithHeaders(
        urlStr: String,
        jsonBody: String,
        headers: Map<String, String>,
    ): HttpResponse? = runCatching {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 15_000
            readTimeout = 60_000
            setRequestProperty("Content-Type", "application/json")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        try {
            conn.outputStream.use { it.write(jsonBody.toByteArray(StandardCharsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            HttpResponse(code, body, conn.headerFields.filterKeys { it != null })
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    private fun httpPostForm(urlStr: String, formBody: String): Pair<Int, String>? = runCatching {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        }
        try {
            conn.outputStream.use { it.write(formBody.toByteArray(StandardCharsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            code to (stream?.bufferedReader()?.use { it.readText() }.orEmpty())
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    private fun enc(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8.name())

    private fun parseQuery(query: String): Map<String, String> = query
        .split('&')
        .filter { it.contains('=') }
        .associate { pair ->
            val k = URLDecoder.decode(pair.substringBefore('='), StandardCharsets.UTF_8.name())
            val v = URLDecoder.decode(pair.substringAfter('='), StandardCharsets.UTF_8.name())
            k to v
        }
}
