package com.kiekk.ledger.pgmock

import com.sun.net.httpserver.HttpServer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

data class ReceivedCallback(val receivedAtMillis: Long, val body: JsonNode) {
    val eventId: String get() = body["eventId"].asString()
    val eventType: String get() = body["eventType"].asString()
    val transactionKey: String get() = body["transactionKey"].asString()
}

/** 테스트 안에서 가맹점 역할을 하는 콜백 수신 서버 */
class CallbackReceiver : AutoCloseable {
    private val mapper = JsonMapper.builder().build()
    private val server = HttpServer.create(InetSocketAddress("localhost", 0), 0)
    val received = CopyOnWriteArrayList<ReceivedCallback>()

    val url: String get() = "http://localhost:${server.address.port}/callbacks"

    init {
        server.createContext("/callbacks") { exchange ->
            val body = exchange.requestBody.readBytes()
            received += ReceivedCallback(System.currentTimeMillis(), mapper.readTree(body))
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.start()
    }

    fun awaitCount(count: Int, timeoutMillis: Long = 5_000): List<ReceivedCallback> {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (received.size < count && System.currentTimeMillis() < deadline) Thread.sleep(20)
        return received.toList()
    }

    override fun close() {
        server.stop(0)
    }
}
