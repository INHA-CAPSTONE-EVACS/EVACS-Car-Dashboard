package com.example.evasc.app

import com.example.evasc.core.ClientRuntime
import com.example.evasc.core.ServerEvent
import com.example.evasc.core.Unsubscribe

/**
 * 양보 알림 이벤트를 화면 상태와 음성 안내로 연결한다.
 * 화면 그리기는 onShow/onDismiss를 받은 쪽(MainActivity)이 Wide/Narrow 레이아웃에 맞게 한다.
 */
class YieldAlertPresenter(
    private val speaker: AlertSpeaker,
    private val runOnUi: (() -> Unit) -> Unit,
    private val onShow: (ServerEvent.YieldAlertIssued) -> Unit,
    private val onDismiss: () -> Unit,
) {
    private var unsubscribe: Unsubscribe? = null
    private var currentAlertId: String? = null
    /** 같은 알림에서 안내 문구가 바뀐 경우에만 음성을 다시 낸다. */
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
        onShow(alert)
        val text = alert.message ?: "긴급차량이 접근 중입니다. 양보해 주세요."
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
        onDismiss()
        speaker.stop()
    }

    fun unbind() {
        unsubscribe?.invoke()
        unsubscribe = null
    }
}
