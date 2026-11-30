package com.example.evasc.core

import org.json.JSONObject

/**
 * 상세설계서 "모바일 클라이언트 상세 설계"의 Shared Client(client-core) 계약을 Kotlin으로 옮긴 것.
 * TypeScript `client-core/src/contracts.ts`와 1:1로 맞춘다 — 필드명을 바꾸면 서버/SUMO와 어긋난다.
 */

typealias Unsubscribe = () -> Unit

data class VehicleProfile(
    val vehicleId: String,
    val vehicleType: String,
)

data class VehicleLocation(
    val latitude: Double,
    val longitude: Double,
    val speedMps: Double,
    val headingDegrees: Double,
    val measuredAt: String,
    /** 진행방향 기준 가장 오른쪽 차선이 0. 실제 GPS로는 판별 불가하므로 보통 null. */
    val laneIndex: Int? = null,
    val laneCount: Int? = null,
    /** 설계서 범위 밖. 화면 표시용 부가 정보라 서버 DTO에는 넣지 않는다. */
    val provider: String = "unknown",
)

data class LocationUpdateDto(
    val vehicleId: String,
    val sequence: Long,
    val location: VehicleLocation,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("vehicleId", vehicleId)
        put("sequence", sequence)
        put("latitude", location.latitude)
        put("longitude", location.longitude)
        put("speedMps", location.speedMps)
        put("headingDegrees", location.headingDegrees)
        put("measuredAt", location.measuredAt)
        location.laneIndex?.let { put("laneIndex", it) }
        location.laneCount?.let { put("laneCount", it) }
    }
}

data class YieldAlertAcknowledged(
    val alertId: String,
    val alertVersion: Int,
    val receivedAt: String,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("alertId", alertId)
        put("alertVersion", alertVersion)
        put("receivedAt", receivedAt)
    }
}

/** 서버가 내려보내는 이벤트. `details`는 Gateway 계약이 확정될 때까지 opaque하게 둔다. */
sealed interface ServerEvent {
    data class YieldAlertIssued(
        val alertId: String,
        val alertVersion: Int,
        val expiresAt: String,
        val details: JSONObject?,
    ) : ServerEvent {
        /** Alert Worker가 만든 한국어 안내 문구. 클라이언트가 문장을 재조립하지 않는다. */
        val message: String? get() = details?.optString("message")?.takeIf { it.isNotBlank() }
        val approachDirection: String? get() = details?.optString("approachDirection")?.takeIf { it.isNotBlank() }
        val etaSeconds: Int? get() = details?.optInt("etaSeconds", -1)?.takeIf { it >= 0 }
        val recommendedAction: String? get() = details?.optString("recommendedAction")?.takeIf { it.isNotBlank() }
    }

    data class YieldAlertCleared(val alertId: String) : ServerEvent

    data class EmergencyRouteUpdated(
        val routeVersion: Int,
        val details: JSONObject?,
    ) : ServerEvent
}

enum class OutboundEvent { VEHICLE_LOCATION_UPDATED, YIELD_ALERT_ACKNOWLEDGED }

/** 정규화된 ACK. 와이어 응답과 send 호출의 대응은 Transport 구현체 책임이다. */
data class Ack(val accepted: Boolean, val raw: Any? = null)

enum class ClientStatus { STOPPED, CONNECTING, CONNECTED, RECONNECTING }

/** 위치 공급 계약. 실제 GPS와 SUMO 위치가 같은 인터페이스를 쓴다. */
interface LocationSource {
    suspend fun start()
    fun subscribe(callback: (VehicleLocation) -> Unit): Unsubscribe
    fun stop()
}

/** 소켓 프레이밍·인증·ACK 대응은 구현체가 소유한다. */
interface WsTransport {
    suspend fun connect(profile: VehicleProfile)
    suspend fun send(event: OutboundEvent, payload: JSONObject): Ack
    fun onMessage(callback: (ServerEvent) -> Unit): Unsubscribe
    fun onClose(callback: () -> Unit): Unsubscribe
    suspend fun close()
}
