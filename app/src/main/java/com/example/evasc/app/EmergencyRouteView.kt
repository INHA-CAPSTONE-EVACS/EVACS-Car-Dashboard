package com.example.evasc.app

import android.widget.TextView
import com.example.evasc.core.ClientRuntime
import com.example.evasc.core.ServerEvent
import com.example.evasc.core.Unsubscribe
import org.json.JSONArray

/**
 * 긴급차량 경로·정체 구간 표시(설계서의 EmergencyRouteView, 제안 항목).
 * 지도 컴포넌트를 쓰지 않는 최소 구현 — 경유 좌표 수, 예상 소요 시간, 정체 구간을 텍스트로 요약한다.
 */
class EmergencyRouteView(
    private val label: TextView,
    private val runOnUi: (() -> Unit) -> Unit,
) {
    private var unsubscribe: Unsubscribe? = null

    fun bind(runtime: ClientRuntime) {
        unbind()
        unsubscribe = runtime.onRoute { route -> runOnUi { render(route) } }
    }

    fun render(route: ServerEvent.EmergencyRouteUpdated) {
        val details = route.details
        val waypoints = details?.optJSONArray("waypoints") ?: JSONArray()
        val etaSeconds = details?.optInt("etaSeconds", -1)?.takeIf { it >= 0 }
        val congested = details?.optJSONArray("congestedSegments") ?: JSONArray()

        val head = buildString {
            append("routeVersion ${route.routeVersion}\n")
            append("경유 좌표 ${waypoints.length()}개")
            etaSeconds?.let { append("  ·  예상 소요 ${it / 60}분 ${it % 60}초") }
        }
        label.text = if (congested.length() > 0) {
            head + "\n전방 정체 구간 ${congested.length()}곳" + renderCongestion(congested)
        } else {
            head
        }
    }

    /** 이벤트에 정체 구간이 포함될 경우에만 표시한다. */
    private fun renderCongestion(segments: JSONArray): String = buildString {
        for (i in 0 until minOf(segments.length(), 3)) {
            val s = segments.optJSONObject(i) ?: continue
            append("\n  - ${s.optString("segmentId", "구간$i")} ${s.optString("level", "")}")
        }
    }

    fun unbind() {
        unsubscribe?.invoke()
        unsubscribe = null
    }
}
