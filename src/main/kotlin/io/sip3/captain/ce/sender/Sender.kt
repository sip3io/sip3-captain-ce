/*
 * Copyright 2018-2026 SIP3.IO, Corp.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.sip3.captain.ce.sender

import io.github.oshai.kotlinlogging.KotlinLogging
import io.micrometer.core.instrument.Metrics
import io.sip3.captain.ce.RoutesCE
import io.sip3.commons.vertx.annotations.Instance
import io.sip3.commons.transport.Sip3ZstdStream
import io.vertx.core.AbstractVerticle
import io.vertx.core.buffer.Buffer
import io.vertx.core.datagram.DatagramSocket
import io.vertx.core.datagram.DatagramSocketOptions
import io.vertx.core.http.WebSocket
import io.vertx.core.net.NetClient
import io.vertx.core.net.NetClientOptions
import io.vertx.core.net.NetSocket
import java.net.URI
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicLong

/**
 * Sends encoded packets to `SIP3 Salto`.
 */
@Instance
open class Sender : AbstractVerticle() {

    private val logger = KotlinLogging.logger {}

    companion object {
        const val MAX_BACKLOG_BYTES = 1024L * 1024 * 1024
        // Shared by every Sender verticle in the JVM. This is a queued-data
        // budget, not an estimate of heap or kernel socket memory.
        private val backlogBytes = AtomicLong()

        private fun reserveBacklog(bytes: Long, limit: Long): Boolean {
            while (true) {
                val current = backlogBytes.get()
                if (bytes > limit - current) return false
                if (backlogBytes.compareAndSet(current, current + bytes)) return true
            }
        }

        private fun releaseBacklog(bytes: Long) {
            backlogBytes.addAndGet(-bytes)
        }
    }

    lateinit var uri: URI
    var reconnectionTimeout = 1000L
    var reusePort = true
    private var delimiter = Buffer.buffer("\r\n\r\n3PIS\r\n\r\n")

    var tcpClient: NetClient? = null
    var udp: DatagramSocket? = null
    var tcp: NetSocket? = null
    var ws: WebSocket? = null

    private val packetsSent = Metrics.counter("packets_sent")
    private val buffersDropped = Metrics.counter("sender_buffers_dropped")
    private val tcpWritesFailed = Metrics.counter("sender_tcp_writes_failed")
    private val tcpQueue = ArrayDeque<Pair<Buffer, Int>>()
    private var tcpQueuedBytes = 0L
    private var maxTcpQueueBytes = MAX_BACKLOG_BYTES
    private var tcpWriteQueueMaxBytes = 4 * 1024 * 1024
    private var connecting = false
    private var reconnectTimer: Long? = null
    private var stopping = false
    private var stream = false
    private var tcpCork = false
    private var compressor: Sip3ZstdStream.Compressor? = null

    override fun start() {
        config().getJsonObject("sender").let { config ->
            uri = URI(config.getString("uri") ?: throw IllegalArgumentException("uri"))
            config.getLong("reconnection_timeout")?.let { reconnectionTimeout = it }
            config.getBoolean("reuse_port")?.let { reusePort = it }

            stream = config.getBoolean("stream", false)
            if (stream) {
                require(uri.scheme == "tcp") { "Streaming transport requires TCP" }
                require(config.getString("compression", "zstd") == "zstd") { "Streaming transport requires zstd" }
            }
            tcpCork = config.getBoolean("tcp_cork", false)
            require(!tcpCork || stream) { "sender.tcp_cork requires sender.stream: true over TCP" }
            if (tcpCork) {
                require(System.getProperty("os.name").equals("Linux", ignoreCase = true)) {
                    "sender.tcp_cork requires Linux native transport"
                }
                check(vertx.isNativeTransportEnabled()) {
                    "sender.tcp_cork requires Linux native transport; set preferNativeTransport=true in Vert.x options and check the Netty epoll native library"
                }
                logger.info { "Streaming TCP configured: TCP_CORK=true, TCP_NODELAY=false, native transport=true" }
            }
            config.getString("delimiter")?.let { delimiter = Buffer.buffer(it) }
            config.getLong("queue_max_bytes")?.let { maxTcpQueueBytes = it }
            config.getInteger("write_queue_max_bytes")?.let { tcpWriteQueueMaxBytes = it }
            require(maxTcpQueueBytes in 1..MAX_BACKLOG_BYTES) { "sender.queue_max_bytes must be between 1 byte and 1 GiB" }
            require(tcpWriteQueueMaxBytes > 0) { "sender.write_queue_max_bytes must be positive" }
        }

        when (uri.scheme) {
            "udp" -> openUdpConnection()
            "tcp" -> openTcpConnection()
            "ws" -> openWsConnection()
            else -> throw NotImplementedError("Unknown protocol: $uri")
        }

        vertx.eventBus().localConsumer<List<Buffer>>(RoutesCE.sender) { event ->
            try {
                val buffers = event.body()
                send(buffers)
            } catch (e: Exception) {
                logger.error(e) { "Sender 'send()' failed." }
            }
        }
    }

