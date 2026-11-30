package com.chodang.staff

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View

/**
 * 국 바트(스테인리스 통, 1/4·1/2)와 밥솥을 상용 그래픽 수준으로 그립니다.
 * - 부드러운 2단 그라데이션 채움, 유리/스테인리스 하이라이트 림, 정밀 눈금
 * - 현재 사용 중인 용기 강조(에메랄드 도트 + 볼드 라벨)
 * - 최대 8개 솥에서도 겹침 없이 동적 폭·폰트 스케일링
 */
class VesselView(ctx: Context) : View(ctx) {

    /** type: "1/4", "1/2", "pot", "cook" / color: "hwangtae", "miyeok", "rice" */
    data class Item(
        val type: String,
        val pct: Int,
        val label: String,
        val now: Boolean,
        val color: String,
        val note: String = "",
        val idx: Int = -1
    )

    var items: List<Item> = emptyList()
        set(v) {
            field = v
            requestLayout()
            invalidate()
        }

    /** 그림을 길게 누르면 (idx >= 0인 것만) */
    var onLongPressItem: ((Item) -> Unit)? = null

    /** 크게 한 개만 그릴 때 (% 보정 바텀시트) */
    var big = false

    private val hits = mutableListOf<Pair<ClosedFloatingPointRange<Float>, Item>>()
    private var downX = 0f

