package com.example.evasc.app

import android.util.Log
import com.example.evasc.core.Ack
import com.example.evasc.core.OutboundEvent
import com.example.evasc.core.ServerEvent
import com.example.evasc.core.Unsubscribe
import com.example.evasc.core.VehicleProfile
import com.example.evasc.core.WsTransport
import io.socket.client.IO
import io.socket.client.Socket
import io.socket.engineio.client.transports.WebSocket
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * WsTransport 구현(설계서의 ReactNativeWsTransport 자리). 실제 EVACS 서버 프로토콜을 사용한다.
 *
 * - 핸드셰이크: query { vehicleId, vehicleType }. 식별 정보가 없으면 서버가 즉시 disconnect 한다.
 * - 연결 완료 판정은 소켓 connect가 아니라 `connection.ready` 수신이다.
 * - socket.io 자체 재연결은 끈다. 재연결 정책은 EvacsWsClient의 지수 백오프가 소유한다.
 */
class SocketIoWsTransport(private val url: String) : WsTransport {

    private var socket: Socket? = null
    private val messageListeners = CopyOnWriteArraySet<(ServerEvent) -> Unit>()
    private val closeListeners = CopyOnWriteArraySet<() -> Unit>()

    override suspend fun connect(profile: VehicleProfile) {
        closeSocket()
        val opts = IO.Options().apply {
            query = "vehicleId=${enc(profile.vehicleId)}&vehicleType=${enc(profile.vehicleType)}"
            transports = arrayOf(WebSocket.NAME)
            reconnection = false
        }
        val s = IO.socket(url, opts)
        socket = s

        listOf(
            YIELD_ALERT to { p: JSONObject -> parseAlert(p) },
            YIELD_ALERT_CLEARED to { p: JSONObject -> ServerEvent.YieldAlertCleared(p.optString("alertId")) },
            EMERGENCY_ROUTE_UPDATED to { p: JSONObject ->
                ServerEvent.EmergencyRouteUpdated(p.optInt("routeVersion", Int.MIN_VALUE), p)
            },
        ).forEach { (wire, mapper) ->
            s.on(wire) { args ->
                val payload = args.firstOrNull() as? JSONObject ?: JSONObject()
                val event = mapper(payload)
                messageListeners.forEach { it(event) }
            }
        }
        s.on(Socket.EVENT_DISCONNECT) { closeListeners.forEach { it() } }

        try {
            withTimeout(CONNECT_TIMEOUT_MS) {
                suspendCancellableCoroutine<Unit> { cont ->
                    s.once(CONNECTION_READY) { if (cont.isActive) cont.resume(Unit) }
                    s.once(Socket.EVENT_CONNECT_ERROR) { args ->
                        if (cont.isActive) cont.resumeWithException(
                            IllegalStateException("connect_error: ${args.firstOrNull()}")
                        )
                    }
                    s.connect()
                }
            }
        } catch (e: TimeoutCancellationException) {
            closeSocket()
            throw IllegalStateException("connection.ready 미수신 (${CONNECT_TIMEOUT_MS}ms)")
        } catch (e: Throwable) {
            closeSocket()
            throw e
        }
    }

    override suspend fun send(event: OutboundEvent, payload: JSONObject): Ack {
        val s = socket ?: throw IllegalStateException("gateway is not connected")
        if (!s.connected()) throw IllegalStateException("gateway is not connected")

        return when (event) {
            OutboundEvent.VEHICLE_LOCATION_UPDATED -> withTimeout(ACK_TIMEOUT_MS) {
                suspendCancellableCoroutine { cont ->
                    s.emit(LOCATION_UPDATE, arrayOf<Any>(payload), io.socket.client.Ack { args ->
                        val reply = args.firstOrNull() as? JSONObject
                        val accepted = reply?.optString("status") == "ACCEPTED"
                        if (cont.isActive) cont.resume(Ack(accepted, reply?.toString()))
                    })
                }
            }
            // 서버에 수신부가 아직 없다(설계서 범위 밖). ACK를 기다리면 타임아웃이므로 발사 후 성공 처리.
            OutboundEvent.YIELD_ALERT_ACKNOWLEDGED -> {
                s.emit(YIELD_ALERT_ACK, payload)
                Log.d(TAG, "yield.alert.ack $payload")
                Ack(true, null)
            }
        }
    }

    override fun onMessage(callback: (ServerEvent) -> Unit): Unsubscribe {
        messageListeners.add(callback)
        return { messageListeners.remove(callback) }
    }

    override fun onClose(callback: () -> Unit): Unsubscribe {
        closeListeners.add(callback)
        return { closeListeners.remove(callback) }
    }

    override suspend fun close() = closeSocket()

    private fun closeSocket() {
        socket?.let {
            it.off()
            it.disconnect()
            it.close()
        }
        socket = null
    }

    private fun parseAlert(p: JSONObject) = ServerEvent.YieldAlertIssued(
        alertId = p.optString("alertId").ifBlank { p.optString("eventId") },
        alertVersion = p.optInt("alertVersion", 0),
        // 서버가 만료 시각을 안 주면 기본 수명을 부여해 화면이 영원히 떠 있지 않게 한다.
        expiresAt = p.optString("expiresAt").ifBlank {
            java.time.Instant.now().plusSeconds(DEFAULT_ALERT_TTL_SEC).toString()
        },
        details = p,
    )

    private fun enc(v: String) = URLEncoder.encode(v, "UTF-8")

    companion object {
        private const val TAG = "SocketIoWsTransport"
        const val LOCATION_UPDATE = "location.update"
        const val CONNECTION_READY = "connection.ready"
        const val YIELD_ALERT = "yield.alert"
        const val YIELD_ALERT_CLEARED = "yield.alert.cleared"
        const val EMERGENCY_ROUTE_UPDATED = "emergency.route.updated"
        const val YIELD_ALERT_ACK = "yield.alert.ack"
        private const val CONNECT_TIMEOUT_MS = 10_000L
        private const val ACK_TIMEOUT_MS = 5_000L
        private const val DEFAULT_ALERT_TTL_SEC = 30L
    }
}