    open fun openUdpConnection() {
        val options = DatagramSocketOptions().apply {
            isIpV6 = uri.host.matches(Regex("\\[.*]"))
            isReusePort = reusePort
        }
        udp = vertx.createDatagramSocket(options)
        logger.info { "UDP connection opened: $uri" }
    }

    open fun openTcpConnection() {
        if (stopping || connecting || tcp != null) return
        reconnectTimer?.let { vertx.cancelTimer(it) }
        reconnectTimer = null
        connecting = true
        if (tcpClient == null) {
            val options = tcpConnectionOptions()
            tcpClient = vertx.createNetClient(options)
        }

        tcpClient!!.connect(uri.port, uri.host)
            .onFailure { t ->
                connecting = false
                logger.error(t) { "Sender 'openTcpConnection()' failed." }
                tcp = null
                scheduleTcpReconnect()
            }
            .onSuccess { socket ->
                connecting = false
                if (stopping) {
                    socket.close()
                    return@onSuccess
                }
                logger.info { "TCP connection opened: $uri" }
                if (stream) {
                    try {
                        compressor = Sip3ZstdStream.Compressor()
                    } catch (e: Throwable) {
                        logger.error(e) { "Unable to initialize Zstd stream" }
                        socket.close()
                        scheduleTcpReconnect()
                        return@onSuccess
                    }
                }
                socket.setWriteQueueMaxSize(tcpWriteQueueMaxBytes)
                socket.drainHandler { flushTcpQueue() }
                socket.exceptionHandler { t ->
                    logger.error(t) { "Sender TCP socket failed: $uri" }
                    if (stream) invalidateStream(socket)
                }
                tcp = socket.closeHandler {
                    logger.info { "TCP connection closed: $uri" }
                    if (tcp === socket) {
                        tcp = null
                        closeCompressor()
                    }
                    scheduleTcpReconnect()
                }
                flushTcpQueue()
            }
    }

    private fun closeCompressor() {
        val current = compressor
        compressor = null
        current?.close()
    }

    private fun invalidateStream(socket: NetSocket) {
        if (tcp !== socket) return
        tcp = null
        closeCompressor()
        socket.close()
        scheduleTcpReconnect()
    }

    private fun scheduleTcpReconnect() {
        if (stopping || reconnectTimer != null) return
        reconnectTimer = vertx.setTimer(reconnectionTimeout) {
            reconnectTimer = null
            openTcpConnection()
        }
    }

    open fun tcpConnectionOptions(): NetClientOptions {
        return NetClientOptions().apply {
            isReusePort = reusePort
            isTcpKeepAlive = true
            // The Linux TCP stack coalesces the already compressed byte stream
            // according to the connection's current MSS. No user-space MTU or padding.
            setTcpNoDelay(!tcpCork)
            setTcpCork(tcpCork)
        }
    }

    open fun openWsConnection() {
        throw NotImplementedError("WebSocket transport is available in EE version")
    }


