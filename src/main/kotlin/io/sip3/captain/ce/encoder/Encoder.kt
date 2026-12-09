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

package io.sip3.captain.ce.encoder

import io.github.oshai.kotlinlogging.KotlinLogging
import io.netty.buffer.ByteBuf
import io.netty.buffer.CompositeByteBuf
import io.netty.buffer.Unpooled
import io.sip3.captain.ce.RoutesCE
import io.sip3.captain.ce.domain.Packet
import io.sip3.commons.PacketTypes
import io.sip3.commons.transport.Sip3ZstdStream
import io.sip3.commons.domain.payload.Encodable
import io.sip3.commons.domain.payload.RawPayload
import io.sip3.commons.util.getBytes
import io.sip3.commons.util.writeTlv
import io.sip3.commons.vertx.annotations.Instance
import io.sip3.commons.vertx.util.localSend
import io.vertx.core.AbstractVerticle
import io.vertx.core.buffer.Buffer
import io.vertx.core.internal.buffer.BufferInternal
import java.io.ByteArrayOutputStream
import java.util.zip.DeflaterOutputStream

/**
 * Encodes packets to SIP3 protocol
 */
@Instance
class Encoder : AbstractVerticle() {

    private val logger = KotlinLogging.logger {}

    companion object {

        const val HEADER_LENGTH = 6 // Prefix + Protocol Version + Compressed Flag

        val PREFIX = byteArrayOf(
            0x53.toByte(), // S
            0x49.toByte(), // I
            0x50.toByte(), // P
            0x33.toByte(), // 3
        )

        const val PROTO_VERSION = 0x02
        const val PACKET_VERSION = 0x01

        const val TAG_TIMESTAMP_TIME = 1
        const val TAG_TIMESTAMP_NANOS = 2
        const val TAG_SRC_ADDR = 3
        const val TAG_DST_ADDR = 4
        const val TAG_SRC_PORT = 5
        const val TAG_DST_PORT = 6
        const val TAG_PROTOCOL_CODE = 7
        const val TAG_PAYLOAD = 8
    }

    private val buffers = mutableListOf<Buffer>()
    private var bulkSize = 1
    private var flushInterval = 10L
    private var flushTimer: Long? = null

    private var mtuSize = 1450
    private var stream = false
    private var streamBatch = Buffer.buffer()

    override fun start() {
        stream = config().getJsonObject("sender")?.getBoolean("stream", false) ?: false
        config().getJsonObject("encoder")?.let { config ->
            config.getInteger("mtu_size")?.let {
                mtuSize = it
            }
            config.getInteger("bulk_size")?.let {
                bulkSize = it
            }
            config.getLong("flush_interval")?.let { flushInterval = it }
        }
        if (!stream) require(bulkSize > 0) { "encoder.bulk_size must be positive" }
        if (!stream) require(mtuSize > HEADER_LENGTH) { "encoder.mtu_size must exceed SIP3 header length" }
        require(flushInterval > 0) { "encoder.flush_interval must be positive" }
        flushTimer = vertx.setPeriodic(flushInterval) { if (stream) flushStream() else flushPending() }

        vertx.eventBus().localConsumer<List<Packet>>(RoutesCE.encoder) { event ->
            try {
                val packets = event.body()
                handle(packets)
            } catch (e: Exception) {
                logger.error(e) { "Encoder 'handle()' failed." }
            }
        }
    }

    fun handle(packets: List<Packet>) {
        if (stream) {
            packets.forEach { input ->
                val packet = encodePacket(input)
                try {
                    if (streamBatch.length() + packet.readableBytes() > Sip3ZstdStream.BATCH_BYTES) flushStream()
                    streamBatch.appendBytes(packet.getBytes())
                    if (streamBatch.length() == Sip3ZstdStream.BATCH_BYTES) flushStream()
                } finally {
                    packet.release()
                }
            }
            return
        }
        var cumulativeBuffer = encodeHeader()

        packets.forEach { input ->
            val packet = encodePacket(input)
            // Check if packet is smaller or equal MTU
            // Otherwise, compress and send it separately
            if (packet.writerIndex() + HEADER_LENGTH > mtuSize) {
                // Preserve wire order: queued uncompressed packets must go first.
                if (cumulativeBuffer.writerIndex() > HEADER_LENGTH) {
                    send(cumulativeBuffer)
                    cumulativeBuffer = encodeHeader()
                }
                val os = ByteArrayOutputStream()
                DeflaterOutputStream(os).use { it.write(packet.getBytes()) }
                val compressedBuffer = encodeHeader(1).apply {
                    addComponent(true, Unpooled.wrappedBuffer(os.toByteArray()))
                }
                send(compressedBuffer)

                return@forEach
            }

            // Check if cumulative buffer has enough capacity
            // Otherwise, send it further and create a new one
            if (cumulativeBuffer.writerIndex() + packet.writerIndex() > mtuSize) {
                if (cumulativeBuffer.writerIndex() > HEADER_LENGTH) send(cumulativeBuffer)
                cumulativeBuffer = encodeHeader()
            }

            cumulativeBuffer.addComponent(true, packet)
        }

        if (cumulativeBuffer.writerIndex() > HEADER_LENGTH) {
            send(cumulativeBuffer)
        }
    }

