package com.example.evasc.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Instant

/**
 * LocationSource와 WsTransport를 외부에서 주입받아 차량 한 대의 클라이언트 동작을 조립한다.
 * 설계서 "앱 시작·초기화" 순서를 그대로 따른다: 구독 등록 → 서버 연결 → 위치 공급/주기 송신 시작.
 */
class ClientRuntime(
    private val profile: VehicleProfile,
    private val locationSource: LocationSource,
    transport: WsTransport,
    private val scope: CoroutineScope,
    private val intervalMs: Long = 1000L,
    private val onError: (Throwable) -> Unit = {},
) {
    private val ws = EvacsWsClient(transport, scope, onError)
    private val alerts = AlertHandler(
        scope = scope,
        acknowledge = { alert ->
            ws.sendAck(
                YieldAlertAcknowledged(
                    alertId = alert.alertId,
                    alertVersion = alert.alertVersion,
                    receivedAt = Instant.now().toString(),
                )
            )
        },
        onError = onError,
    )
    val reporter = LocationReporter(
        vehicleId = profile.vehicleId,
        scope = scope,
        send = { dto -> ws.sendLocation(dto) },
        onError = onError,
        onSent = { dto -> sentListeners.forEach { it(dto) } },
    )

    private val sentListeners = java.util.concurrent.CopyOnWriteArraySet<(LocationUpdateDto) -> Unit>()
    private val internal = mutableListOf<Unsubscribe>()
    private var locationSubscription: Unsubscribe? = null
    private var expiryTimer: Job? = null
    private var running = false

    init {
        internal += ws.onEvent { event ->
            when (event) {
                is ServerEvent.YieldAlertIssued -> alerts.handleAlert(event)
                is ServerEvent.YieldAlertCleared -> alerts.handleCleared(event)
                is ServerEvent.EmergencyRouteUpdated -> alerts.handleRouteUpdated(event)
            }
        }
        internal += ws.onStatusChange { status ->
            if (status == ClientStatus.CONNECTED) {
                // 재연결 시 sequence는 세션 경계에서 초기화하고, 밀린 ACK를 흘려보낸다.
                reporter.resetSequence()
                alerts.flushAcknowledgements()
            }
        }
    }

    suspend fun start() {
        if (running) return
        running = true
        try {
            ws.connect(profile)
            locationSubscription = locationSource.subscribe { reporter.handleLocation(it) }
            locationSource.start()
            reporter.start(intervalMs)
            expiryTimer = scope.launch {
                while (isActive) {
                    delay(1000)
                    alerts.expireStale()
                }
            }
        } catch (e: Throwable) {
            stop()
            throw e
        }
    }

    suspend fun stop() {
        if (!running) return
        running = false
        reporter.stop()
        expiryTimer?.cancel()
        expiryTimer = null
        locationSubscription?.invoke()
        locationSubscription = null
        locationSource.stop()
        ws.disconnect()
        alerts.clear()
    }

    fun onAlert(callback: (ServerEvent.YieldAlertIssued?, String) -> Unit): Unsubscribe = alerts.onAlert(callback)
    fun onRoute(callback: (ServerEvent.EmergencyRouteUpdated) -> Unit): Unsubscribe = alerts.onRoute(callback)
    fun onStatusChange(callback: (ClientStatus) -> Unit): Unsubscribe = ws.onStatusChange(callback)
    fun onLocationSent(callback: (LocationUpdateDto) -> Unit): Unsubscribe {
        sentListeners.add(callback)
        return { sentListeners.remove(callback) }
    }

    fun getStatus(): ClientStatus = ws.getStatus()

    suspend fun dispose() {
        stop()
        internal.forEach { it() }
        internal.clear()
        ws.dispose()
    }
}
