package com.pocketnode.electrum

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import com.pocketnode.power.PowerModeManager

/**
 * Lightweight Electrum protocol server for personal wallet tracking.
 *
 * Speaks the Electrum JSON-RPC protocol (v1.4) over TCP on localhost,
 * backed by the local bitcoind via JSON-RPC. Replaces BWT with a pure
 * Kotlin implementation that runs in-process.
 *
 * Only tracks addresses/xpubs/descriptors explicitly configured by the user.
 * Not a full chain indexer — this is a personal server like EPS/BWT.
 *
 * Protocol reference: https://electrumx.readthedocs.io/en/latest/protocol-methods.html
 * Implementation reference: bwt-dev/bwt (Rust, MIT license)
 */
class ElectrumServer(
    private val methods: ElectrumMethods,
    private val subscriptions: SubscriptionManager,
    private val host: String = "127.0.0.1",
    private val port: Int = 50001
) {
    companion object {
        private const val TAG = "ElectrumServer"
        const val PROTOCOL_VERSION = "1.4"
        const val SERVER_VERSION = "PocketNode Electrum 0.1"
        /** A batch from a large wallet is tens of KB; this is far above that. */
        private const val MAX_REQUEST_CHARS = 1024 * 1024
        private const val MAX_SUBSCRIPTIONS = 20_000
        /** Wallet apps on the same phone; a handful at most. */
        private const val MAX_CLIENTS = 16
        private const val NOTIFY_WAIT_SECONDS = 5L
        private val SCRIPTHASH = Regex("^[0-9a-fA-F]{64}$")
    }

    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)
    private var acceptThread: Thread? = null
    private val connections = mutableListOf<ConnectionHandler>()

    fun start() {
        if (running.get()) return
        running.set(true)

        acceptThread = Thread({
            try {
                val ss = ServerSocket(port, 5, InetAddress.getByName(host))
                serverSocket = ss
                Log.i(TAG, "Electrum server listening on $host:$port (protocol $PROTOCOL_VERSION)")

                while (running.get()) {
                    try {
                        val client = ss.accept()
                        val handler = ConnectionHandler(client)
                        val full = synchronized(connections) {
                            if (connections.size >= MAX_CLIENTS) true else { connections.add(handler); false }
                        }
                        if (full) {
                            handler.close()
                            continue
                        }
                        Thread(handler, "electrum-client-${client.port}").start()
                        // Hold network active while wallet is connected
                        PowerModeManager.onWalletSessionStart?.invoke()
                    } catch (e: java.net.SocketException) {
                        if (running.get()) Log.w(TAG, "Accept error: ${e.message}")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Server failed: ${e.message}", e)
            }
        }, "electrum-accept")
        acceptThread?.isDaemon = true
        acceptThread?.start()

        // Start the subscription poller (checks for new blocks/tx changes)
        subscriptions.startPolling { notifications ->
            // Sockets are written to outside the list lock, so one client that
            // stops reading can't block new connections, clean-up or stop()
            val current = synchronized(connections) { connections.toList() }
            current.forEach { conn ->
                notifications.forEach { notification ->
                    conn.sendNotification(notification)
                }
            }
        }
    }

    fun stop() {
        running.set(false)
        subscriptions.stopPolling()
        try { serverSocket?.close() } catch (_: Exception) {}
        val open = synchronized(connections) {
            val copy = connections.toList()
            connections.clear()
            copy
        }
        open.forEach { it.close() }
        serverSocket = null
        acceptThread = null
        Log.i(TAG, "Electrum server stopped")
    }

    fun isRunning(): Boolean = running.get()

    /**
     * Handles a single Electrum client connection.
     * Protocol: newline-delimited JSON-RPC over TCP.
     */
    /** One request line, or null at end of stream or when it is longer than any wallet sends. */
    private fun readRequestLine(reader: BufferedReader): String? {
        val sb = StringBuilder()
        while (true) {
            val c = reader.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString()
            if (sb.length >= MAX_REQUEST_CHARS) return null
            sb.append(c.toChar())
        }
    }

    inner class ConnectionHandler(private val socket: Socket) : Runnable {
        private var writer: PrintWriter? = null
        private val subscribedScripthashes = mutableSetOf<String>()
        private var subscribedHeaders = false

        override fun run() {
            Log.d(TAG, "Client connected: ${socket.remoteSocketAddress}")
            try {
                socket.soTimeout = 600_000 // 10 min idle timeout
                val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                writer = PrintWriter(socket.getOutputStream(), true)

                var line: String?
                while (socket.isConnected && running.get()) {
                    line = readRequestLine(reader) ?: break
                    if (line.isBlank()) continue

                    try {
                        val trimmed = line.trim()
                        Log.d(TAG, "<<< ${trimmed.take(200)}")
                        if (trimmed.startsWith("[")) {
                            // Batch request: respond with a single JSON array
                            val batch = org.json.JSONArray(trimmed)
                            val responses = JSONArray()
                            for (i in 0 until batch.length()) {
                                val request = batch.getJSONObject(i)
                                val response = handleRequest(request)
                                responses.put(response)
                            }
                            Log.d(TAG, ">>> batch(${batch.length()}) sent")
                            sendLine(responses.toString(), notification = false)
                        } else {
                            val request = JSONObject(trimmed)
                            val response = handleRequest(request)
                            sendJson(response)
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Bad request: ${e.message}")
                        // Send error response
                        val errorResp = JSONObject().apply {
                            put("jsonrpc", "2.0")
                            put("id", JSONObject.NULL)
                            put("error", "Parse error: ${e.message}")
                        }
                        sendJson(errorResp)
                    }
                }
            } catch (e: Exception) {
                if (running.get()) Log.d(TAG, "Client disconnected: ${e.message}")
            } finally {
                close()
                val remaining: Int
                synchronized(connections) {
                    connections.remove(this)
                    remaining = connections.size
                }
                Log.d(TAG, "Client handler finished ($remaining clients remaining)")
                if (remaining == 0) {
                    PowerModeManager.onWalletSessionEnd?.invoke()
                }
            }
        }

        private fun handleRequest(request: JSONObject): JSONObject {
            val method = request.optString("method", "")
            val params = request.optJSONArray("params") ?: JSONArray()
            val id = request.opt("id")

            val result = try {
                dispatch(method, params)
            } catch (e: Exception) {
                Log.w(TAG, "Method $method failed: ${e.message}")
                return JSONObject().apply {
                    put("jsonrpc", "2.0")
                    put("id", id ?: JSONObject.NULL)
                    put("error", JSONObject().apply {
                        put("code", -32000)
                        put("message", e.message ?: "Internal error")
                    })
                }
            }

            return JSONObject().apply {
                put("jsonrpc", "2.0")
                put("id", id ?: JSONObject.NULL)
                put("result", result ?: JSONObject.NULL)
            }
        }

        private fun dispatch(method: String, params: JSONArray): Any? {
            return when (method) {
                "server.version" -> methods.serverVersion()
                "server.banner" -> methods.serverBanner()
                "server.donation_address" -> methods.serverDonationAddress()
                "server.peers.subscribe" -> JSONArray()
                "server.ping" -> JSONObject.NULL

                "blockchain.headers.subscribe" -> {
                    subscribedHeaders = true
                    methods.headersSubscribe()
                }

                "blockchain.scripthash.subscribe" -> {
                    val scripthash = params.getString(0)
                    require(SCRIPTHASH.matches(scripthash)) { "bad scripthash" }
                    require(subscribedScripthashes.size < MAX_SUBSCRIPTIONS) { "too many subscriptions" }
                    subscribedScripthashes.add(scripthash)
                    subscriptions.subscribeScripthash(scripthash)
                    methods.scripthashSubscribe(scripthash)
                }
                "blockchain.scripthash.get_balance" ->
                    methods.scripthashGetBalance(params.getString(0))
                "blockchain.scripthash.get_history" ->
                    methods.scripthashGetHistory(params.getString(0))
                "blockchain.scripthash.listunspent" ->
                    methods.scripthashListUnspent(params.getString(0))
                "blockchain.scripthash.get_mempool" ->
                    methods.scripthashGetMempool(params.getString(0))

                "blockchain.transaction.get" -> {
                    val txid = params.getString(0)
                    val verbose = if (params.length() > 1) params.optBoolean(1, false) else false
                    methods.transactionGet(txid, verbose)
                }
                "blockchain.transaction.broadcast" ->
                    methods.transactionBroadcast(params.getString(0))
                "blockchain.transaction.get_merkle" ->
                    methods.transactionGetMerkle(params.getString(0), params.getInt(1))

                "blockchain.block.header" -> {
                    val height = params.getInt(0)
                    val cpHeight = if (params.length() > 1 && !params.isNull(1)) params.getInt(1) else null
                    methods.blockHeader(height, cpHeight)
                }
                "blockchain.block.headers" -> {
                    val startHeight = params.getInt(0)
                    val count = params.getInt(1)
                    val cpHeight = if (params.length() > 2 && !params.isNull(2)) params.getInt(2) else null
                    methods.blockHeaders(startHeight, count, cpHeight)
                }

                "blockchain.estimatefee" ->
                    methods.estimateFee(params.getInt(0))
                "blockchain.relayfee" ->
                    methods.relayFee()

                "mempool.get_fee_histogram" ->
                    methods.mempoolFeeHistogram()

                "blockchain.transaction.id_from_pos" -> {
                    val height = params.getInt(0)
                    val txPos = params.getInt(1)
                    val wantMerkle = if (params.length() > 2) params.optBoolean(2, false) else false
                    methods.transactionIdFromPos(height, txPos, wantMerkle)
                }

                else -> throw IllegalArgumentException("Unknown method: $method")
            }
        }

        fun sendNotification(notification: SubscriptionManager.Notification) {
            when (notification) {
                is SubscriptionManager.Notification.NewBlock -> {
                    if (!subscribedHeaders) return
                    val msg = JSONObject().apply {
                        put("jsonrpc", "2.0")
                        put("method", "blockchain.headers.subscribe")
                        put("params", JSONArray().apply {
                            put(JSONObject().apply {
                                put("height", notification.height)
                                put("hex", notification.headerHex)
                            })
                        })
                    }
                    sendJson(msg, notification = true)
                }
                is SubscriptionManager.Notification.ScripthashChanged -> {
                    if (notification.scripthash !in subscribedScripthashes) return
                    val msg = JSONObject().apply {
                        put("jsonrpc", "2.0")
                        put("method", "blockchain.scripthash.subscribe")
                        put("params", JSONArray().apply {
                            put(notification.scripthash)
                            put(notification.statusHash ?: JSONObject.NULL)
                        })
                    }
                    sendJson(msg, notification = true)
                }
            }
        }

        private val sendLock = java.util.concurrent.locks.ReentrantLock()

        /**
         * Write one message. A notification comes from the shared poller thread:
         * if this client is still busy with an earlier write after a few seconds
         * it has stopped reading, and is dropped so the poller isn't held up.
         */
        private fun sendJson(json: JSONObject, notification: Boolean = false) {
            val s = json.toString()
            Log.d(TAG, ">>> ${s.take(200)}")
            sendLine(s, notification)
        }

        private fun sendLine(s: String, notification: Boolean) {
            if (notification) {
                if (!sendLock.tryLock(NOTIFY_WAIT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)) {
                    Log.w(TAG, "Dropping an Electrum client that stopped reading")
                    close()
                    return
                }
            } else {
                sendLock.lock()
            }
            try {
                writer?.println(s)
            } catch (e: Exception) {
                Log.d(TAG, "Send failed: ${e.message}")
            } finally {
                sendLock.unlock()
            }
        }

        fun close() {
            try { socket.close() } catch (_: Exception) {}
        }
    }
}