    fun send(buffers: List<Buffer>) {
        if (stream) {
            buffers.forEach { batch -> sendStream(batch) }
            return
        }
        udp?.let { socket ->
            buffers.forEach { buffer ->
                socket.send(buffer, uri.port, uri.host)
                    .onFailure { t ->
                        buffersDropped.increment()
                        logger.error(t) { "UDP socket 'write()' failed." }
                    }
                    .onSuccess { packetsSent.increment() }
            }
        }
        if (uri.scheme == "tcp" && buffers.isNotEmpty()) {
            val size = buffers.sumOf { it.length().toLong() + delimiter.length() }
            val socket = tcp
            // The common case is a writable socket and an empty pending queue.
            // Send it immediately; the emergency RAM limit must never throttle
            // a writable TCP transport.
            val direct = socket != null && tcpQueue.isEmpty() && !socket.writeQueueFull()
            if (!direct && !reserveBacklog(size, maxTcpQueueBytes)) {
                buffersDropped.increment(buffers.size.toDouble())
                logger.warn { "Sender emergency RAM backlog limit reached: dropping ${buffers.size} buffers; shared queued bytes=${backlogBytes.get()}" }
            } else {
                try {
                    require(size <= Int.MAX_VALUE) { "Sender batch is too large: $size" }
                    val frame = Buffer.buffer(size.toInt())
                    buffers.forEach {
                        frame.appendBuffer(it)
                        frame.appendBuffer(delimiter)
                    }
                    if (direct) {
                        writeTcp(socket!!, frame, buffers.size)
                    } else {
                        tcpQueue.addLast(frame to buffers.size)
                        tcpQueuedBytes += size
                        flushTcpQueue()
                    }
                } catch (e: Exception) {
                    if (!direct) releaseBacklog(size)
                    throw e
                }
            }
        }
        ws?.let { socket ->
            buffers.forEach { buffer ->
                socket.writeBinaryMessage(buffer)
                    .onFailure { t ->
                        buffersDropped.increment()
                        logger.error(t) { "Websocket 'writeBinaryMessage()' failed." }
                    }
                    .onSuccess { packetsSent.increment() }
            }
        }
    }

    private fun sendStream(batch: Buffer) {
        val size = batch.length().toLong()
        require(size in 1L..Sip3ZstdStream.BATCH_BYTES.toLong())
        val socket = tcp
        if (socket != null && tcpQueue.isEmpty() && !socket.writeQueueFull()) {
            writeTcp(socket, batch, 1)
        } else if (reserveBacklog(size, maxTcpQueueBytes)) {
            tcpQueue.addLast(batch to 1)
            tcpQueuedBytes += size
            flushTcpQueue()
        } else {
            buffersDropped.increment()
            logger.warn { "Sender emergency RAM backlog limit reached: dropping stream batch of $size bytes" }
        }
    }

    private fun flushTcpQueue() {
        val socket = tcp ?: return
        while (tcp === socket && tcpQueue.isNotEmpty() && !socket.writeQueueFull()) {
            val (frame, bufferCount) = tcpQueue.removeFirst()
            tcpQueuedBytes -= frame.length()
            writeTcp(socket, frame, bufferCount, frame.length().toLong())
        }
    }

    private fun writeTcp(socket: NetSocket, frame: Buffer, count: Int, reservedBytes: Long = 0L) {
        try {
            val wire = if (stream) Buffer.buffer(checkNotNull(compressor).compress(frame.bytes)) else frame
            socket.write(wire).onComplete { result ->
                if (reservedBytes > 0) releaseBacklog(reservedBytes)
                if (result.succeeded()) {
                    packetsSent.increment(count.toDouble())
                } else {
                    tcpWritesFailed.increment(count.toDouble())
                    logger.error(result.cause()) { "TCP socket 'write()' failed; delivery outcome unknown." }
                    if (stream) invalidateStream(socket)
                }
            }
        } catch (e: Exception) {
            if (reservedBytes > 0) releaseBacklog(reservedBytes)
            tcpWritesFailed.increment(count.toDouble())
            logger.error(e) { "TCP socket 'write()' threw; delivery outcome unknown." }
            if (stream) invalidateStream(socket)
        }
    }

    override fun stop() {
        stopping = true
        reconnectTimer?.let { vertx.cancelTimer(it) }
        reconnectTimer = null
        if (tcpQueue.isNotEmpty()) {
            logger.warn { "Sender stopped with ${tcpQueue.size} pending TCP batches ($tcpQueuedBytes bytes)" }
            buffersDropped.increment(tcpQueue.sumOf { it.second }.toDouble())
            tcpQueue.clear()
            releaseBacklog(tcpQueuedBytes)
            tcpQueuedBytes = 0
        }
        closeCompressor()
        tcp?.close()
        udp?.close()
        ws?.close()
        tcpClient?.close()
    }
}
