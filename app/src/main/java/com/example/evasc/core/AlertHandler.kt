package com.example.evasc.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

/**
 * 양보 알림·해제·경로 이벤트를 검증한 뒤 구독자에게 전달하고 ACK를 보낸다.
 *
 * - alertVersion이 같거나 낮은 알림은 무시한다(중복 전달이어도 ACK는 보낸다).
 * - routeVersion이 더 큰 경우에만 경로를 통지한다.
 * - expiresAt이 지난 활성 알림은 expireStale()이 자동 종료한다.
 */
class AlertHandler(
    private val scope: CoroutineScope,
    private val acknowledge: suspend (ServerEvent.YieldAlertIssued) -> Unit,
    private val onError: (Throwable) -> Unit = {},
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    private val active = ConcurrentHashMap<String, ServerEvent.YieldAlertIssued>()
    private val highestVersion = ConcurrentHashMap<String, Int>()
    private var routeVersion = Int.MIN_VALUE
    private val pendingAcks = ConcurrentHashMap<String, ServerEvent.YieldAlertIssued>()
    private val sendingAcks = ConcurrentHashMap.newKeySet<String>()

    private val alertListeners = CopyOnWriteArraySet<(ServerEvent.YieldAlertIssued?, String) -> Unit>()
    private val routeListeners = CopyOnWriteArraySet<(ServerEvent.EmergencyRouteUpdated) -> Unit>()

    /** alert가 null이면 해당 alertId의 알림 종료를 뜻한다. */
    fun onAlert(callback: (ServerEvent.YieldAlertIssued?, String) -> Unit): Unsubscribe {
        alertListeners.add(callback)
        return { alertListeners.remove(callback) }
    }

    fun onRoute(callback: (ServerEvent.EmergencyRouteUpdated) -> Unit): Unsubscribe {
        routeListeners.add(callback)
        return { routeListeners.remove(callback) }
    }

    fun handleAlert(alert: ServerEvent.YieldAlertIssued) {
        // 중복 전달이어도 수신 확인은 보낸다.
        pendingAcks["${alert.alertId}:${alert.alertVersion}"] = alert
        flushAcknowledgements()

        val expiresAt = parseTime(alert.expiresAt) ?: return
        if (alert.alertVersion <= (highestVersion[alert.alertId] ?: Int.MIN_VALUE)) return
        highestVersion[alert.alertId] = alert.alertVersion
        if (expiresAt <= now()) {
            remove(alert.alertId)
            return
        }
        active[alert.alertId] = alert
        alertListeners.forEach { it(alert, alert.alertId) }
    }

    fun handleCleared(event: ServerEvent.YieldAlertCleared) = remove(event.alertId)

    fun handleRouteUpdated(route: ServerEvent.EmergencyRouteUpdated) {
        if (route.routeVersion <= routeVersion) return
        routeVersion = route.routeVersion
        routeListeners.forEach { it(route) }
    }

    /** expiresAt이 지난 활성 알림을 자동 종료. */
    fun expireStale(nowMs: Long = now()) {
        active.entries.toList().forEach { (id, alert) ->
            val expiresAt = parseTime(alert.expiresAt)
            if (expiresAt == null || expiresAt <= nowMs) remove(id)
        }
    }

    /** 연결이 CONNECTED가 된 시점에도 호출해 밀린 ACK를 흘려보낸다. */
    fun flushAcknowledgements() {
        pendingAcks.forEach { (key, alert) ->
            if (!sendingAcks.add(key)) return@forEach
            scope.launch {
                try {
                    acknowledge(alert)
                    pendingAcks.remove(key, alert)
                } catch (e: Throwable) {
                    onError(e)
                } finally {
                    sendingAcks.remove(key)
                }
            }
        }
    }

    private fun remove(id: String) {
        if (active.remove(id) == null) return
        alertListeners.forEach { it(null, id) }
    }

    fun clear() {
        active.clear()
        highestVersion.clear()
        pendingAcks.clear()
        sendingAcks.clear()
        routeVersion = Int.MIN_VALUE
    }

    private fun parseTime(value: String?): Long? = runCatching { Instant.parse(value).toEpochMilli() }.getOrNull()
}
