package com.example.evasc.app

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import com.example.evasc.core.LocationSource
import com.example.evasc.core.Unsubscribe
import com.example.evasc.core.VehicleLocation
import java.time.Instant
import java.util.concurrent.CopyOnWriteArraySet

/**
 * LocationSource 구현(설계서의 DeviceLocationProvider 자리).
 * 네이티브 GPS를 VehicleLocation으로 변환한다.
 *
 * Pleos FusedLocation SDK는 "준비 중" 상태라 쓸 수 없어 표준 LocationManager를 사용한다.
 * 에뮬레이터에서는 `adb emu geo fix <lon> <lat>`로 좌표를 주입한다.
 */
class VehicleLocationProvider(
    context: Context,
    private val minIntervalMs: Long = 1000L,
    private val hasPermission: () -> Boolean,
    // GPS로는 차선을 판별할 수 없어 고정 상수를 쓴다(편도 2차선, 진행방향 기준 왼쪽 = index 1).
    // 서버 검증은 laneCount > 0, laneIndex >= 0만 보고, Location/Emergency Worker는 이 값을 읽지 않는다.
    private val laneCount: Int = 2,
    private val laneIndex: Int = 1,
) : LocationSource {

    private val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val subscribers = CopyOnWriteArraySet<(VehicleLocation) -> Unit>()
    private var listener: LocationListener? = null

    @SuppressLint("MissingPermission")
    override suspend fun start() {
        // 위치 권한을 확인한 뒤 감시를 시작한다. 거절 시 예외로 상태를 통지한다.
        if (!hasPermission()) throw SecurityException("위치 권한이 없습니다")
        if (listener != null) return
        val l = LocationListener { location -> subscribers.forEach { it(location.toVehicleLocation()) } }
        listener = l
        listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .filter { manager.allProviders.contains(it) }
            .forEach { manager.requestLocationUpdates(it, minIntervalMs, 0f, l, Looper.getMainLooper()) }
    }

    override fun subscribe(callback: (VehicleLocation) -> Unit): Unsubscribe {
        subscribers.add(callback)
        return { subscribers.remove(callback) }
    }

    override fun stop() {
        listener?.let { manager.removeUpdates(it) }
        listener = null
        subscribers.clear()
    }

    private fun Location.toVehicleLocation(): VehicleLocation {
        // 서버 검증 범위: speedMps >= 0, 0 <= headingDegrees < 360
        val heading = ((bearing.toDouble() % 360) + 360) % 360
        return VehicleLocation(
            latitude = latitude,
            longitude = longitude,
            speedMps = if (hasSpeed() && speed >= 0f) speed.toDouble() else 0.0,
            headingDegrees = heading,
            measuredAt = Instant.ofEpochMilli(if (time > 0) time else System.currentTimeMillis()).toString(),
            laneIndex = laneIndex,
            laneCount = laneCount,
            provider = provider ?: "unknown",
        )
    }
}
