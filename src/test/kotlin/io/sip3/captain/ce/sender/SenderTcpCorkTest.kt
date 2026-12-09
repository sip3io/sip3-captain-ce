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

import io.vertx.core.DeploymentOptions
import io.vertx.core.Future
import io.vertx.core.Vertx
import io.vertx.core.VertxOptions
import io.vertx.core.buffer.Buffer
import io.vertx.core.json.JsonObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.CompletionException
import java.util.concurrent.TimeUnit

class SenderTcpCorkTest {

    @Test
    fun `Legacy TCP and stream without cork preserve TCP_NODELAY`() = withVertx(false) { vertx ->
        val server = vertx.createNetServer().connectHandler { }.listen(0, "127.0.0.1").await()
        for (stream in listOf(false, true)) {
            val sender = Sender()
            val deployment = vertx.deployVerticle(sender, options(server.actualPort(), stream)).await()
            try {
                val tcpOptions = sender.tcpConnectionOptions()
                assertFalse(tcpOptions.isTcpCork)
                assertTrue(tcpOptions.isTcpNoDelay)
            } finally {
                vertx.undeploy(deployment).await()
            }
        }
    }

    @Test
    fun `Cork is rejected without stream`() = withVertx(false) { vertx ->
        val failure = assertThrows(Exception::class.java) {
            vertx.deployVerticle(Sender(), options(15060, false, true)).await()
        }
        val cause = assertInstanceOf(IllegalArgumentException::class.java, unwrapDeploymentFailure(failure))
        assertTrue(cause.message.orEmpty().contains("sender.tcp_cork requires sender.stream"))
    }

    @Test
    fun `Cork cannot silently fall back to NIO`() = withVertx(false) { vertx ->
        val failure = assertThrows(Exception::class.java) {
            vertx.deployVerticle(Sender(), options(15060, true, true)).await()
        }
        val cause = assertInstanceOf(IllegalStateException::class.java, unwrapDeploymentFailure(failure))
        assertTrue(cause.message.orEmpty().contains("sender.tcp_cork requires Linux native transport"))
    }

    @Test
    fun `Native TCP options deliver a short residual write without an explicit uncork`() {
        // This project bundles the Linux x86_64 epoll library. On that platform
        // a missing or unusable native transport is a test FAILURE, not a skip.
        assumeTrue(System.getProperty("os.name").equals("Linux", ignoreCase = true) &&
                System.getProperty("os.arch") in listOf("amd64", "x86_64"))
        withVertx(true) { vertx ->
            assertTrue(vertx.isNativeTransportEnabled(),
                "Linux native transport did not initialize: ${vertx.unavailableNativeTransportCause()}")

            val expected = "first-tail".toByteArray()
            val received = CompletableFuture<ByteArray>()
            val server = vertx.createNetServer().connectHandler { socket ->
                val bytes = Buffer.buffer()
                socket.handler { part ->
                    bytes.appendBuffer(part)
                    if (bytes.length() >= expected.size) received.complete(bytes.bytes)
                }
            }.listen(0, "127.0.0.1").await()

            val sender = Sender()
            vertx.deployVerticle(sender, options(server.actualPort(), true, true)).await()
            val tcpOptions = sender.tcpConnectionOptions()
            assertTrue(tcpOptions.isTcpCork)
            assertFalse(tcpOptions.isTcpNoDelay)

            // Exercise the same native NetClientOptions with an actual TCP
            // connection. Do not assert callback boundaries or exact timing;
            // these are not part of the TCP contract.
            val client = vertx.createNetClient(tcpOptions)
            val socket = client.connect(server.actualPort(), "127.0.0.1").await()
            socket.write(Buffer.buffer("first-")).await()
            socket.write(Buffer.buffer("tail")).await()
            assertArrayEquals(expected, received.get(5, TimeUnit.SECONDS))
        }
    }

    private fun options(port: Int, stream: Boolean, cork: Boolean? = null): DeploymentOptions {
        val sender = JsonObject().put("uri", "tcp://127.0.0.1:$port").put("stream", stream)
        cork?.let { sender.put("tcp_cork", it) }
        return DeploymentOptions().setConfig(JsonObject().put("sender", sender))
    }

    // Vert.x may report deployment failures directly or through a Future wrapper.
    private fun unwrapDeploymentFailure(error: Throwable): Throwable {
        var cause = error
        while (cause is ExecutionException || cause is CompletionException) {
            cause = cause.cause ?: break
        }
        return cause
    }

    private fun withVertx(native: Boolean, block: (Vertx) -> Unit) {
        val vertx = Vertx.vertx(VertxOptions().setPreferNativeTransport(native))
        try {
            block(vertx)
        } finally {
            vertx.close().await()
        }
    }

    private fun <T> Future<T>.await(): T = toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS)
}
