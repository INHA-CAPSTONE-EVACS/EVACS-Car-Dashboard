package com.example.evasc

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.example.evasc.app.AlertSpeaker
import com.example.evasc.app.EmergencyRouteView
import com.example.evasc.app.VehicleBootstrap
import com.example.evasc.app.YieldAlertPresenter
import com.example.evasc.core.ClientStatus
import com.example.evasc.core.LocationUpdateDto
import com.example.evasc.core.VehicleLocation
import com.example.evasc.core.VehicleProfile
import com.example.evasc.databinding.ActivityMainBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * 차량 대시보드 화면.
 * 상세설계서의 모바일 클라이언트 구성을 그대로 따른다:
 * MobileBootstrap → VehicleBootstrap, DeviceLocationProvider → VehicleLocationProvider,
 * ReactNativeWsTransport → SocketIoWsTransport, 나머지(ClientRuntime/LocationReporter/
 * EvacsWsClient/AlertHandler)는 com.example.evasc.core에 그대로 둔다.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var speaker: AlertSpeaker
    private lateinit var presenter: YieldAlertPresenter
    private lateinit var routeView: EmergencyRouteView
    private lateinit var bootstrap: VehicleBootstrap

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val logLines = ArrayDeque<String>()
    private var sentCount = 0

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        if (granted[Manifest.permission.ACCESS_FINE_LOCATION] != true) {
            log("위치 권한 거부됨 — 위치 송신 불가")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.etUrl.setText(DEFAULT_URL)
        binding.etVehicleId.setText(DEFAULT_VEHICLE_ID)
        binding.etVehicleType.setText(DEFAULT_VEHICLE_TYPE)

        speaker = AlertSpeaker(this)
        binding.swTts.setOnCheckedChangeListener { _, checked -> speaker.enabled = checked }

        presenter = YieldAlertPresenter(
            overlay = binding.alertOverlay,
            direction = binding.tvOverlayDirection,
            eta = binding.tvOverlayEta,
            message = binding.tvOverlayMessage,
            stateLabel = binding.tvAlertState,
            detailLabel = binding.tvAlertDetail,
            speaker = speaker,
            runOnUi = { block -> runOnUiThread(block) },
        )
        routeView = EmergencyRouteView(binding.tvRoute) { block -> runOnUiThread(block) }

        bootstrap = VehicleBootstrap(
            context = applicationContext,
            scope = scope,
            presenter = presenter,
            routeView = routeView,
            hasLocationPermission = ::hasLocationPermission,
            onStatus = { status -> runOnUiThread { renderStatus(status) } },
            onLocation = { location -> runOnUiThread { renderLocation(location) } },
            onSent = { dto -> runOnUiThread { renderSent(dto) } },
            onError = { e -> runOnUiThread { log("오류: ${e.message}") } },
        )

        binding.btnConnect.setOnClickListener { toggle() }

        if (!hasLocationPermission()) {
            permissionLauncher.launch(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            )
        }
    }

    override fun onDestroy() {
        scope.launch { bootstrap.shutdown() }
        speaker.shutdown()
        scope.cancel()
        super.onDestroy()
    }

    private fun toggle() {
        if (bootstrap.isRunning) {
            scope.launch {
                bootstrap.shutdown()
                renderStatus(ClientStatus.STOPPED)
                log("사용자 요청으로 종료")
            }
            return
        }
        val url = binding.etUrl.text.toString().trim()
        val vehicleId = binding.etVehicleId.text.toString().trim()
        val vehicleType = binding.etVehicleType.text.toString().trim().uppercase()
        if (url.isEmpty() || vehicleId.isEmpty() || vehicleType.isEmpty()) {
            Toast.makeText(this, "URL / vehicleId / vehicleType을 입력하세요", Toast.LENGTH_SHORT).show()
            return
        }
        // 설계서: 일반 1Hz, 긴급 5~10Hz
        val intervalMs = if (vehicleType == "EMERGENCY") 200L else 1000L
        log("시작: $vehicleId($vehicleType) → $url, ${intervalMs}ms 주기")
        scope.launch {
            runCatching { bootstrap.bootstrap(url, VehicleProfile(vehicleId, vehicleType), intervalMs) }
                .onFailure { log("시작 실패: ${it.message}") }
        }
    }

    private fun hasLocationPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun renderStatus(status: ClientStatus) {
        val color = when (status) {
            ClientStatus.CONNECTED -> R.color.dash_ok
            ClientStatus.CONNECTING, ClientStatus.RECONNECTING -> R.color.dash_warn
            ClientStatus.STOPPED -> R.color.dash_muted
        }
        binding.tvConnState.text = "● $status"
        binding.tvConnState.setTextColor(ContextCompat.getColor(this, color))
        binding.btnConnect.text = if (bootstrap.isRunning) "종료" else "시작"
        log("상태 $status")
    }

    private fun renderLocation(location: VehicleLocation) {
        binding.tvCoords.text = String.format("%.6f, %.6f", location.latitude, location.longitude)
        binding.tvSpeed.text = String.format("속도 %.1f m/s   방위 %.0f°", location.speedMps, location.headingDegrees)
        binding.tvMeta.text = "측정시각 ${location.measuredAt}  ·  provider=${location.provider}"
    }

    private fun renderSent(dto: LocationUpdateDto) {
        sentCount++
        binding.tvAck.text = "전송 ${sentCount}건 · sequence ${dto.sequence} ACCEPTED"
    }

    private fun log(line: String) {
        val stamp = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"))
        logLines.addFirst("[$stamp] $line")
        while (logLines.size > 12) logLines.removeLast()
        binding.tvLog.text = logLines.joinToString("\n")
    }

    companion object {
        /** 에뮬레이터에서 호스트 PC는 10.0.2.2. evacs-ws-server 기본 포트는 8080. */
        private const val DEFAULT_URL = "http://10.0.2.2:8080"
        private const val DEFAULT_VEHICLE_ID = "EVASC-AVD-01"
        private const val DEFAULT_VEHICLE_TYPE = "NORMAL"
    }
}
