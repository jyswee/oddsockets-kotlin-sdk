package com.oddsockets

import com.oddsockets.config.OddSocketsConfig
import com.oddsockets.exception.*
import com.oddsockets.model.*
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.plugins.logging.*
import io.ktor.client.plugins.websocket.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import mu.KotlinLogging
import java.security.MessageDigest
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds

/**
 * Main client for connecting to OddSockets.
 *
 * This class provides the primary interface for real-time messaging with OddSockets.
 * It handles connection management, worker assignment, and provides access to channels.
 *
 * @property config The client configuration
 */
class OddSocketsClient(
    private val config: OddSocketsConfig
) {
    private val logger = KotlinLogging.logger {}
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    
    // HTTP client for REST operations
    private val httpClient = HttpClient(CIO) {
        install(ContentNegotiation) {
            json(Json {
                ignoreUnknownKeys = true
                isLenient = true
            })
        }
        install(Logging) {
            level = LogLevel.INFO
        }
        install(WebSockets)
    }
    
    // Connection state management
    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()
    
    private val _workerInfo = MutableStateFlow<Pair<String?, String?>>(null to null)
    val workerInfo: StateFlow<Pair<String?, String?>> = _workerInfo.asStateFlow()
    
    // WebSocket connection
    private val webSocketSession = AtomicReference<WebSocketSession?>(null)
    private var reconnectJob: Job? = null
    private var heartbeatJob: Job? = null
    private var readerJob: Job? = null
    private var reconnectAttempts = 0
    // One connection attempt at a time (an app connect() during a reconnect waits for it).
    private val connectLock = Mutex()
    private var watchdogJob: Job? = null
    // Engine.IO heartbeat: the worker pings on an interval; no ping by this
    // deadline (epoch ms) means the connection is gone.
    @Volatile
    private var pingDeadline = 0L
    @Volatile
    private var pingWindowMs = 45_000L

    // Minted-token auth state (populated only in token mode, FEAT-2026-0824-0040).
    @Volatile
    private var currentToken: String? = null
    @Volatile
    private var tokenExpiresAt: Long? = null // epoch ms
    private var tokenRefreshJob: Job? = null

    // Set while a caller-initiated disconnect is tearing the connection down, so
    // the reader's teardown does not misfire the reconnection loop.
    @Volatile
    private var intentionalDisconnect = false

    // Socket.IO handshake gate + in-flight request correlation.
    private var connectAck: CompletableDeferred<Unit>? = null
    private val pendingResponses = ConcurrentHashMap<String, CompletableDeferred<JsonObject>>()

    // Raw, string-keyed listeners for enhanced/broadcast events (e.g. "user_typing",
    // "reaction_added", "thread_reply_success"). Every decoded Socket.IO event is fanned
    // out here, so the enhanced surface and consumer code can observe worker broadcasts.
    private val rawListeners = ConcurrentHashMap<String, MutableList<(JsonElement?) -> Unit>>()
    private val rawOnceListeners = ConcurrentHashMap<String, MutableList<(JsonElement?) -> Unit>>()

    /**
     * Enhanced (Slack-like) event surface: typing, reactions, threads, DMs, presence,
     * notifications, message editing and search. Wired to the real Socket.IO transport.
     */
    val enhanced: EnhancedFeatures by lazy { EnhancedFeatures(this) }
    
    // Event handling
    private val eventHandlers = ConcurrentHashMap<EventType, MutableList<SuspendEventHandler>>()
    private val _eventFlow = MutableSharedFlow<Pair<EventType, Any?>>()
    val eventFlow: SharedFlow<Pair<EventType, Any?>> = _eventFlow.asSharedFlow()
    
    // Message handling
    private val _messageFlow = MutableSharedFlow<Message>()
    val messageFlow: SharedFlow<Message> = _messageFlow.asSharedFlow()
    
    // Channel management
    private val channels = ConcurrentHashMap<String, OddSocketsChannel>()
    
    // User ID and client identifier for session stickiness
    val userId: String = config.userId ?: generateClientIdentifier()
    val clientIdentifier: String = generateClientIdentifier()
    
    // Session information
    private var sessionInfo: Map<String, Any?>? = null
    
    /**
     * Whether the client is currently connected.
     */
    val isConnected: Boolean
        get() = connectionState.value.isConnected
    
    /**
     * Whether the client is currently connecting.
     */
    val isConnecting: Boolean
        get() = connectionState.value.isConnecting
    
    /**
     * Whether the client is disconnected.
     */
    val isDisconnected: Boolean
        get() = connectionState.value.isDisconnected
    
    init {
        config.validate()
        logger.info { "OddSockets client initialized for user: $userId" }
        
        if (config.autoConnect) {
            scope.launch {
                connect()
            }
        }
    }
    
    /**
     * Connects to OddSockets.
     * @throws OddSocketsException if connection fails
     */
    suspend fun connect() {
        if (isConnected || connectionState.value == ConnectionState.CONNECTING) {
            logger.debug { "Already connected or connecting" }
            return
        }
        intentionalDisconnect = false
        establish()
    }

    /**
     * Makes one connection: a fresh worker assignment, the handshake, then every
     * subscription the app had is sent again. Used by connect() and by the
     * reconnect loop.
     */
    private suspend fun establish() = connectLock.withLock {
        if (isConnected || intentionalDisconnect) return@withLock

        logger.info { "Connecting to OddSockets..." }
        updateConnectionState(ConnectionState.CONNECTING)
        
        try {
            // Step 0: In token mode, mint a FRESH token before anything else. On a
            // reconnect this is also the refresh path - a token that expired during
            // an outage is never replayed, because the provider is always asked
            // again here (FEAT-2026-0824-0040, "refresh on reconnect").
            if (isTokenMode) {
                resolveToken()
            }

            // Get worker assignment from manager
            val assignment = getWorkerAssignment()
            val workerUrl = assignment.url ?: throw ConnectionException.workerAssignmentFailed("No worker URL provided")

            _workerInfo.value = assignment.workerId to workerUrl

            // Connect to assigned worker
            connectToWorker(workerUrl)

            // The app called disconnect while this connection was being made.
            if (intentionalDisconnect) {
                retireSession()
                return@withLock
            }

            updateConnectionState(ConnectionState.CONNECTED)
            reconnectAttempts = 0

            // A new connection starts with no subscriptions on the worker: send
            // every channel the app had subscribed again (nothing on a first connect).
            channels.values.forEach { it.resubscribe() }

            // Start heartbeat
            startHeartbeat()

            // Arm the silent pre-expiry token refresh (token mode only).
            scheduleTokenRefresh()
            
            emitEvent(EventType.CONNECTED, mapOf("worker_id" to assignment.workerId, "worker_url" to workerUrl))
            logger.info { "Connected to OddSockets" }
            
        } catch (e: CancellationException) {
            retireSession()
            throw e
        } catch (e: Exception) {
            retireSession()
            updateConnectionState(ConnectionState.FAILED)
            val exception = OddSocketsException.from(e)
            emitEvent(EventType.ERROR, exception)
            throw exception
        }
    }
    
    /**
     * Disconnects from OddSockets.
     */
    suspend fun disconnect() {
        logger.info { "Disconnecting from OddSockets..." }
        intentionalDisconnect = true

        // Cancel reconnection attempts
        reconnectJob?.cancel()
        reconnectJob = null
        
        // Stop heartbeat
        heartbeatJob?.cancel()
        heartbeatJob = null

        // Stop the token refresh timer
        tokenRefreshJob?.cancel()
        tokenRefreshJob = null

        // Stop the frame reader
        readerJob?.cancel()
        readerJob = null

        // Fail any in-flight requests so callers don't hang
        pendingResponses.values.forEach { it.cancel() }
        pendingResponses.clear()

        // Close WebSocket connection
        retireSession()
        
        // Update state
        updateConnectionState(ConnectionState.DISCONNECTED)
        _workerInfo.value = null to null
        
        // Notify channels
        channels.values.forEach { it.handleDisconnection() }
        
        emitEvent(EventType.DISCONNECTED, null)
        logger.info { "Disconnected from OddSockets" }
    }
    
    /**
     * Gets a channel instance.
     * @param channelName The channel name
     * @return The channel instance
     * @throws ChannelException if channel name is invalid
     */
    fun channel(channelName: String): OddSocketsChannel {
        validateChannelName(channelName)
        
        return channels.computeIfAbsent(channelName) { name ->
            OddSocketsChannel(name, this, scope)
        }
    }
    
    /**
     * Publishes multiple messages in bulk.
     * @param messages The messages to publish
     * @return The bulk results
     * @throws OddSocketsException if bulk publish fails
     */
    suspend fun publishBulk(messages: List<BulkMessage>): List<BulkResult> {
        if (!isConnected) {
            throw ConnectionException("Not connected to OddSockets")
        }
        
        if (messages.isEmpty()) {
            return emptyList()
        }
        
        logger.debug { "Publishing ${messages.size} messages in bulk" }
        
        return try {
            val request = mapOf(
                "type" to "bulk_publish",
                "messages" to messages.map { bulkMessage ->
                    mapOf(
                        "channel" to bulkMessage.channel,
                        "message" to bulkMessage.message,
                        "options" to bulkMessage.options
                    )
                }
            )
            
            val response = sendRequest(request)
            val results = response["results"] as? List<*> ?: throw MessageException("Invalid bulk publish response")
            
            results.map { result ->
                val resultMap = result as? Map<*, *> ?: throw MessageException("Invalid bulk result format")
                val success = resultMap["success"] as? Boolean ?: false
                
                if (success) {
                    val publishResult = PublishResult(
                        messageId = resultMap["message_id"] as? String ?: "",
                        timestamp = java.time.Instant.now(),
                        channel = resultMap["channel"] as? String ?: "",
                        success = true
                    )
                    BulkResult(success = true, result = publishResult)
                } else {
                    BulkResult(success = false, error = resultMap["error"] as? String ?: "Unknown error")
                }
            }
            
        } catch (e: Exception) {
            val exception = OddSocketsException.from(e)
            logger.error(e) { "Bulk publish failed" }
            throw exception
        }
    }
    
    /**
     * Fetches this tenant's headline usage tiles (MAU / DAU / total messages /
     * error-rate) for the account that owns the configured API key.
     *
     * Server contract: `GET {managerUrl}/api/tenant/usage` with the `X-API-Key`
     * header. Requires an API key — keyless/token-only clients have no owner key
     * to scope by, so this throws for them.
     *
     * HONESTY: any tile the server cannot compute yet comes back as null. This
     * method preserves null verbatim ([Long]?/[Double]?, never coerced to 0) so
     * callers can render an em-dash instead of a fabricated zero.
     *
     * @return The usage statistics for the owning account.
     * @throws IllegalStateException if the client is in token/keyless mode with no API key.
     */
    suspend fun getUsageStats(): UsageStats {
        check(!isTokenMode && config.apiKey.isNotBlank()) {
            "getUsageStats requires an apiKey (keyless/token clients have no owner scope to query)"
        }

        // Discover the manager exactly as the select-worker call does.
        val managerUrl = ManagerDiscovery.instance.discoverManagerUrl(config.apiKey, config.managerUrl)

        val response = httpClient.get("$managerUrl/api/tenant/usage") {
            header("X-API-Key", config.apiKey)
            header("User-Agent", "OddSockets-Kotlin-SDK/1.0.0")
        }

        if (!response.status.isSuccess()) {
            throw GenericException("Usage stats request failed: ${response.status}")
        }

        val body: String = response.body()
        val root = Json.parseToJsonElement(body).jsonObject
        val tiles = root["tiles"]?.jsonObject

        // A missing tile or an explicit JSON null stays null so it is
        // distinguishable from a real 0.
        return UsageStats(
            mau = tiles?.get("mau")?.jsonPrimitive?.longOrNull,
            dau = tiles?.get("dau")?.jsonPrimitive?.longOrNull,
            totalMessages = tiles?.get("totalMessages")?.jsonPrimitive?.longOrNull,
            errorRate = tiles?.get("errorRate")?.jsonPrimitive?.doubleOrNull,
            ownerScope = root["ownerScope"]?.jsonPrimitive?.contentOrNull,
            detail = root["detail"]?.takeIf { it !is JsonNull },
            timestamp = root["timestamp"]?.jsonPrimitive?.contentOrNull
        )
    }

    /**
     * Adds an event handler.
     * @param eventType The event type
     * @param handler The event handler
     */
    fun on(eventType: EventType, handler: SuspendEventHandler) {
        eventHandlers.computeIfAbsent(eventType) { mutableListOf() }.add(handler)
    }
    
    /**
     * Removes event handlers for a specific event type.
     * @param eventType The event type
     */
    fun off(eventType: EventType) {
        eventHandlers.remove(eventType)
    }
    
    /**
     * Removes all event handlers.
     */
    fun offAll() {
        eventHandlers.clear()
    }

    /**
     * Emit a raw event to the worker over the Socket.IO connection (fire-and-forget).
     * Used by the enhanced surface to send events such as "start_typing" or "add_reaction".
     * @param event The event name
     * @param payload The JSON payload
     */
    fun emit(event: String, payload: JsonElement) {
        val session = webSocketSession.get()
            ?: throw ConnectionException("Not connected to OddSockets")
        val encoded = JsonArray(listOf(JsonPrimitive(event), payload)).toString()
        scope.launch {
            try {
                session.send(Frame.Text("42$encoded"))
            } catch (e: Exception) {
                logger.error(e) { "Failed to emit event: $event" }
            }
        }
    }

    /**
     * Register a persistent listener for a raw worker event (e.g. an enhanced broadcast
     * such as "user_typing" or "reaction_added"). The payload is the decoded JSON element.
     * @param event The event name
     * @param handler The listener
     */
    fun on(event: String, handler: (JsonElement?) -> Unit) {
        rawListeners.computeIfAbsent(event) { mutableListOf() }.add(handler)
    }

    /**
     * Register a one-shot listener for a raw worker event.
     * @param event The event name
     * @param handler The listener
     */
    fun once(event: String, handler: (JsonElement?) -> Unit) {
        rawOnceListeners.computeIfAbsent(event) { mutableListOf() }.add(handler)
    }

    /**
     * Removes all raw listeners for a specific event name.
     * @param event The event name
     */
    fun off(event: String) {
        rawListeners.remove(event)
        rawOnceListeners.remove(event)
    }

    private fun dispatchRawListeners(event: String, payload: JsonElement?) {
        rawListeners[event]?.toList()?.forEach { safeInvokeRaw(it, payload) }
        rawOnceListeners.remove(event)?.forEach { safeInvokeRaw(it, payload) }
    }

    private fun safeInvokeRaw(handler: (JsonElement?) -> Unit, payload: JsonElement?) {
        try {
            handler(payload)
        } catch (e: Exception) {
            logger.error(e) { "Error in raw event handler" }
        }
    }
    
    /**
     * Closes the client and releases resources.
     */
    fun close() {
        scope.launch {
            disconnect()
            scope.cancel()
            httpClient.close()
        }
    }
    
    // Internal methods
    
    internal suspend fun sendChannelRequest(request: Map<String, Any?>): Map<String, Any?> {
        return sendRequest(request)
    }

    /**
     * Whether this client authenticates with minted tokens (a tokenProvider is
     * set) rather than a static API key (FEAT-2026-0824-0040).
     */
    private val isTokenMode: Boolean
        get() = config.tokenProvider != null

    /**
     * Fetches a fresh minted token from the configured provider and caches it
     * with its expiry. Called before every (re)connect and by the refresh loop.
     * Does NOT arm the refresh loop itself - [scheduleTokenRefresh] owns that.
     */
    private suspend fun resolveToken() {
        val provider = config.tokenProvider ?: return
        val minted = provider()
        require(minted.token.isNotBlank()) { "tokenProvider returned an empty token" }
        currentToken = minted.token
        tokenExpiresAt = expiryFromToken(minted)
        logger.debug { "Minted realtime token (expiresAt=$tokenExpiresAt)" }
    }

    /**
     * Determines the token expiry in epoch ms from the mint response, preferring
     * an explicit expiresAt, then the JWT `exp` claim, then decoding the token.
     */
    private fun expiryFromToken(token: OddSocketsToken): Long? {
        token.expiresAt?.let { parseExpiresAt(it)?.let { ms -> return ms } }
        token.exp?.let { return it * 1000 } // JWT exp is epoch seconds
        return expiryFromJwt(token.token)
    }

    /**
     * Parses an expiresAt value that may be an ISO-8601 timestamp or an epoch
     * (seconds or ms) rendered as a string. Returns epoch ms, or null.
     */
    private fun parseExpiresAt(value: String): Long? {
        value.toLongOrNull()?.let { n ->
            // Heuristic: values below 1e12 are epoch SECONDS, above are millis.
            return if (n < 1_000_000_000_000L) n * 1000 else n
        }
        return try {
            OffsetDateTime.parse(value).toInstant().toEpochMilli()
        } catch (e: Exception) {
            try {
                Instant.parse(value).toEpochMilli()
            } catch (e2: Exception) {
                null
            }
        }
    }

    /**
     * Best-effort read of the `exp` claim (epoch seconds) from a JWT WITHOUT
     * verifying it - the worker is the verifier; the client only needs exp to
     * time its refresh. Returns epoch ms, or null if unreadable.
     */
    private fun expiryFromJwt(token: String): Long? {
        return try {
            val parts = token.split('.')
            if (parts.size < 2) return null
            val json = String(Base64.getUrlDecoder().decode(padBase64(parts[1])))
            val exp = Json.parseToJsonElement(json).jsonObject["exp"]?.jsonPrimitive?.longOrNull
            exp?.let { it * 1000 }
        } catch (e: Exception) {
            null
        }
    }

    private fun padBase64(s: String): String {
        val rem = s.length % 4
        return if (rem == 0) s else s + "=".repeat(4 - rem)
    }

    /**
     * Arms a coroutine that silently refreshes the minted token
     * tokenRefreshLeadMs before it expires (default two minutes). The refresh
     * updates the cached token; it does NOT tear down the current connection,
     * because the worker authenticates a token only at handshake - the fresh
     * token simply needs to be ready for the next (re)connect. Loops so each
     * refreshed token re-arms the next refresh (FEAT-2026-0824-0040).
     */
    private fun scheduleTokenRefresh() {
        tokenRefreshJob?.cancel()
        tokenRefreshJob = null
        if (!isTokenMode) return

        tokenRefreshJob = scope.launch {
            while (isActive) {
                val exp = tokenExpiresAt ?: break
                val delayMs = maxOf(exp - nowMs() - config.tokenRefreshLeadMs, 0L)
                delay(delayMs)
                try {
                    resolveToken()
                    emitEvent(EventType.TOKEN_REFRESHED, mapOf("expiresAt" to tokenExpiresAt))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Surface but don't crash: the existing connection stays up on
                    // its already-accepted token; the next reconnect retries.
                    logger.error(e) { "Token refresh failed" }
                    emitEvent(EventType.ERROR, OddSocketsException.from(e))
                    emitEvent(EventType.TOKEN_REFRESH_FAILED, OddSocketsException.from(e))

                    // Honor a provider Retry-After hint (fallback 30s) and retry
                    // as long as the retry still lands inside the worker's 90s
                    // stale-while-refresh grace past token expiry.
                    // (FEAT-2026-1004-0110)
                    var retrySec = 30L
                    var t: Throwable? = e
                    while (t != null) {
                        if (t is TokenRetryAfterException && t.retryAfterSeconds > 0) {
                            retrySec = t.retryAfterSeconds.toLong()
                            break
                        }
                        t = t.cause
                    }
                    val retryMs = retrySec * 1000
                    if (nowMs() + retryMs < exp + 90_000) {
                        delay(retryMs)
                        // continue: the loop re-computes a zero lead delay and retries.
                    } else {
                        break
                    }
                }
            }
        }
    }

    /** Current wall-clock time in epoch milliseconds. */
    private fun nowMs(): Long = System.currentTimeMillis()

    private suspend fun getWorkerAssignment(): WorkerAssignment {
        // Resolved outside the catch below so that a misconfigured manager URL surfaces as
        // an argument error instead of being reported as a connection failure.
        val managerUrl = ManagerDiscovery.instance.discoverManagerUrl(config.apiKey, config.managerUrl)

        return try {
            val response = httpClient.get("$managerUrl/api/cluster/select-worker") {
                header("User-Agent", "OddSockets-Kotlin-SDK/1.0.0")
                // Token clients present a minted token; keyed clients present apiKey.
                if (isTokenMode) {
                    parameter("token", currentToken)
                } else {
                    parameter("apiKey", config.apiKey)
                }
                parameter("userId", userId)
                parameter("clientIdentifier", clientIdentifier)
            }
            
            if (response.status.isSuccess()) {
                val responseBody: String = response.body()
                val responseData = Json.parseToJsonElement(responseBody).jsonObject
                
                val workerUrl = responseData["url"]?.jsonPrimitive?.content
                val workerId = responseData["workerId"]?.jsonPrimitive?.content
                val session = responseData["session"]?.jsonObject
                
                // Store session information
                sessionInfo = session?.let { sessionObj ->
                    sessionObj.mapValues { (_, value) ->
                        when (value) {
                            is JsonPrimitive -> value.contentOrNull ?: value.toString()
                            else -> value.toString()
                        }
                    }
                }
                
                // Emit worker assignment event
                scope.launch {
                    emitEvent(EventType.WORKER_ASSIGNED, mapOf(
                        "workerId" to workerId,
                        "workerUrl" to workerUrl,
                        "session" to sessionInfo,
                        "clientIdentifier" to clientIdentifier,
                        "managerUrl" to managerUrl
                    ))
                }
                
                WorkerAssignment(
                    url = workerUrl,
                    workerId = workerId
                )
            } else {
                throw AuthenticationException("Worker assignment failed: ${response.status}")
            }
            
        } catch (e: Exception) {
            // The configured manager is the only manager: report the failure rather than
            // quietly connecting somewhere else.
            if (e.message?.contains("ECONNREFUSED") == true || e.message?.contains("ENOTFOUND") == true) {
                throw ConnectionException.workerAssignmentFailed("Manager $managerUrl is unreachable. Cannot assign worker without session stickiness.")
            }
            throw ConnectionException.workerAssignmentFailed(e.message ?: "Unknown error")
        }
    }
    
    private suspend fun connectToWorker(workerUrl: String) {
        val uri = java.net.URI(workerUrl)
        val secure = uri.scheme == "https" || uri.scheme == "wss"
        val resolvedPort = when {
            uri.port != -1 -> uri.port
            secure -> 443
            else -> 80
        }

        // Retire the previous connection first so a client never holds two.
        retireSession()

        val ack = CompletableDeferred<Unit>()
        connectAck = ack
        pingDeadline = System.currentTimeMillis() + pingWindowMs

        try {
            // The OddSockets worker speaks Socket.IO (Engine.IO v4), so we open the
            // WebSocket on the Socket.IO endpoint and drive the handshake by hand.
            val session = httpClient.webSocketSession {
                url {
                    protocol = if (secure) URLProtocol.WSS else URLProtocol.WS
                    host = uri.host
                    port = resolvedPort
                    encodedPath = "/socket.io/"
                    parameters.append("EIO", "4")
                    parameters.append("transport", "websocket")
                }
            }
            webSocketSession.set(session)

            // Read frames on a background coroutine so the handshake and every
            // subsequent event are processed without blocking the caller.
            readerJob = scope.launch {
                try {
                    for (frame in session.incoming) {
                        if (frame is Frame.Text) {
                            handleEngineFrame(session, frame.readText())
                        }
                    }
                } catch (e: CancellationException) {
                    // Reader cancelled by an intentional disconnect - not an error.
                } catch (e: Exception) {
                    logger.debug(e) { "WebSocket reader stopped" }
                } finally {
                    handleDisconnection(session)
                }
            }

            // The transport does not report a connection that silently went
            // away, so the worker's heartbeat is watched as well.
            watchdogJob = scope.launch {
                while (isActive && webSocketSession.get() === session) {
                    delay(1000)
                    if (System.currentTimeMillis() > pingDeadline) {
                        handleDisconnection(session)
                        break
                    }
                }
            }

            // Block until the worker acknowledges the Socket.IO CONNECT.
            withTimeout(config.timeout) { ack.await() }
        } catch (e: TimeoutCancellationException) {
            throw ConnectionException("Timed out waiting for worker Socket.IO handshake")
        } catch (e: AuthenticationException) {
            throw e
        } catch (e: Exception) {
            throw ConnectionException("Failed to connect to worker: ${e.message}", cause = e)
        }
    }

    /**
     * Handles a single Engine.IO frame (the first character is the packet type).
     */
    private suspend fun handleEngineFrame(session: WebSocketSession, text: String) {
        if (text.isEmpty()) return
        when (text[0]) {
            '0' -> {
                val open = runCatching { Json.parseToJsonElement(text.substring(1)).jsonObject }.getOrNull()
                val interval = open?.get("pingInterval")?.jsonPrimitive?.longOrNull ?: 25_000L
                val timeout = open?.get("pingTimeout")?.jsonPrimitive?.longOrNull ?: 20_000L
                pingWindowMs = interval + timeout
                pingDeadline = System.currentTimeMillis() + pingWindowMs
                // OPEN — reply with a Socket.IO CONNECT carrying the auth payload.
                // The worker reads token/apiKey + userId off socket.handshake.auth;
                // token clients present the minted token in place of the API key.
                val auth = buildJsonObject {
                    val token = currentToken
                    if (isTokenMode && token != null) {
                        put("token", token)
                    } else {
                        put("apiKey", config.apiKey)
                    }
                    put("userId", userId)
                }
                session.send(Frame.Text("40" + auth.toString()))
            }
            '2' -> {
                // PING — keep the connection alive with a PONG.
                pingDeadline = System.currentTimeMillis() + pingWindowMs
                session.send(Frame.Text("3"))
            }
            '4' -> handleSocketMessage(session, text.substring(1))
            else -> {
                // 3 = PONG, 1 = CLOSE, 6 = NOOP — nothing to do.
            }
        }
    }

    /**
     * Handles a Socket.IO packet (body is everything after the Engine.IO MESSAGE type).
     */
    private suspend fun handleSocketMessage(session: WebSocketSession, body: String) {
        if (body.isEmpty()) return
        when (body[0]) {
            '0' -> connectAck?.complete(Unit)          // CONNECT acknowledged
            '1' -> handleDisconnection(session)        // DISCONNECT
            '2' -> {                                    // EVENT: 2[<ackId>]["event", payload]
                val jsonStart = body.indexOf('[')
                if (jsonStart == -1) return
                val array = try {
                    Json.parseToJsonElement(body.substring(jsonStart)).jsonArray
                } catch (e: Exception) {
                    logger.warn(e) { "Failed to parse Socket.IO event: $body" }
                    return
                }
                val event = array.getOrNull(0)?.jsonPrimitive?.contentOrNull ?: return
                dispatchSocketEvent(event, array.getOrNull(1))
            }
            '4' -> {                                    // CONNECT_ERROR (usually auth)
                val jsonStart = body.indexOf('{')
                val message = if (jsonStart != -1) {
                    runCatching {
                        Json.parseToJsonElement(body.substring(jsonStart))
                            .jsonObject["message"]?.jsonPrimitive?.contentOrNull
                    }.getOrNull()
                } else null
                connectAck?.completeExceptionally(
                    AuthenticationException(message ?: "Connection rejected by worker")
                )
            }
            else -> {
                // ACK (3) and binary packets are not used by this SDK.
            }
        }
    }

    /**
     * Routes a decoded Socket.IO event either to the correlated request waiter or
     * to the broadcast handlers (messages / presence changes / errors).
     */
    private suspend fun dispatchSocketEvent(event: String, payload: JsonElement?) {
        // Fan every named event out to raw listeners first, so enhanced broadcasts
        // (user_typing, reaction_added, ...) and correlated success/error events reach
        // the enhanced surface and any consumer client.on(event) subscription.
        dispatchRawListeners(event, payload)

        val obj = payload as? JsonObject
        when (event) {
            "message" -> if (obj != null) handleIncomingMessage(messageFromWorker(obj))
            "presence_change" -> {
                val channelName = obj?.get("channel")?.jsonPrimitive?.contentOrNull
                val occupancy = obj?.get("occupancy")?.jsonPrimitive?.intOrNull ?: 0
                if (channelName != null) {
                    handlePresenceUpdate(PresenceInfo(channelName, emptyList(), occupancy))
                }
            }
            "error" -> {
                val type = obj?.get("type")?.jsonPrimitive?.contentOrNull ?: "ERROR"
                val message = obj?.get("message")?.jsonPrimitive?.contentOrNull ?: "Unknown error"
                emitEvent(EventType.ERROR, GenericException("$type: $message"))
            }
            "subscribed", "unsubscribed", "published", "presence", "history" -> {
                // The worker emits "history" both as the explicit get_history
                // RESPONSE (query:true) and as a fire-and-forget on-join snapshot
                // (~10 msgs, no query flag). Only the query:true response may
                // complete a pending getHistory waiter; ignore the snapshot here
                // so it can't resolve getHistory with the wrong data.
                // BUG-2026-0727-0012.
                val isHistorySnapshot = event == "history" &&
                    obj?.get("query")?.jsonPrimitive?.booleanOrNull != true
                if (!isHistorySnapshot) {
                    val channelName = obj?.get("channel")?.jsonPrimitive?.contentOrNull ?: ""
                    pendingResponses.remove("$event:$channelName")?.complete(obj ?: JsonObject(emptyMap()))
                }
            }
            else -> logger.debug { "Unhandled Socket.IO event: $event" }
        }
    }

    /**
     * Adapts the worker's broadcast message envelope into the SDK Message model.
     * The worker nests the user payload under "message" and the sender under
     * "publisher.userId".
     */
    private fun messageFromWorker(obj: JsonObject): Message {
        val publisher = obj["publisher"] as? JsonObject
        return Message(
            id = obj["id"]?.jsonPrimitive?.contentOrNull ?: OddSocketsUtils.generateMessageId(),
            channel = obj["channel"]?.jsonPrimitive?.contentOrNull ?: "",
            data = obj["message"],
            userId = publisher?.get("userId")?.jsonPrimitive?.contentOrNull,
            metadata = obj["metadata"] as? JsonObject
        )
    }
    
    private suspend fun handleIncomingMessage(message: Message) {
        logger.debug { "Received message on channel ${message.channel}" }
        
        // Emit to global message flow
        _messageFlow.emit(message)
        
        // Forward to specific channel
        channels[message.channel]?.handleMessage(message)
        
        emitEvent(EventType.MESSAGE, message)
    }
    
    private suspend fun handlePresenceUpdate(presence: PresenceInfo) {
        logger.debug { "Presence update for channel ${presence.channel}: ${presence.count} users" }
        
        // Forward to specific channel
        channels[presence.channel]?.handlePresence(presence)
        
        emitEvent(EventType.PRESENCE, presence)
    }
    
    /**
     * Detaches the current connection (its events are ignored from here on)
     * and closes it.
     */
    private suspend fun retireSession() {
        val old = webSocketSession.getAndSet(null) ?: return
        watchdogJob?.cancel()
        watchdogJob = null
        readerJob?.cancel()
        readerJob = null
        runCatching { old.close() }
        old.cancel()
    }

    /**
     * The connection went away without the app asking (stream ended, close or
     * DISCONNECT from the worker side, or no heartbeat). Runs once per
     * connection; reconnects with a fresh worker assignment.
     */
    private fun handleDisconnection(session: WebSocketSession) {
        // A caller-initiated disconnect tears things down itself; don't reconnect.
        if (intentionalDisconnect) return
        // Only the current connection counts, and only once.
        if (!webSocketSession.compareAndSet(session, null)) return

        watchdogJob?.cancel()
        watchdogJob = null
        pendingResponses.values.forEach { it.cancel() }
        pendingResponses.clear()
        session.cancel()
        updateConnectionState(ConnectionState.RECONNECTING)
        scope.launch { emitEvent(EventType.DISCONNECTED, null) }
        startReconnection()
    }
    
    private fun startReconnection() {
        if (reconnectAttempts >= config.reconnectAttempts) {
            logger.warn { "Maximum reconnection attempts reached" }
            updateConnectionState(ConnectionState.FAILED)
            scope.launch {
                emitEvent(EventType.MAX_RECONNECT_ATTEMPTS_REACHED, mapOf("attempts" to reconnectAttempts))
            }
            return
        }
        
        // One pending reconnect at a time.
        if (reconnectJob?.isActive == true) return

        reconnectJob = scope.launch {
            val delay = minOf(1000L * (1 shl reconnectAttempts), 30000L) // Exponential backoff, max 30s
            logger.info { "Reconnecting in ${delay}ms (attempt ${reconnectAttempts + 1}/${config.reconnectAttempts})" }
            
            delay(delay)
            if (intentionalDisconnect) return@launch
            
            try {
                reconnectAttempts++
                establish()
                if (isConnected) emitEvent(EventType.RECONNECTED, mapOf("attempts" to reconnectAttempts))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error(e) { "Reconnection attempt failed" }
                if (!intentionalDisconnect) {
                    updateConnectionState(ConnectionState.RECONNECTING)
                    reconnectJob = null
                    startReconnection()
                }
            }
        }
    }
    
    private fun startHeartbeat() {
        heartbeatJob = scope.launch {
            while (isActive && isConnected) {
                try {
                    sendRequest(mapOf("type" to "ping"))
                    delay(config.heartbeatInterval)
                } catch (e: CancellationException) {
                    break
                } catch (e: Exception) {
                    logger.error(e) { "Heartbeat failed" }
                    break
                }
            }
        }
    }
    
    private suspend fun sendRequest(request: Map<String, Any?>): Map<String, Any?> {
        val session = webSocketSession.get() ?: throw ConnectionException("Not connected")
        val type = request["type"] as? String ?: throw GenericException("Request is missing a type")

        // Socket.IO maintains its own Engine.IO heartbeat, so an application-level
        // ping is a no-op here.
        if (type == "ping") return emptyMap()

        val channelName = request["channel"] as? String
        val (emitName, responseName) = when (type) {
            "subscribe" -> "subscribe" to "subscribed"
            "unsubscribe" -> "unsubscribe" to "unsubscribed"
            "publish" -> "publish" to "published"
            "get_presence" -> "get_presence" to "presence"
            "get_history" -> "get_history" to "history"
            else -> throw GenericException("Unsupported request type: $type")
        }

        // Build the Socket.IO event payload from the request (minus the routing
        // key). Null values are omitted so the worker's own destructuring
        // defaults apply (e.g. `options = {}`) instead of receiving JSON null.
        val payload = buildJsonObject {
            for ((key, value) in request) {
                if (key == "type" || value == null) continue
                put(key, anyToJson(value))
            }
        }

        val correlationKey = "$responseName:${channelName ?: ""}"
        val deferred = CompletableDeferred<JsonObject>()
        pendingResponses[correlationKey] = deferred

        return try {
            withTimeout(config.timeout) {
                val encoded = JsonArray(listOf(JsonPrimitive(emitName), payload)).toString()
                session.send(Frame.Text("42$encoded"))
                adaptResponse(type, deferred.await())
            }
        } catch (e: TimeoutCancellationException) {
            throw TimeoutException.operationTimeout(type, config.timeout.inWholeSeconds)
        } finally {
            pendingResponses.remove(correlationKey)
        }
    }

    /**
     * Recursively converts the loosely-typed request maps that channels build into
     * JSON, so they can be encoded into a Socket.IO event.
     */
    private fun anyToJson(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is JsonElement -> value
        is String -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is Int -> JsonPrimitive(value)
        is Long -> JsonPrimitive(value)
        is Double -> JsonPrimitive(value)
        is Map<*, *> -> buildJsonObject { value.forEach { (k, v) -> put(k.toString(), anyToJson(v)) } }
        is List<*> -> buildJsonArray { value.forEach { add(anyToJson(it)) } }
        else -> JsonPrimitive(value.toString())
    }

    /**
     * Adapts a worker response event into the map shape the channel layer expects.
     * The worker uses "messageId"/"occupancy"/"occupants"; channels read
     * "message_id"/"presence"(count, users).
     */
    private fun adaptResponse(type: String, payload: JsonObject): Map<String, Any?> = when (type) {
        "publish" -> mapOf(
            "success" to true,
            "message_id" to (payload["messageId"]?.jsonPrimitive?.contentOrNull
                ?: payload["message_id"]?.jsonPrimitive?.contentOrNull)
        )
        "get_presence" -> {
            val occupancy = payload["occupancy"]?.jsonPrimitive?.intOrNull
                ?: payload["count"]?.jsonPrimitive?.intOrNull ?: 0
            val occupants = payload["occupants"] as? JsonArray ?: JsonArray(emptyList())
            val users = occupants.mapNotNull { el ->
                when (el) {
                    is JsonPrimitive -> el.contentOrNull
                    is JsonObject -> (el["userId"] ?: el["user_id"] ?: el["id"])
                        ?.jsonPrimitive?.contentOrNull
                    else -> null
                }
            }
            val presence = PresenceInfo(
                channel = payload["channel"]?.jsonPrimitive?.contentOrNull ?: "",
                users = users,
                count = occupancy
            )
            mapOf("success" to true, "presence" to presence)
        }
        "get_history" -> mapOf(
            "success" to true,
            "messages" to ((payload["messages"] as? JsonArray)?.toList() ?: emptyList<JsonElement>())
        )
        else -> mapOf("success" to true)
    }
    
    private fun updateConnectionState(newState: ConnectionState) {
        val oldState = _connectionState.value
        if (oldState != newState) {
            _connectionState.value = newState
            logger.debug { "Connection state changed: $oldState -> $newState" }
        }
    }
    
    private suspend fun emitEvent(eventType: EventType, data: Any?) {
        // Emit to flow
        _eventFlow.emit(eventType to data)
        
        // Call registered handlers
        eventHandlers[eventType]?.forEach { handler ->
            try {
                handler(data)
            } catch (e: Exception) {
                logger.error(e) { "Error in event handler for $eventType" }
            }
        }
    }
    
    private fun validateChannelName(channelName: String) {
        if (channelName.isBlank()) {
            throw ChannelException.invalidChannelName(channelName)
        }
        if (channelName.length > 100) {
            throw ChannelException.invalidChannelName("Channel name too long: ${channelName.length} characters")
        }
        if (!channelName.matches(Regex("^[a-zA-Z0-9_-]+$"))) {
            throw ChannelException.invalidChannelName("Channel name contains invalid characters")
        }
    }
    
    /**
     * Generate consistent client identifier for session stickiness
     * @return Client identifier
     */
    private fun generateClientIdentifier(): String {
        // Create a consistent identifier based on API key and user ID. Token
        // clients carry no API key to seed the hash from.
        val baseId = config.userId ?: "default"
        val seed = config.apiKey.ifBlank { "token-client" }
        val apiKeyHash = hashString(seed)
        return "${apiKeyHash}_${baseId}"
    }
    
    /**
     * Simple hash function for API key
     * @param str String to hash
     * @return Hash string
     */
    private fun hashString(str: String): String {
        var hash = 0
        if (str.isEmpty()) return hash.toString()
        
        for (char in str) {
            hash = ((hash shl 5) - hash) + char.code
            hash = hash and hash // Convert to 32-bit integer
        }
        return kotlin.math.abs(hash).toString(36)
    }
    
    /**
     * Get current connection state
     * @return Connection state
     */
    fun getState(): ConnectionState {
        return connectionState.value
    }
    
    /**
     * Get assigned worker information
     * @return Worker info or null if not assigned
     */
    fun getWorkerInfo(): Map<String, String?>? {
        val (workerId, workerUrl) = workerInfo.value
        return if (workerId != null && workerUrl != null) {
            mapOf(
                "workerId" to workerId,
                "workerUrl" to workerUrl
            )
        } else null
    }
    
    /**
     * Get session information
     * @return Session info or null if not available
     */
    fun getSessionInfo(): Map<String, Any?>? {
        return sessionInfo
    }
    
    companion object {
        /**
         * Enhanced-feature broadcast events the worker delivers to other members of a room.
         * Every decoded Socket.IO event is fanned out to raw listeners generically, so any
         * name here can be observed with `client.on("<event>") { ... }`. This registry keeps
         * the supported inbound surface discoverable (typing, reactions, threads, presence,
         * DMs, notifications, channels, and challenge/leaderboard/achievement events).
         */
        val ENHANCED_BROADCAST_EVENTS: List<String> = listOf(
            "reaction_added", "reaction_removed",
            "user_typing", "user_stopped_typing",
            "user_read", "unread_count_updated", "all_marked_read",
            "thread_reply", "thread_subscribed", "thread_followed", "thread_unfollowed", "thread_read_updated",
            "message_edited", "message_deleted", "message_pinned", "message_unpinned",
            "user_status_changed", "custom_status_updated", "custom_status_cleared", "dnd_status_changed", "status_updated",
            "dm_created", "dm_received",
            "notification", "notification_read", "all_notifications_read", "notifications_cleared",
            "channel_created", "channel_updated", "user_invited", "user_joined_channel", "user_left_channel", "user_removed",
            "challenge_progress", "leaderboard_rank_change", "challenge_complete", "achievement_unlock", "achievement_progress",
            "challenge_invited", "challenge_reply_received", "challenge_invite_cancelled"
        )

        /**
         * Creates a client with default configuration.
         * @param apiKey The API key
         * @return A configured client instance
         */
        fun default(apiKey: String): OddSocketsClient {
            return OddSocketsClient(OddSocketsConfig.default(apiKey))
        }
        
        /**
         * Creates a client with builder configuration.
         * @param apiKey The API key
         * @param block The configuration block
         * @return A configured client instance
         */
        inline fun create(apiKey: String, block: com.oddsockets.config.OddSocketsConfigBuilder.() -> Unit = {}): OddSocketsClient {
            val config = com.oddsockets.config.OddSocketsConfig.builder(apiKey).apply(block).build()
            return OddSocketsClient(config)
        }
    }
}
