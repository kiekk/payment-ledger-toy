package com.kiekk.ledger.api.callback

import com.kiekk.ledger.api.pg.PgClients
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import tools.jackson.core.JacksonException
import tools.jackson.databind.json.JsonMapper

/**
 * PG 콜백을 받는다. 하는 일은 저장뿐이다. 200 의 뜻은 "처리했다"가 아니라 "받아 두었다"이다.
 * 여기서 PG 를 조회하거나 결제를 바꾸지 않는다. PG 가 기다리는 동안 할 일을 줄여야 재전송이 줄어든다.
 * 저장에 실패하면 예외가 그대로 나가 5xx 가 되고, PG 가 다시 보낸다.
 */
@RestController
class CallbackController(
    private val inbox: CallbackInboxRepository,
    private val worker: CallbackWorker,
    private val pgClients: PgClients,
    private val jsonMapper: JsonMapper,
) {

    @PostMapping("/api/v1/pg/{vendor}/callbacks")
    fun receive(@PathVariable vendor: String, @RequestBody payload: String) {
        if (pgClients.find(vendor) == null) throw ResponseStatusException(HttpStatus.NOT_FOUND, "모르는 벤더다")

        val json = try {
            jsonMapper.readTree(payload)
        } catch (e: JacksonException) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "JSON 이 아니다")
        }
        // 중복을 가리는 데 필요한 값만 꺼낸다. 나머지는 원문 그대로 둔다.
        val eventId = json["eventId"]?.asString()?.takeIf { it.isNotBlank() && it.length <= 64 }
            ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "eventId 는 1~64자여야 한다")
        val transactionKey = json["transactionKey"]?.asString()?.take(64)

        inbox.insertIfAbsent(vendor, eventId, transactionKey, payload)

        // 저장이 커밋된 뒤에 워커를 깨운다. 이 신호는 잃어도 된다. 폴링이 집는다.
        worker.signal()
    }
}
