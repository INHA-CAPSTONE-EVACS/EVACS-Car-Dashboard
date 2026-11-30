package com.example.evasc.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 위치 수집 주기와 서버 송신 주기를 분리한다.
 * 최신 위치가 없거나, 값이 안 바뀌었거나, 이전 송신이 진행 중이면 전송하지 않는다.
 */
class LocationReporter(
    private val vehicleId: String,
    private val scope: CoroutineScope,
    private val send: suspend (LocationUpdateDto) -> Unit,
    private val onError: (Throwable) -> Unit = {},
    private val onSent: (LocationUpdateDto) -> Unit = {},
) {
    private var latest: VehicleLocation? = null
    private var timer: Job? = null
    private var sequence = 0L
    private var busy = false
    private var version = 0L
    private var sentVersion = 0L

    /** 송신 타이머 시작. 일반 1Hz, 긴급 5~10Hz. 중복 호출 시 타이머를 늘리지 않는다. */
    fun start(intervalMs: Long = 1000L) {
        require(intervalMs > 0) { "intervalMs must be positive" }
        if (timer != null) return
        timer = scope.launch {
            while (isActive) {
                delay(intervalMs)
                tick()
            }
        }
    }

    /** 최신 위치만 갱신하여 보관. */
    fun handleLocation(location: VehicleLocation) {
        latest = location
        version++
    }

    /** 차량별 위치 갱신 순번 증가. 재연결 시 세션 경계에서 초기화한다. */
    fun nextSequence(): Long = ++sequence

    fun resetSequence() {
        sequence = 0
        sentVersion = 0
        version = 0
    }

    suspend fun tick() {
        val snapshot = latest
        if (busy || snapshot == null || version == sentVersion) return
        busy = true
        val sending = version
        val dto = LocationUpdateDto(vehicleId = vehicleId, sequence = nextSequence(), location = snapshot)
        try {
            send(dto)
            sentVersion = sending
            onSent(dto)
        } catch (e: Throwable) {
            // 오류는 기록만 하고, 다음 주기에 최신 위치를 새 sequence로 재전송한다.
            onError(e)
        } finally {
            busy = false
        }
    }

    fun stop() {
        timer?.cancel()
        timer = null
    }
}
