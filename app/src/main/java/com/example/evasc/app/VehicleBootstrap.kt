package com.example.evasc.app

import android.content.Context
import com.example.evasc.core.ClientRuntime
import com.example.evasc.core.ClientStatus
import com.example.evasc.core.LocationUpdateDto
import com.example.evasc.core.VehicleLocation
import com.example.evasc.core.VehicleProfile
import kotlinx.coroutines.CoroutineScope

/**
 * 차량 프로필, 위치 공급자, Transport, Runtime을 구성하고 앱 생명주기에 맞게 시작·종료한다
 * (설계서의 MobileBootstrap 자리).
 *
 * 설계서 "앱 시작·초기화" 순서를 지킨다:
 * 1) 차량 식별 정보와 GPS 권한 확인 2) Provider/Transport 구성 3) Presenter bind(서버 연결 전)
 * 4) Runtime.start()로 연결 5) 위치 공급·주기 송신 시작
 */
class VehicleBootstrap(
    private val context: Context,
    private val scope: CoroutineScope,
    private val presenter: YieldAlertPresenter,
    private val routeView: EmergencyRouteView,
    private val hasLocationPermission: () -> Boolean,
    private val onStatus: (ClientStatus) -> Unit,
    private val onLocation: (VehicleLocation) -> Unit,
    private val onSent: (LocationUpdateDto) -> Unit,
    private val onError: (Throwable) -> Unit,
) {
    private var runtime: ClientRuntime? = null
    private var provider: VehicleLocationProvider? = null

    val isRunning: Boolean get() = runtime != null

    suspend fun bootstrap(url: String, profile: VehicleProfile, intervalMs: Long) {
        if (runtime != null) return
        // 1. 권한이 거절되면 송신하지 않고 상태를 화면에 표시한다.
        if (!hasLocationPermission()) throw SecurityException("위치 권한이 없습니다")

        // 2. 객체 구성
        val source = VehicleLocationProvider(context, hasPermission = hasLocationPermission)
        val transport = SocketIoWsTransport(url)
        val rt = ClientRuntime(
            profile = profile,
            locationSource = source,
            transport = transport,
            scope = scope,
            intervalMs = intervalMs,
            onError = onError,
        )
        provider = source
        runtime = rt

        // 3. 구독 등록 (서버 연결 전에 등록해 초기 알림을 놓치지 않는다)
        presenter.bind(rt)
        routeView.bind(rt)
        rt.onStatusChange(onStatus)
        rt.onLocationSent(onSent)
        source.subscribe(onLocation)

        // 4~5. 연결 → 위치 공급·주기 송신 시작
        try {
            rt.start()
        } catch (e: Throwable) {
            shutdown()
            throw e
        }
    }

    /** 앱 종료·로그아웃 시 구독 해제 후 Runtime 정리. */
    suspend fun shutdown() {
        presenter.unbind()
        routeView.unbind()
        runtime?.dispose()
        runtime = null
        provider = null
    }
}
