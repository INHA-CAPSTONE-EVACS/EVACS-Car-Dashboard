package com.example.evasc.app

import android.view.View
import android.widget.TextView
import com.example.evasc.core.ClientRuntime
import com.example.evasc.core.ServerEvent
import com.example.evasc.core.Unsubscribe

/**
 * 양보 알림 이벤트를 화면 상태와 음성 안내로 연결한다.
 * 고대비 전체화면, 접근 방향 아이콘, 예상 도달 시간, 안내 문구를 표시하고 음성을 출력한다.
 */
class YieldAlertPresenter(
    private val overlay: View,
    private val direction: TextView,
    private val eta: TextView,
    private val message: TextView,
    private val stateLabel: TextView,
    private val detailLabel: TextView,
    private val speaker: AlertSpeaker,
    private val runOnUi: (() -> Unit) -> Unit,
) {
    private var unsubscribe: Unsubscribe? = null
    private var currentAlertId: String? = null
    /** 같은 알림에서 권장 행동이 바뀐 경우에만 화면·음성을 갱신한다. */
    private var lastSpoken: String? = null

    /** onAlert 구독 등록. 초기 알림을 놓치지 않도록 서버 연결 전에 호출한다. */
    fun bind(runtime: ClientRuntime) {
        unbind()
        unsubscribe = runtime.onAlert { alert, alertId ->
            runOnUi {
                if (alert == null) dismiss(alertId) else showAlert(alert)
            }
        }
    }

    fun showAlert(alert: ServerEvent.YieldAlertIssued) {
        currentAlertId = alert.alertId
        val text = alert.message ?: "긴급차량이 접근 중입니다. 양보해 주세요."
        direction.text = arrowFor(alert.approachDirection)
        eta.text = alert.etaSeconds?.let { "약 ${it}초 후 도달" } ?: ""
        message.text = text
        overlay.visibility = View.VISIBLE

        stateLabel.text = "양보 요청 (v${alert.alertVersion})"
        detailLabel.text = "alertId=${alert.alertId}\n만료 ${alert.expiresAt}\n${text}"

        if (text != lastSpoken) {
            lastSpoken = text
            speaker.speak(text)
        }
    }

    /** 해제 또는 만료 시 별도 조작 없이 화면을 자동으로 닫는다. */
    fun dismiss(alertId: String) {
        if (currentAlertId != null && currentAlertId != alertId) return
        currentAlertId = null
        lastSpoken = null
        overlay.visibility = View.GONE
        stateLabel.text = "수신 대기 중"
        detailLabel.text = "직전 알림 종료 (alertId=$alertId)"
        speaker.stop()
    }

    fun unbind() {
        unsubscribe?.invoke()
        unsubscribe = null
    }

    private fun arrowFor(approachDirection: String?): String = when (approachDirection?.uppercase()) {
        "FRONT", "AHEAD" -> "⬇"   // 전방에서 마주 옴 → 화면에선 내려오는 방향
        "REAR", "BEHIND" -> "⬆"   // 후방에서 추월 접근
        "LEFT" -> "⬅"
        "RIGHT" -> "➡"
        else -> "⚠"
    }
}
