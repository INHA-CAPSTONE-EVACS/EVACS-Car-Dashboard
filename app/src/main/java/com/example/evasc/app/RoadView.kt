package com.example.evasc.app

import android.content.Context
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.example.evasc.R

/**
 * 양보 알림의 도로 뷰. 내 차는 가운데 차선, 양쪽 점선 차선.
 * 서버가 주는 approachDirection·recommendedAction만으로 그린다 — 차선 번호·거리·다른 차량은 그리지 않는다.
 *
 * 좌표는 Figma 프레임 단위(Wide 760 폭, Narrow 300 폭)이고 실제 폭에 비례해 확대·축소한다.
 *
 * 움직임(시스템 애니메이션이 꺼져 있으면 차선·경광등은 멈추고 긴급차량 위치만 갱신한다):
 * - 차선 점선이 GPS 속도에 비례해 아래로 흘러 내 차가 달리는 것처럼 보인다.
 * - 긴급차량은 서버 etaSeconds를 받은 시점부터 줄어드는 남은 시간에 맞춰 내 차 쪽으로 다가온다.
 * - 긴급차량 경광등이 빨강/파랑으로 번갈아 깜빡인다.
 */
class RoadView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val wide = resources.getBoolean(R.bool.is_wide)
    private val g = if (wide) WIDE else NARROW

    private var direction: String? = null
    private var action: String? = null
    private var etaSeconds: Int? = null
    private var etaBaseMs = 0L
    private var speedMps = 0.0
    private var laneOffset = 0f
    private var lastFrameMs = 0L

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val lanePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = Color.argb(82, 255, 255, 255) // white 32%
    }
    private val targetFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(20, 255, 255, 255) }
    private val targetStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        color = Color.argb(230, 255, 255, 255)
        pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val clip = Path()
    private val arrowUp = ContextCompat.getDrawable(context, R.drawable.ic_road_arrow_up)!!
    private val arrowRight = ContextCompat.getDrawable(context, R.drawable.ic_road_arrow_right)!!

    fun setScene(direction: String?, action: String?) {
        if (direction == this.direction && action == this.action) return
        this.direction = direction
        this.action = action
        invalidate()
    }

    /** etaSeconds는 baseMs 시점의 남은 시간. 이후 경과 시간만큼 줄여서 긴급차량 위치를 정한다. */
    fun setApproach(etaSeconds: Int?, baseMs: Long) {
        if (etaSeconds == this.etaSeconds && baseMs == etaBaseMs) return
        this.etaSeconds = etaSeconds
        etaBaseMs = baseMs
        invalidate()
    }

    /** null이면(GPS 없음) 멈춘 것으로 본다. */
    fun setSpeed(mps: Double?) {
        speedMps = mps?.coerceAtLeast(0.0) ?: 0.0
    }

    override fun onDraw(canvas: Canvas) {
        val now = System.currentTimeMillis()
        val animate = ValueAnimator.areAnimatorsEnabled()
        val dt = if (lastFrameMs == 0L) 0L else (now - lastFrameMs).coerceIn(0L, 100L)
        lastFrameMs = now
        if (animate) {
            val pxPerSec = (speedMps * LANE_PX_PER_MPS).coerceAtMost(LANE_MAX_PX_PER_SEC)
            laneOffset = (laneOffset + (pxPerSec * dt / 1000f).toFloat()) % DASH_PERIOD
        }

        val s = width / g.width
        val save = canvas.save()
        canvas.scale(s, s)
        val h = height / s

        clip.reset()
        clip.addRoundRect(0f, 0f, g.width, h, 28f, 28f, Path.Direction.CW)
        canvas.clipPath(clip)
        canvas.drawColor(ROAD)

        // 위상을 줄이면 점선이 아래로 흐른다.
        lanePaint.pathEffect = DashPathEffect(floatArrayOf(DASH, DASH), DASH / 2 - laneOffset + DASH_PERIOD)
        g.laneCenters.forEach { x -> canvas.drawLine(x, 0f, x, h, lanePaint) }

        val crossing = action == "CLEAR_INTERSECTION_FIRST"
        val myY = if (crossing) g.myYCrossing else g.myY

        if (crossing) {
            fill.color = INTERSECTION
            canvas.drawRect(0f, g.crossingTop, g.width, g.crossingTop + g.crossingHeight, fill)
            text.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            text.textSize = g.crossingLabelSize
            text.color = Color.argb(179, 255, 255, 255)
            canvas.drawText("교차로", g.crossingLabelX, g.crossingLabelY - text.fontMetrics.ascent, text)
            drawTarget(canvas, g.myX, g.targetYCrossing)
            arrowUp.setBounds(
                (g.myX + g.carW / 2 - 23.5f).toInt(), (g.arrowUpY - 3.5f).toInt(),
                (g.myX + g.carW / 2 + 23.5f).toInt(), (g.arrowUpY - 3.5f + 63f).toInt(),
            )
            arrowUp.draw(canvas)
        } else if (action == "MOVE_RIGHT_WHEN_SAFE") {
            drawTarget(canvas, g.rightX, myY)
            // 내 차 오른쪽 끝과 우측 차선 사이 가운데, 차 높이 중앙
            val cx = (g.myX + g.carW + g.rightX) / 2
            val cy = myY + g.carH / 2
            arrowRight.setBounds((cx - 22.5f).toInt(), (cy - 23.5f).toInt(), (cx + 22.5f).toInt(), (cy + 23.5f).toInt())
            arrowRight.draw(canvas)
        }

        // 남은 시간 APPROACH_SEC초 이상이면 출발 위치, 0초면 도착 위치. ETA가 없으면 출발 위치에 둔다.
        val remaining = etaSeconds?.let { it - (now - etaBaseMs) / 1000f }
        val t = remaining?.let { 1f - (it / APPROACH_SEC).coerceIn(0f, 1f) } ?: 0f
        val behindY = myY + g.carH + g.stopGap
        fun lerp(a: Float, b: Float) = a + (b - a) * t

        // 서버가 준 접근 방향에만 긴급차량을 그린다. 모르는 값이면 그리지 않는다.
        val ev = when (direction) {
            "REAR" -> g.myX to lerp(g.rearY, behindY)
            "REAR_LEFT" -> g.leftX to lerp(g.rearDiagonalY, behindY)
            "REAR_RIGHT" -> g.rightX to lerp(g.rearDiagonalY, behindY)
            "LEFT" -> g.leftX to lerp(g.rearY, myY)
            "RIGHT" -> g.rightX to lerp(g.rearY, myY)
            else -> null
        }
        val flash = !animate || (now / FLASH_MS) % 2 == 0L
        ev?.let { (x, y) -> drawCar(canvas, x, y, emergency = true, redOn = flash, blueOn = !animate || !flash) }
        drawCar(canvas, g.myX, myY, emergency = false)
        ev?.let { (x, y) -> drawLabel(canvas, x, y, "긴급차량", EV_BODY, Color.WHITE) }
        drawLabel(canvas, g.myX, myY, "내 차", Color.WHITE, TEXT_PRIMARY)

        canvas.restoreToCount(save)

        if (animate) postInvalidateOnAnimation() else lastFrameMs = 0L
    }

    override fun onDetachedFromWindow() {
        lastFrameMs = 0L
        super.onDetachedFromWindow()
    }

    private fun drawTarget(canvas: Canvas, x: Float, y: Float) {
        rect.set(x + 2f, y + 2f, x + g.carW - 2f, y + g.carH - 2f)
        canvas.drawRoundRect(rect, g.targetRadius, g.targetRadius, targetFill)
        canvas.drawRoundRect(rect, g.targetRadius, g.targetRadius, targetStroke)
    }

    private fun drawLabel(canvas: Canvas, carX: Float, carY: Float, label: String, bg: Int, fg: Int) {
        text.typeface = Typeface.DEFAULT_BOLD
        text.textSize = g.labelSize
        text.color = fg
        val fm = text.fontMetrics
        val w = text.measureText(label) + g.labelPadH * 2
        val h = (fm.descent - fm.ascent) + g.labelPadV * 2
        val left = carX + g.carW / 2 - w / 2
        val top = carY + g.labelOffset
        fill.color = bg
        rect.set(left, top, left + w, top + h)
        canvas.drawRoundRect(rect, h / 2, h / 2, fill)
        canvas.drawText(label, left + g.labelPadH, top + g.labelPadV - fm.ascent, text)
    }

    /** Figma Wide 차량(100×180) 기준 좌표를 Narrow에서는 0.64배로 그린다. */
    private fun drawCar(canvas: Canvas, x: Float, y: Float, emergency: Boolean, redOn: Boolean = true, blueOn: Boolean = true) {
        val save = canvas.save()
        canvas.translate(x, y)
        canvas.scale(g.carScale, g.carScale)

        val mirror = if (emergency) 0xFF991A1A.toInt() else 0xFFD1D4DB.toInt()
        part(canvas, -7f, 48.6f, 12f, 10.8f, 3f, mirror)
        part(canvas, 95f, 48.6f, 12f, 10.8f, 3f, mirror)

        if (emergency) {
            fill.setShadowLayer(28f, 0f, 6f, Color.argb(115, 229, 41, 41))
            part(canvas, 0f, 0f, 100f, 180f, 36f, EV_BODY)
            fill.clearShadowLayer()
            // 흰 띠는 차체 둥근 모서리 안쪽만 칠한다.
            val inner = canvas.save()
            clip.reset()
            clip.addRoundRect(0f, 0f, 100f, 180f, 36f, 36f, Path.Direction.CW)
            canvas.clipPath(clip)
            part(canvas, 0f, 126f, 100f, 18f, 0f, Color.argb(242, 255, 255, 255))
            canvas.restoreToCount(inner)
            part(canvas, 13f, 30.6f, 74f, 30.6f, 20f, 0xFF241A24.toInt())
            part(canvas, 17f, 64.8f, 66f, 54f, 14f, 0xFFC71A1A.toInt())
            // 꺼진 쪽은 빛 번짐 없이 어둡게 그린다.
            if (redOn) fill.setShadowLayer(22f, 0f, 6f, Color.argb(230, 255, 89, 89))
            part(canvas, 10f, 77.4f, 40f, 19.8f, 5f, if (redOn) 0xFFFF5959.toInt() else 0xFF7A2A2A.toInt())
            fill.clearShadowLayer()
            if (blueOn) fill.setShadowLayer(22f, 0f, 6f, Color.argb(230, 51, 128, 255))
            part(canvas, 50f, 77.4f, 40f, 19.8f, 5f, if (blueOn) 0xFF5999FF.toInt() else 0xFF2A3D7A.toInt())
            fill.clearShadowLayer()
            part(canvas, 10f, 2.7f, 22f, 6.3f, 2f, Color.WHITE)
            part(canvas, 68f, 2.7f, 22f, 6.3f, 2f, Color.WHITE)
            part(canvas, 10f, 171f, 22f, 5.4f, 2f, 0xFFFFCCCC.toInt())
            part(canvas, 68f, 171f, 22f, 5.4f, 2f, 0xFFFFCCCC.toInt())
        } else {
            fill.setShadowLayer(16f, 0f, 6f, Color.argb(89, 0, 0, 0))
            part(canvas, 0f, 0f, 100f, 180f, 36f, 0xFFF7F7FA.toInt())
            fill.clearShadowLayer()
            part(canvas, 12f, 10.8f, 76f, 18f, 9f, 0xFFE8EBF0.toInt())
            part(canvas, 13f, 36f, 74f, 34.2f, 20f, 0xFF292E3D.toInt())
            part(canvas, 17f, 73.8f, 66f, 36f, 14f, 0xFFE0E3EB.toInt())
            part(canvas, 15f, 113.4f, 70f, 21.6f, 10.8f, 0xFF292E3D.toInt())
            part(canvas, 10f, 2.7f, 22f, 6.3f, 2f, 0xFFFFF5C7.toInt())
            part(canvas, 68f, 2.7f, 22f, 6.3f, 2f, 0xFFFFF5C7.toInt())
            part(canvas, 10f, 171f, 22f, 5.4f, 2f, 0xFFE54040.toInt())
            part(canvas, 68f, 171f, 22f, 5.4f, 2f, 0xFFE54040.toInt())
        }
        canvas.restoreToCount(save)
    }

    private fun part(canvas: Canvas, l: Float, t: Float, w: Float, h: Float, r: Float, color: Int) {
        fill.color = color
        rect.set(l, t, l + w, t + h)
        canvas.drawRoundRect(rect, r, r, fill)
    }

    /** Figma 프레임 단위 좌표. */
    private class Geometry(
        val width: Float,
        val laneCenters: List<Float>,
        val carScale: Float,
        val myX: Float,
        val leftX: Float,
        val rightX: Float,
        val myY: Float,
        val myYCrossing: Float,
        val rearY: Float,
        val rearDiagonalY: Float,
        val crossingTop: Float,
        val crossingHeight: Float,
        val crossingLabelX: Float,
        val crossingLabelY: Float,
        val crossingLabelSize: Float,
        val targetYCrossing: Float,
        val targetRadius: Float,
        val arrowUpY: Float,
        val labelOffset: Float,
        val labelSize: Float,
        val labelPadH: Float,
        val labelPadV: Float,
    ) {
        val carW = 100f * carScale
        val carH = 180f * carScale
        /** ETA 0초일 때 긴급차량이 내 차 뒤에 멈추는 간격(Figma 5·5 프레임 기준 70). */
        val stopGap = 70f * carScale
    }

    private companion object {
        const val ROAD = 0xFF26262E.toInt()
        const val INTERSECTION = 0xFF41434F.toInt()
        const val EV_BODY = 0xFFE52929.toInt()
        const val TEXT_PRIMARY = 0xFF1C1B19.toInt()

        const val DASH = 27.45f
        const val DASH_PERIOD = DASH * 2
        /** Figma 1·5 프레임(15초)이 출발 위치. */
        const val APPROACH_SEC = 15f
        const val LANE_PX_PER_MPS = 12.0
        const val LANE_MAX_PX_PER_SEC = 400.0
        const val FLASH_MS = 350L

        val WIDE = Geometry(
            width = 760f, laneCenters = listOf(295f, 465f), carScale = 1f,
            myX = 330f, leftX = 170f, rightX = 500f,
            myY = 371.16f, myYCrossing = 480.96f, rearY = 856f, rearDiagonalY = 856f,
            crossingTop = 492.96f, crossingHeight = 156f,
            crossingLabelX = 40f, crossingLabelY = 604.96f, crossingLabelSize = 28f,
            targetYCrossing = 212.96f, targetRadius = 30f, arrowUpY = 408.96f,
            labelOffset = 192f, labelSize = 28f, labelPadH = 16.8f, labelPadV = 7f,
        )
        val NARROW = Geometry(
            width = 300f, laneCenters = listOf(95.6f, 204.4f), carScale = 0.64f,
            myX = 118f, leftX = 15.6f, rightX = 220.4f,
            myY = 420.46f, myYCrossing = 545.64f, rearY = 853.85f, rearDiagonalY = 767.17f,
            crossingTop = 558.14f, crossingHeight = 90f,
            crossingLabelX = 16f, crossingLabelY = 634.11f, crossingLabelSize = 26f,
            targetYCrossing = 161.57f, targetRadius = 19f, arrowUpY = 383.35f,
            labelOffset = 127f, labelSize = 26f, labelPadH = 13.2f, labelPadV = 5.5f,
        )
    }
}