    private fun encodeHeader(compressed: Int = 0): CompositeByteBuf {
        val header = Unpooled.buffer(HEADER_LENGTH).apply {
            writeBytes(PREFIX)
            writeByte(PROTO_VERSION)
            writeByte(compressed)
        }

        return Unpooled.compositeBuffer().apply {
            addComponent(true, header)
        }
    }

    private fun encodePacket(packet: Packet): ByteBuf {
        return when(packet.payload) {
            is RawPayload -> encodeRawPacket(packet)
            else -> encodeSip3Packet(packet)
        }
    }

    private fun encodeSip3Packet(packet: Packet): ByteBuf {
        val srcAddrLength = packet.srcAddr.size
        val dstAddrLength = packet.dstAddr.size

        val payload = (packet.payload as Encodable).encode().getBytes()
        val payloadLength = payload.size

        // Packet length will be calculated accordingly to the following formula
        //
        // Fixed Part:
        // 2  - Type & Version
        // 2  - Length
        //
        // Tag-Length-Value Part:
        // 11 - Milliseconds
        // 7  - Nanoseconds
        // 3+ - Source Address
        // 3+ - Destination Address
        // 5  - Source Port
        // 5  - Destination Port
        // 4  - Protocol Code
        // 3+ - Payload
        //
        // In total it will be 45+
        val packetLength = 45 + srcAddrLength + dstAddrLength + payloadLength
        require(packetLength <= 0xFFFF) { "SIP3 packet exceeds 16-bit protocol length: $packetLength" }

        return Unpooled.buffer(packetLength).apply {
            writeByte(PacketTypes.SIP3.toInt())
            writeByte(PACKET_VERSION)
            writeShort(packetLength)

            writeTlv(TAG_TIMESTAMP_TIME, packet.timestamp)
            writeTlv(TAG_TIMESTAMP_NANOS, packet.nanos)

            writeTlv(TAG_SRC_ADDR, packet.srcAddr)
            writeTlv(TAG_DST_ADDR, packet.dstAddr)
            writeTlv(TAG_SRC_PORT, packet.srcPort.toShort())
            writeTlv(TAG_DST_PORT, packet.dstPort.toShort())

            writeTlv(TAG_PROTOCOL_CODE, packet.protocolCode)
            writeTlv(TAG_PAYLOAD, payload)
        }
    }

    private fun encodeRawPacket(packet: Packet): ByteBuf {
        val payload = (packet.payload as Encodable).encode().getBytes()
        val payloadLength = payload.size

        // Packet length will be calculated accordingly to the following formula
        //
        // Fixed Part:
        // 2  - Type & Version
        // 2  - Length
        //
        // Tag-Length-Value Part:
        // 11 - Milliseconds
        // 7  - Nanoseconds
        // 3+ - Payload
        //
        // In total it will be 25+
        val packetLength = 25 + payloadLength
        require(packetLength <= 0xFFFF) { "RAW packet exceeds 16-bit protocol length: $packetLength" }

        return Unpooled.buffer(packetLength).apply {
            writeByte(PacketTypes.RAW.toInt())
            writeByte(PACKET_VERSION)
            writeShort(packetLength)

            writeTlv(TAG_TIMESTAMP_TIME, packet.timestamp)
            writeTlv(TAG_TIMESTAMP_NANOS, packet.nanos)
            writeTlv(TAG_PAYLOAD, payload)
        }
    }

    private fun send(buffer: ByteBuf) {
        buffers.add(BufferInternal.buffer(buffer))
        if (buffers.size >= bulkSize) flushPending()
    }

    private fun flushStream() {
        if (streamBatch.length() == 0) return
        val batch = streamBatch
        streamBatch = Buffer.buffer()
        vertx.eventBus().localSend(RoutesCE.sender, listOf(batch))
    }

    private fun flushPending() {
        if (buffers.isEmpty()) return
        vertx.eventBus().localSend(RoutesCE.sender, buffers.toList())
        buffers.clear()
    }

    override fun stop() {
        flushTimer?.let { vertx.cancelTimer(it) }
        if (stream) flushStream() else flushPending()
    }
}