package com.example.evasc

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.example.evasc.app.AlertSpeaker
import com.example.evasc.app.VehicleBootstrap
import com.example.evasc.app.YieldAlertPresenter
import com.example.evasc.core.ClientStatus
import com.example.evasc.core.ServerEvent
import com.example.evasc.core.VehicleLocation
import com.example.evasc.core.VehicleProfile
import com.example.evasc.databinding.ActivityMainBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.Instant
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * 차량 대시보드 화면(Figma Emulator 페이지).
 * 상세설계서의 모바일 클라이언트 구성을 그대로 따른다:
 * MobileBootstrap → VehicleBootstrap, DeviceLocationProvider → VehicleLocationProvider,
 * ReactNativeWsTransport → SocketIoWsTransport, 나머지(ClientRuntime/LocationReporter/
 * EvacsWsClient/AlertHandler)는 com.example.evasc.core에 그대로 둔다.
 *
 * 화면은 홈 / 예외 상태 / 양보 알림 세 가지이고, 긴급차량도 같은 홈을 쓴다.
 * Wide/Narrow는 실제 앱 창 폭으로 고른다(values-w1200dp). 창 크기가 바뀌어도 액티비티를
 * 다시 만들지 않고(연결 유지) 레이아웃만 다시 붙인다.
 */
class MainActivity : AppCompatActivity() {

    private enum class Screen { CLEARED, HOME, CONNECTING, RECONNECTING, PERMISSION, NO_GPS }

    private lateinit var binding: ActivityMainBinding
    private lateinit var speaker: AlertSpeaker
    private lateinit var bootstrap: VehicleBootstrap
    private lateinit var url: String
    private lateinit var profile: VehicleProfile

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handler = Handler(Looper.getMainLooper())

    private var status = ClientStatus.STOPPED
    private var lastLocation: VehicleLocation? = null
    private var lastFixAtMs = 0L
    private var lastSentAtMs = 0L
    private var alert: ServerEvent.YieldAlertIssued? = null
    private var alertShownAtMs = 0L
    /** 알림이 끝난(서버 해제·만료 모두) 직후 "종료" 화면을 보여줄 마감 시각. */
    private var clearedUntilMs = 0L

    /** 디버그 전용 데모 모드(`--es demo true`): 백엔드·GPS 없이 목데이터 알림을 돌린다. */
    private var demo = false
    private var demoIndex = 0