    init {
        setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_DOWN) downX = e.x
            false
        }
        setOnLongClickListener {
            val hit = hits.firstOrNull { downX in it.first && it.second.idx >= 0 }?.second
            if (hit != null && onLongPressItem != null) {
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                onLongPressItem?.invoke(hit)
                true
            } else false
        }
    }

    private val d = resources.displayMetrics.density
    private val vesselH get() = (if (big) 122 else 68) * d
    private val rimH = 10 * d
    private val labelH = 24 * d

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 11.5f * d
    }
    private val chevronPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 1.8f * d
        color = Color.parseColor("#CBD5E1")
    }

    private fun units(t: String) = when (t) {
        "1/4" -> 1.0f
        "1/2" -> 1.48f
        else -> 1.18f
    }

    override fun onMeasure(w: Int, h: Int) {
        val hTotal = (rimH + vesselH + (if (big) 8 * d else labelH) + 6 * d).toInt()
        setMeasuredDimension(MeasureSpec.getSize(w), hTotal)
    }

    override fun onDraw(c: Canvas) {
        if (items.isEmpty()) return
        val n = items.size
        val dense = n >= 6
        val compact = n >= 5
        val gap = when {
            n >= 7 -> 6f * d
            n == 6 -> 8f * d
            n == 5 -> 11f * d
            else -> 18f * d
        }
        val padH = (if (dense) 2f else 4f) * d
        val totalUnits = items.sumOf { units(it.type).toDouble() }.toFloat()
        val availW = (width - gap * (n - 1) - padH * 2).coerceAtLeast(32 * d)
        val maxUnit = (if (big) 120f else 76f) * d
        val unit = minOf(availW / totalUnits, maxUnit).coerceAtLeast(14f * d)

        val contentW = unit * totalUnits + gap * (n - 1)
        var x = if (big) (width - contentW) / 2f else padH
        hits.clear()
        val top = rimH

        items.forEachIndexed { i, it ->
            val w = unit * units(it.type)
            hits += (x - gap / 2f)..(x + w + gap / 2f) to it

            if (it.type == "pot" || it.type == "cook") {
                drawPot(c, x, top, w, it, compact, dense)
            } else {
                drawVat(c, x, top, w, it, compact)
            }

            if (!big && it.label.isNotEmpty()) {
                val lblSize = when {
                    w < 34 * d -> 9f * d
                    compact -> 10f * d
                    else -> 11.5f * d
                }
                labelPaint.textSize = lblSize
                labelPaint.color = if (it.now) Color.parseColor("#0F172A") else Color.parseColor("#64748B")
                labelPaint.typeface = if (it.now) Typeface.DEFAULT_BOLD else Typeface.DEFAULT

                val cx = x + w / 2f
                val ly = top + vesselH + 17f * d
                if (it.now && w >= 42 * d) {
                    val tw = labelPaint.measureText(it.label)
                    val dotR = 2.6f * d
                    val startX = cx - (tw + dotR * 2 + 4 * d) / 2f
                    fill.shader = null
                    fill.color = Color.parseColor("#10B981")
                    c.drawCircle(startX + dotR, ly - lblSize * 0.34f, dotR, fill)
                    val tx = (startX + dotR * 2 + 4 * d + tw / 2f).coerceIn(tw / 2f + 1, width - tw / 2f - 1)
                    c.drawText(it.label, tx, ly, labelPaint)
                } else {
                    val half = labelPaint.measureText(it.label) / 2f
                    val tx = cx.coerceIn(half + 1, width - half - 1)
                    c.drawText(it.label, tx, ly, labelPaint)
                }
            }

            x += w
            if (i < n - 1) {
                if (gap >= 10 * d) {
                    val mx = x + gap / 2f
                    val my = top + vesselH / 2f
                    val ch = 3.6f * d
                    val p = Path().apply {
                        moveTo(mx - ch * 0.55f, my - ch)
                        lineTo(mx + ch * 0.55f, my)
                        lineTo(mx - ch * 0.55f, my + ch)
                    }
                    c.drawPath(p, chevronPaint)
                }
                x += gap
            }
        }
    }

    private fun liquidColors(color: String): Triple<Int, Int, Int> = when (color) {
        "miyeok" -> Triple(Color.parseColor("#8FA763"), Color.parseColor("#5C7338"), Color.parseColor("#475C29"))
        "rice" -> Triple(Color.parseColor("#F4DC9C"), Color.parseColor("#CFA252"), Color.parseColor("#A8792A"))
        else -> Triple(Color.parseColor("#EBC061"), Color.parseColor("#BA7C1E"), Color.parseColor("#8E5A0E"))
    }

    private fun drawValueBadge(c: Canvas, text: String, cx: Float, cy: Float, maxW: Float, sizePx: Float, textColor: Int, bgColor: Int) {
        textPaint.textSize = sizePx
        textPaint.color = textColor
        var sz = sizePx
        while (textPaint.measureText(text) > maxW - 8 * d && sz > 8.5f * d) {
            sz -= 0.8f * d
            textPaint.textSize = sz
        }
        val tw = textPaint.measureText(text)
        val padX = (if (maxW < 40 * d) 3.5f else 6f) * d
        val padY = (if (maxW < 40 * d) 2f else 3f) * d
        val fm = textPaint.fontMetrics
        val th = fm.descent - fm.ascent
        val pill = RectF(
            cx - tw / 2f - padX,
            cy - th / 2f - padY,
            cx + tw / 2f + padX,
            cy + th / 2f + padY
        )
        pillPaint.color = bgColor
        c.drawRoundRect(pill, 999f, 999f, pillPaint)
        val baseline = cy - (fm.ascent + fm.descent) / 2f
        c.drawText(text, cx, baseline, textPaint)
    }

    /** 스테인리스 국 바트: 메탈릭 그라데이션 벽면 + 2단 액체 그라데이션 + 정밀 눈금 + 유리/메탈 림 */
    private fun drawVat(c: Canvas, x: Float, y: Float, w: Float, it: Item, compact: Boolean) {
        val ins = w * 0.08f
        val r = (if (big) 14f else 10f) * d
        val by = y + vesselH
        val body = Path().apply {
            moveTo(x, y)
            lineTo(x + w, y)
            lineTo(x + w - ins, by - r)
            quadTo(x + w - ins, by, x + w - ins - r, by)
            lineTo(x + ins + r, by)
            quadTo(x + ins, by, x + ins, by - r)
            close()
        }

        // 스테인리스 내부 배경 그라데이션
        fill.alpha = 255
        fill.shader = LinearGradient(x, y, x + w, by, Color.parseColor("#F8FAFC"), Color.parseColor("#E9EEF4"), Shader.TileMode.CLAMP)
        c.drawPath(body, fill)

        // 액체 채움
        val p = it.pct.coerceIn(0, 100) / 100f
        if (p > 0f) {
            val (topC, botC, surfC) = liquidColors(it.color)
            val fy = by - (vesselH - 4 * d) * p
            c.save()
            c.clipPath(body)
            fill.alpha = 255
            fill.shader = LinearGradient(x, fy, x, by, topC, botC, Shader.TileMode.CLAMP)
            c.drawRect(x - 2, fy, x + w + 2, by + 2, fill)
            // 수면 하이라이트 라인
            fill.shader = null
            fill.color = surfC
            c.drawRect(x - 2, fy, x + w + 2, fy + (if (big) 4f else 2.5f) * d, fill)
            // 좌측 유리/스테인리스 반사광 하이라이트
            fill.color = Color.parseColor("#28FFFFFF")
            c.drawRect(x + ins + 4 * d, y + 3 * d, x + ins + (if (big) 14f else 8f) * d, by - 4 * d, fill)
            fill.alpha = 255
            c.restore()
        }

        // 정밀 눈금 (25%, 50%, 75%)
        stroke.pathEffect = null
        stroke.strokeWidth = 1f * d
        stroke.color = Color.parseColor("#6694A3B8")
        for (q in listOf(0.25f, 0.5f, 0.75f)) {
            val ty = by - (vesselH - 4 * d) * q
            val edge = x + w - ins * (1f - (by - ty) / vesselH)
            val tickLen = if (q == 0.5f) 10f * d else 6.5f * d
            c.drawLine(edge - tickLen - 3 * d, ty, edge - 3 * d, ty, stroke)
        }

        // 바트 외곽 테두리
        stroke.strokeWidth = (if (it.now) 2.2f else 1.5f) * d
        stroke.color = if (it.now) Color.parseColor("#0D9488") else Color.parseColor("#94A3B8")
        c.drawPath(body, stroke)

        // 상단 림 베벨
        val rim = RectF(x - 4 * d, y - 4.5f * d, x + w + 4 * d, y + 2.5f * d)
        fill.shader = LinearGradient(
            rim.left, rim.top, rim.left, rim.bottom,
            if (it.now) Color.parseColor("#14B8A6") else Color.parseColor("#CBD5E1"),
            if (it.now) Color.parseColor("#0F766E") else Color.parseColor("#94A3B8"),
            Shader.TileMode.CLAMP
        )
        c.drawRoundRect(rim, 3.5f * d, 3.5f * d, fill)
        fill.shader = null

        val label = if (it.pct <= 0) "비었음" else "${it.pct}%"
        val sz = when {
            big -> 20f * d
            it.pct <= 0 -> 11f * d
            compact -> 11.5f * d
            else -> 13.5f * d
        }
        drawValueBadge(
            c = c,
            text = label,
            cx = x + w / 2f,
            cy = y + vesselH / 2f + 1 * d,
            maxW = w - ins * 2,
            sizePx = sz,
            textColor = if (it.pct <= 0) Color.parseColor("#94A3B8") else Color.parseColor("#0F172A"),
            bgColor = if (it.pct <= 0) Color.parseColor("#CCFFFFFF") else Color.parseColor("#E6FFFFFF")
        )
    }

    /** 밥솥: 둥근 내솥 실루엣 + 크림 밥 그라데이션 + 메탈 뚜껑/손잡이 + 짓는 중 앰버 점선 */
    private fun drawPot(c: Canvas, x: Float, y: Float, w: Float, it: Item, compact: Boolean, dense: Boolean) {
        val cook = it.type == "cook"
        val inset = (if (dense) 1f else 2f) * d
        val body = RectF(x + inset, y + 4 * d, x + w - inset, y + vesselH)
        val corner = (if (big) 20f else if (dense) 9f else 13f) * d

        // 내부 배경
        fill.alpha = 255
        fill.shader = if (cook) {
            null
        } else {
            LinearGradient(body.left, body.top, body.left, body.bottom, Color.parseColor("#F8FAFC"), Color.parseColor("#EEF2F6"), Shader.TileMode.CLAMP)
        }
        if (cook) fill.color = Color.parseColor("#FFFBEB")
        c.drawRoundRect(body, corner, corner, fill)
        fill.shader = null

        // 밥 채움 그라데이션 (선명한 웜 골드-앰버 톤)
        val p = it.pct.coerceIn(0, 100) / 100f
        if (!cook && p > 0f) {
            val fy = body.bottom - (body.height() - 4 * d) * p
            val clipPath = Path().apply { addRoundRect(body, corner, corner, Path.Direction.CW) }
            c.save()
            c.clipPath(clipPath)
            fill.alpha = 255
            fill.shader = LinearGradient(body.left, fy, body.left, body.bottom, Color.parseColor("#F5CF74"), Color.parseColor("#C78A26"), Shader.TileMode.CLAMP)
            c.drawRect(body.left, fy, body.right, body.bottom, fill)
            // 밥 표면 하이라이트
            fill.shader = null
            fill.color = Color.parseColor("#A86F18")
            c.drawRect(body.left, fy, body.right, fy + (if (big) 4f else 2.5f) * d, fill)
            // 미세 반사광
            fill.color = Color.parseColor("#33FFFFFF")
            c.drawRect(body.left + 4 * d, body.top + 4 * d, body.left + (if (big) 14f else 7f) * d, body.bottom - 5 * d, fill)
            fill.alpha = 255
            c.restore()
        }

        // 외곽선
        stroke.strokeWidth = (if (it.now) 2.2f else if (dense) 1.5f else 1.8f) * d
        stroke.color = when {
            cook -> Color.parseColor("#F59E0B")
            it.now -> Color.parseColor("#0D9488")
            else -> Color.parseColor("#C7B485")
        }
        stroke.pathEffect = if (cook) DashPathEffect(floatArrayOf(5 * d, 3.5f * d), 0f) else null
        c.drawRoundRect(body, corner, corner, stroke)

        // 뚜껑 & 손잡이
        val lidOver = (if (dense) 0.5f else 2f) * d
        val lid = RectF(x - lidOver, y - 2.5f * d, x + w + lidOver, y + 4 * d)
        val knobW = minOf(18 * d, w * 0.34f)
        val knob = RectF(x + w / 2f - knobW / 2f, y - 7.5f * d, x + w / 2f + knobW / 2f, y - 2.5f * d)
        if (cook) {
            c.drawRoundRect(lid, 3 * d, 3 * d, stroke)
            c.drawRoundRect(knob, 2.5f * d, 2.5f * d, stroke)
        } else {
            val lidTop = if (it.now) Color.parseColor("#14B8A6") else Color.parseColor("#D4C296")
            val lidBot = if (it.now) Color.parseColor("#0F766E") else Color.parseColor("#B59F6E")
            fill.shader = LinearGradient(lid.left, lid.top, lid.left, lid.bottom, lidTop, lidBot, Shader.TileMode.CLAMP)
            c.drawRoundRect(lid, 3 * d, 3 * d, fill)
            c.drawRoundRect(knob, 2.5f * d, 2.5f * d, fill)
            fill.shader = null
        }
        stroke.pathEffect = null

        val valueStr = when {
            cook -> it.note.ifEmpty { "짓는 중" }
            it.pct <= 0 -> if (dense) "0%" else "비었음"
            else -> "${it.pct}%"
        }
        val baseSz = when {
            big -> 20f * d
            dense -> 10f * d
            compact -> 11f * d
            else -> 13f * d
        }
        drawValueBadge(
            c = c,
            text = valueStr,
            cx = x + w / 2f,
            cy = body.centerY() + 1 * d,
            maxW = body.width() - 2 * d,
            sizePx = baseSz,
            textColor = when {
                cook -> Color.parseColor("#B45309")
                it.pct <= 0 -> Color.parseColor("#94A3B8")
                else -> Color.parseColor("#0F172A")
            },
            bgColor = if (cook) Color.parseColor("#E6FEF3C7") else Color.parseColor("#E6FFFFFF")
        )
    }
}
