package com.example.evasc.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.min
import kotlin.math.pow

/**
 * EVACS 서버 연결·이벤트 송수신·재연결.
 * 재연결은 지수 백오프(1s → 2s → 4s, 최대 10s). 의도적 종료 시에는 재연결하지 않는다.
 */
class EvacsWsClient(
    private val transport: WsTransport,
    private val scope: CoroutineScope,
    private val onError: (Throwable) -> Unit = {},
) {
    private var profile: VehicleProfile? = null
    private var status: ClientStatus = ClientStatus.STOPPED
    private var active = false
    private var generation = 0
    private var retryCount = 0
    private var retryJob: Job? = null

    private val eventListeners = CopyOnWriteArraySet<(ServerEvent) -> Unit>()
    private val statusListeners = CopyOnWriteArraySet<(ClientStatus) -> Unit>()
    private val cleanup: List<Unsubscribe> = listOf(
        transport.onMessage { event -> if (active) eventListeners.forEach { it(event) } },
        transport.onClose {
            if (active) {
                setStatus(ClientStatus.RECONNECTING)
                scheduleRetry()
            }
        },
    )

    fun getStatus(): ClientStatus = status

    fun onEvent(callback: (ServerEvent) -> Unit): Unsubscribe {
        eventListeners.add(callback)
        return { eventListeners.remove(callback) }
    }

    fun onStatusChange(callback: (ClientStatus) -> Unit): Unsubscribe {
        statusListeners.add(callback)
        return { statusListeners.remove(callback) }
    }

    /** 연결 요청에 차량 식별 정보를 담아 서버 연결. */
    suspend fun connect(profile: VehicleProfile) {
        if (active) return
        this.profile = profile
        active = true
        retryCount = 0
        attemptConnect(generation)
    }

    private fun setStatus(next: ClientStatus) {
        if (status == next) return
        status = next
        statusListeners.forEach { it(next) }
    }

    private suspend fun attemptConnect(gen: Int) {
        val p = profile
        if (!active || p == null || gen != generation) return
        setStatus(if (retryCount == 0) ClientStatus.CONNECTING else ClientStatus.RECONNECTING)
        try {
            transport.connect(p)
            if (!active || gen != generation) {
                transport.close()
                return
            }
            retryJob?.cancel()
            retryJob = null
            retryCount = 0
            setStatus(ClientStatus.CONNECTED)
        } catch (e: Throwable) {
            if (!active || gen != generation) return
            onError(e)
            setStatus(ClientStatus.RECONNECTING)
            scheduleRetry()
        }
    }

    private fun scheduleRetry() {
        if (!active || retryJob != null) return
        val delayMs = min(1000L * 2.0.pow(min(retryCount++, 4)).toLong(), 10_000L)
        retryJob = scope.launch {
            delay(delayMs)
            retryJob = null
            attemptConnect(generation)
        }
    }

    suspend fun reconnect() {
        if (!active) return
        retryJob?.cancel()
        retryJob = null
        setStatus(ClientStatus.RECONNECTING)
        attemptConnect(generation)
    }

    /** 위치 이벤트 송신, ACCEPTED/오류 ACK 확인. */
    suspend fun sendLocation(dto: LocationUpdateDto): Ack {
        check(status == ClientStatus.CONNECTED) { "WebSocket is not connected" }
        val ack = transport.send(OutboundEvent.VEHICLE_LOCATION_UPDATED, dto.toJson())
        if (!ack.accepted) throw IllegalStateException("Location update was rejected: ${ack.raw}")
        return ack
    }

    /** 알림 수신 확인 송신. */
    suspend fun sendAck(dto: YieldAlertAcknowledged) {
        check(status == ClientStatus.CONNECTED) { "WebSocket is not connected" }
        val ack = transport.send(OutboundEvent.YIELD_ALERT_ACKNOWLEDGED, dto.toJson())
        if (!ack.accepted) throw IllegalStateException("Alert receipt ACK was rejected")
    }

    suspend fun disconnect() {
        if (!active) return
        active = false
        generation++
        retryJob?.cancel()
        retryJob = null
        setStatus(ClientStatus.STOPPED)
        transport.close()
    }

    suspend fun dispose() {
        disconnect()
        cleanup.forEach { it() }
        eventListeners.clear()
        statusListeners.clear()
    }

    companion object {
        fun parseDetails(json: JSONObject?): JSONObject? = json
    }
}