    /** 상대 시간·GPS 끊김은 1초, 알림 만료 막대는 0.1초마다 다시 그린다. */
    private val ticker = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, if (alert != null || clearedUntilMs > System.currentTimeMillis()) 100L else 1000L)
        }
    }

    private lateinit var demoStep: Runnable
    private lateinit var demoReceiver: BroadcastReceiver

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { startIfReady() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 접속 정보는 기본값을 쓰고, 필요하면 `adb shell am start ... --es url ... --es vehicleId ...`로 바꾼다.
        // 이 Activity는 외부에 노출(런처)되므로, 다른 앱이 url을 바꿔 위치를 빼가지 못하게 디버그 빌드에서만 허용한다.
        val debuggable = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        fun extra(key: String) = if (debuggable) intent.getStringExtra(key) else null
        url = extra(EXTRA_URL) ?: DEFAULT_URL
        demo = extra(EXTRA_DEMO) == "true"
        profile = VehicleProfile(
            vehicleId = extra(EXTRA_VEHICLE_ID) ?: DEFAULT_VEHICLE_ID,
            vehicleType = (extra(EXTRA_VEHICLE_TYPE) ?: DEFAULT_VEHICLE_TYPE).uppercase(),
        )

        speaker = AlertSpeaker(this)
        val presenter = YieldAlertPresenter(
            speaker = speaker,
            runOnUi = { block -> runOnUiThread(block) },
            onShow = { a ->
                // 새 알림이거나 버전이 바뀌면 만료 막대를 처음부터 센다.
                if (a != alert) alertShownAtMs = System.currentTimeMillis()
                alert = a
                clearedUntilMs = 0L
                restartTicker()
            },
            onDismiss = {
                alert = null
                clearedUntilMs = System.currentTimeMillis() + CLEARED_MS
                restartTicker()
            },
        )
        bootstrap = VehicleBootstrap(
            context = applicationContext,
            scope = scope,
            presenter = presenter,
            hasLocationPermission = ::hasLocationPermission,
            onStatus = { s -> runOnUiThread { status = s; render() } },
            onLocation = { l ->
                runOnUiThread {
                    lastLocation = l
                    lastFixAtMs = System.currentTimeMillis()
                    render()
                }
            },
            onSent = { runOnUiThread { lastSentAtMs = System.currentTimeMillis() } },
            onError = { e -> Log.w(TAG, "client error: ${e.message}") },
        )

        inflate()
        if (demo) {
            status = ClientStatus.CONNECTED
            demoStep = Runnable {
                val d = DEMO_ALERTS[demoIndex++ % DEMO_ALERTS.size]
                presenter.showAlert(d.toAlert("demo-$demoIndex"))
                handler.postDelayed({
                    presenter.dismiss("demo-$demoIndex")
                    handler.postDelayed(demoStep, DEMO_GAP_MS)
                }, d.ttlSec * 1000L)
            }
            handler.postDelayed(demoStep, DEMO_GAP_MS)
            // adb로 알림 직접 쏘기. 자동 순환은 멈춘다.
            demoReceiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    handler.removeCallbacksAndMessages(null)
                    val d = DemoAlert(
                        i.getStringExtra("dir") ?: "REAR",
                        i.getStringExtra("action") ?: "YIELD_WHEN_SAFE",
                        i.getIntExtra("eta", 10).coerceIn(0, 120),
                        i.getIntExtra("ttl", 15).coerceIn(1, 120),
                    )
                    presenter.showAlert(d.toAlert("demo-adb"))
                    handler.postDelayed({ presenter.dismiss("demo-adb") }, d.ttlSec * 1000L)
                }
            }
            // DUMP 권한은 adb shell만 가진다. 다른 앱이 보낸 broadcast는 받지 않는다.
            ContextCompat.registerReceiver(
                this, demoReceiver, IntentFilter(ACTION_DEMO_ALERT),
                Manifest.permission.DUMP, null, ContextCompat.RECEIVER_EXPORTED,
            )
        } else if (hasLocationPermission()) {
            startIfReady()
        } else {
            permissionLauncher.launch(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            )
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        inflate()
    }

    override fun onResume() {
        super.onResume()
        // 설정 화면에서 권한을 켜고 돌아온 경우
        startIfReady()
        restartTicker()
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (::demoReceiver.isInitialized) unregisterReceiver(demoReceiver)
        scope.launch { bootstrap.shutdown() }
        speaker.shutdown()
        scope.cancel()
        super.onDestroy()
    }

    /** 현재 창 폭에 맞는 리소스(Wide/Narrow)로 레이아웃을 붙인다. */
    private fun inflate() {
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.tvVehicleId.text = profile.vehicleId
        binding.tvVehicleType.text = when (profile.vehicleType) {
            "NORMAL" -> "일반차량"
            "EMERGENCY" -> "긴급차량"
            else -> profile.vehicleType
        }
        val wide = resources.getBoolean(R.bool.is_wide)
        binding.homeMeta.visibility = if (wide) View.VISIBLE else View.GONE
        binding.tvHomeSubtitle.text = if (wide) "지금은 양보 알림이 없어요" else "양보 알림 없음 · 위치 공유 켜짐"
        render()
    }

    private fun startIfReady() {
        if (demo || !hasLocationPermission() || bootstrap.isRunning) return
        // 설계서: 일반 1Hz, 긴급 5~10Hz
        val intervalMs = if (profile.vehicleType == "EMERGENCY") 200L else 1000L
        scope.launch {
            runCatching { bootstrap.bootstrap(url, profile, intervalMs) }
                .onFailure { Log.w(TAG, "시작 실패: ${it.message}") }
        }
    }

    private fun openPermissionSettings() {
        startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        )
    }

    private fun hasLocationPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun restartTicker() {
        handler.removeCallbacks(ticker)
        ticker.run()
    }

    private fun render() {
        if (!::binding.isInitialized) return
        val now = System.currentTimeMillis()
        if (demo) {
            lastLocation = DEMO_FIX
            lastFixAtMs = now
        }
        // 내 속도는 GPS speedMps로만 계산한다. 최근 위치가 없으면 "–".
        val fix = lastLocation?.takeIf { now - lastFixAtMs <= GPS_STALE_MS }
        val speed = fix?.let { (it.speedMps * 3.6).roundToInt().toString() }

        val a = alert
        binding.alertRoot.visibility = if (a != null) View.VISIBLE else View.GONE
        binding.normalRoot.visibility = if (a != null) View.GONE else View.VISIBLE
        if (a != null) {
            binding.roadView.setSpeed(fix?.speedMps)
            renderAlert(a, speed, now)
            return
        }

        val screen = when {
            now < clearedUntilMs -> Screen.CLEARED
            !demo && !hasLocationPermission() -> Screen.PERMISSION
            status == ClientStatus.RECONNECTING -> Screen.RECONNECTING
            status != ClientStatus.CONNECTED -> Screen.CONNECTING
            fix == null -> Screen.NO_GPS
            else -> Screen.HOME
        }
        binding.homeGroup.visibility = if (screen == Screen.HOME) View.VISIBLE else View.GONE
        binding.stateGroup.visibility = if (screen == Screen.HOME) View.GONE else View.VISIBLE
        if (screen == Screen.HOME) {
            binding.tvHomeSpeed.text = speed
            return
        }

        when (screen) {
            Screen.CLEARED -> state(
                R.color.green_bg, R.drawable.ic_check,
                "양보 알림이 종료되었어요", "다시 양보 알림을 받는 중이에요", "켜짐",
            )
            Screen.RECONNECTING -> state(
                R.color.amber_bg, R.drawable.ic_state_reconnect,
                "다시 연결하는 중", "관제 서버와 연결이 끊겼어요", "일시 중지",
            )
            Screen.PERMISSION -> state(
                R.color.red_bg, R.drawable.ic_state_permission,
                "위치 권한이 꺼져 있어요", "위치를 보내지 못해 양보 알림을 받을 수 없어요", "꺼짐",
                button = "권한 설정 열기" to ::openPermissionSettings,
            )
            // [추가안] 설계서에 없는 상태. Figma 추가안대로 구현했다.
            Screen.CONNECTING -> state(
                R.color.blue_bg, R.drawable.ic_state_connecting,
                "관제 서버에 연결하는 중", "연결되면 양보 알림을 받을 수 있어요", "준비 중",
            )
            // [추가안] 설계서에 없는 상태. 최근 GPS_STALE_MS 안에 위치가 한 번도 안 들어온 경우.
            Screen.NO_GPS -> state(
                R.color.amber_bg, R.drawable.ic_state_gps,
                "위치를 찾는 중이에요", "GPS 신호가 잡히면 위치 공유를 시작해요", "대기 중",
            )
            Screen.HOME -> Unit
        }
        binding.tvStateUpdated.text = relativeTime(now, lastSentAtMs)
        binding.tvStateSpeed.text = speed ?: "–"
        binding.tvStateSpeed.setTextColor(
            ContextCompat.getColor(this, if (speed != null) R.color.text_primary else R.color.text_tertiary)
        )
    }

    private fun state(
        @ColorRes bg: Int,
        @DrawableRes icon: Int,
        title: String,
        subtitle: String,
        sharing: String,
        button: Pair<String, () -> Unit>? = null,
    ) {
        binding.stateCard.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, bg))
        binding.ivStateIcon.setImageResource(icon)
        binding.tvStateTitle.text = title
        binding.tvStateSubtitle.text = subtitle
        binding.tvStateSharing.text = sharing
        binding.btnState.visibility = if (button != null) View.VISIBLE else View.GONE
        binding.btnState.text = button?.first
        binding.btnState.setOnClickListener(button?.let { (_, action) -> View.OnClickListener { action() } })
    }

    private fun renderAlert(a: ServerEvent.YieldAlertIssued, speed: String?, now: Long) {
        // 기존 프로토콜 값(BEHIND/AHEAD)을 화면용 값으로 맞춘다.
        val direction = when (val d = a.approachDirection?.uppercase()) {
            "BEHIND" -> "REAR"
            "AHEAD" -> "FRONT"
            else -> d
        }
        val action = a.recommendedAction?.uppercase()
        binding.roadView.setScene(direction, action)

        val directionLabel = DIRECTION_LABELS[direction]
        binding.tvAlertDirection.visibility = if (directionLabel != null) View.VISIBLE else View.GONE
        binding.tvAlertDirection.text = directionLabel

        // 서버 ETA는 이 버전을 받은 시점 기준이다. 받은 뒤 흐른 시간만큼 줄여 보여준다.
        val eta = a.etaSeconds
        binding.roadView.setApproach(eta, alertShownAtMs)
        val remaining = eta?.let { ceil(it - (now - alertShownAtMs) / 1000.0).toInt().coerceAtLeast(0) }
        binding.etaRow.visibility = if (remaining != null) View.VISIBLE else View.GONE
        binding.tvAlertEta.text = remaining?.toString()
        binding.tvAlertSpeed.text = speed ?: "–"

        // 알려진 권장 행동이면 아이콘+정해진 문구, 아니면 기존처럼 서버가 보낸 message를 보여준다.
        val actionUi = ACTIONS[action]
        val actionText = actionUi?.second ?: a.message
        binding.actionCard.visibility = if (actionText != null) View.VISIBLE else View.GONE
        binding.ivAction.visibility = if (actionUi != null) View.VISIBLE else View.GONE
        actionUi?.let { binding.ivAction.setImageResource(it.first) }
        binding.tvAction.text = actionText

        // 만료 막대: 이 버전을 받은 시점부터 expiresAt까지 남은 비율
        val expiresAt = runCatching { Instant.parse(a.expiresAt).toEpochMilli() }.getOrNull()
        val total = expiresAt?.minus(alertShownAtMs)
        binding.alertProgress.progress = if (expiresAt != null && total != null && total > 0) {
            (((expiresAt - now).toDouble() / total).coerceIn(0.0, 1.0) * 1000).toInt()
        } else 0
    }

    private fun relativeTime(now: Long, at: Long): String {
        if (at == 0L) return "없음"
        val sec = ((now - at) / 1000).coerceAtLeast(0)
        return when {
            sec < 60 -> "${sec}초 전"
            sec < 3600 -> "${sec / 60}분 전"
            else -> "${sec / 3600}시간 전"
        }
    }

    companion object {
        private const val TAG = "MainActivity"
        const val EXTRA_URL = "url"
        const val EXTRA_VEHICLE_ID = "vehicleId"
        const val EXTRA_VEHICLE_TYPE = "vehicleType"
        const val EXTRA_DEMO = "demo"
        private const val ACTION_DEMO_ALERT = "com.example.evasc.DEMO_ALERT"

        private const val DEMO_GAP_MS = 4_000L
        private val DEMO_FIX = VehicleLocation(37.4979, 127.0276, 15.5, 0.0, "")

        private class DemoAlert(val direction: String, val action: String, val etaSec: Int, val ttlSec: Int) {
            fun toAlert(id: String) = ServerEvent.YieldAlertIssued(
                alertId = id,
                alertVersion = 1,
                expiresAt = Instant.now().plusSeconds(ttlSec.toLong()).toString(),
                details = JSONObject()
                    .put("approachDirection", direction)
                    .put("recommendedAction", action)
                    .put("etaSeconds", etaSec)
                    .put("message", "긴급차량이 접근 중입니다. 양보해 주세요."),
            )
        }

        private val DEMO_ALERTS = listOf(
            DemoAlert("REAR", "MOVE_RIGHT_WHEN_SAFE", 12, 18),
            DemoAlert("FRONT", "CLEAR_INTERSECTION_FIRST", 8, 14),
            DemoAlert("REAR_LEFT", "YIELD_WHEN_SAFE", 10, 16),
            DemoAlert("REAR_RIGHT", "YIELD_WHEN_SAFE", 10, 16),
        )

        /** EVACS 서버. 로컬 서버로 붙으려면 `--es url http://10.0.2.2:8080`(에뮬레이터에서 호스트 PC). */
        private const val DEFAULT_URL = "http://13.124.156.140:8080"
        private const val DEFAULT_VEHICLE_ID = "EVASC-AVD-01"
        private const val DEFAULT_VEHICLE_TYPE = "NORMAL"

        /** GPS 갱신 주기(1초)의 5배 동안 위치가 없으면 "GPS 신호 없음"으로 본다. */
        /** 알림 종료 화면을 보여주는 시간. */
        private const val CLEARED_MS = 2_500L

        private const val GPS_STALE_MS = 5_000L

        private val DIRECTION_LABELS = mapOf(
            "FRONT" to "전방에서 접근",
            "REAR" to "후방에서 접근",
            "REAR_LEFT" to "후방 좌측에서 접근",
            "REAR_RIGHT" to "후방 우측에서 접근",
            "LEFT" to "좌측에서 접근",
            "RIGHT" to "우측에서 접근",
        )

        private val ACTIONS = mapOf(
            "CLEAR_INTERSECTION_FIRST" to (R.drawable.ic_action_up to "교차로를 먼저 통과하세요"),
            "MOVE_RIGHT_WHEN_SAFE" to (R.drawable.ic_action_right to "안전할 때 우측으로 이동하세요"),
            "YIELD_WHEN_SAFE" to (R.drawable.ic_action_right to "안전할 때 양보하세요"),
        )
    }
}
