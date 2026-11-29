package com.chodang.staff

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * 홈 화면 공기밥 잔량 위젯.
 * 저장된 포스기 주소(또는 와이파이 서브넷 검색)로 `/api/soup`을 읽어 위젯 UI와 밥솥 그림을 갱신한다.
 */
class RiceWidgetProvider : AppWidgetProvider() {

    companion object {
        const val ACTION_RICE_REFRESH = "com.chodang.staff.ACTION_RICE_REFRESH"

        fun refreshAll(ctx: Context) {
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, RiceWidgetProvider::class.java))
            if (ids.isNotEmpty()) {
                ctx.sendBroadcast(Intent(ctx, RiceWidgetProvider::class.java).apply {
                    action = AppWidgetManager.ACTION_APPWIDGET_UPDATE
                    putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
                })
            }
        }
    }

    private data class PotDraw(val pct: Int, val cookingMin: Int? = null)

    private data class RiceState(
        val ready: Boolean,
        val started: Boolean,
        val remain: Int,
        val potsNow: Double,
        val low: Boolean,
        val say: String,
        val pots: List<PotDraw>
    )

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        if (ids.isEmpty()) return
        refreshAsync(ctx, mgr, ids)
    }

    override fun onAppWidgetOptionsChanged(ctx: Context, mgr: AppWidgetManager, id: Int, newOptions: Bundle) {
        refreshAsync(ctx, mgr, intArrayOf(id))
    }

    override fun onReceive(ctx: Context, intent: Intent) {
        super.onReceive(ctx, intent)
        if (intent.action == ACTION_RICE_REFRESH) {
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, RiceWidgetProvider::class.java))
            if (ids.isEmpty()) return
            for (id in ids) {
                val loading = RemoteViews(ctx.packageName, R.layout.widget_rice).apply {
                    setTextViewText(R.id.widget_sub, "확인 중...")
                }
                bindActions(ctx, loading)
                mgr.partiallyUpdateAppWidget(id, loading)
            }
            refreshAsync(ctx, mgr, ids)
        }
    }

    private fun refreshAsync(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        val pending = goAsync()
        thread(isDaemon = true) {
            try {
                runCatching {
                    val state = loadRiceState(ctx)
                    for (id in ids) {
                        val opts = mgr.getAppWidgetOptions(id)
                        val minW = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 250)
                        val views = buildViews(ctx, state, compact = minW < 180)
                        mgr.updateAppWidget(id, views)
                    }
                }
            } finally {
                runCatching { pending.finish() }
            }
        }
    }

    private fun loadRiceState(ctx: Context): RiceState? {
        val prefs = Prefs(ctx)
        val candidates = linkedSetOf<String>()
        if (prefs.activeBase.isNotEmpty()) candidates += prefs.activeBase
        val prefix = wifiPrefix(ctx)
        if (prefix != null && prefs.host.startsWith("$prefix.")) candidates += "http://${prefs.host}:${AlertService.PORT}"
        if (prefs.extHost.isNotBlank() && prefs.extPort > 0) candidates += "http://${prefs.extHost.trim()}:${prefs.extPort}"

        var raw: String? = null
        for (base in candidates) {
            raw = fetchSoupBase(base)
            if (raw != null) break
        }
        raw ?: return null
        val items = runCatching { JSONObject(raw).optJSONArray("items") }.getOrNull() ?: return null
        val rice = (0 until items.length())
            .map { items.getJSONObject(it) }
            .firstOrNull { it.optString("kind") == "rice" } ?: return null

        val pots = mutableListOf<PotDraw>()
        val potsArr = rice.optJSONArray("pots")
        if (potsArr != null) {
            for (i in 0 until potsArr.length()) {
                pots += PotDraw(pct = potsArr.optInt(i, 0))
            }
        }
        val cookArr = rice.optJSONArray("cooking")
        if (cookArr != null) {
            for (i in 0 until cookArr.length()) {
                pots += PotDraw(pct = 0, cookingMin = cookArr.optInt(i, 0))
            }
        }

        return RiceState(
            ready = rice.optBoolean("ready", false),
            started = rice.optBoolean("started", false),
            remain = rice.optInt("remain", 0),
            potsNow = rice.optDouble("potsNow", 0.0),
            low = rice.optBoolean("low", false),
            say = rice.optString("say", ""),
            pots = pots
        )
    }

    private fun fetchSoupBase(base: String, timeoutMs: Int = 2500): String? = runCatching {
        (URL("$base/api/soup").openConnection() as HttpURLConnection).run {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            try {
                if (responseCode != 200) return@runCatching null
                val txt = inputStream.bufferedReader().readText()
                if (runCatching { JSONObject(txt).has("items") }.getOrDefault(false)) txt else null
            } finally {
                disconnect()
            }
        }
    }.getOrNull()

    private fun wifiPrefix(ctx: Context): String? {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return null
        val n = cm.activeNetwork ?: return null
        val caps = cm.getNetworkCapabilities(n) ?: return null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null
        return cm.getLinkProperties(n)?.linkAddresses?.map { it.address }
            ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress?.substringBeforeLast('.')
    }

    private fun buildViews(ctx: Context, state: RiceState?, compact: Boolean): RemoteViews {
        val views = RemoteViews(ctx.packageName, R.layout.widget_rice)
        bindActions(ctx, views)

        if (state == null) {
            views.setInt(R.id.widget_root, "setBackgroundResource", R.drawable.widget_bg_offline)
            views.setTextColor(R.id.widget_title, Color.parseColor("#6B7280"))
            views.setViewVisibility(R.id.widget_badge, View.GONE)
            views.setTextViewText(R.id.widget_remain, "연결 안 됨")
            views.setTextViewTextSize(R.id.widget_remain, TypedValue.COMPLEX_UNIT_SP, 17f)
            views.setTextColor(R.id.widget_remain, Color.parseColor("#6B7280"))
            views.setTextViewText(R.id.widget_sub, if (compact) "연결 확인" else "와이파이·LTE 확인 · ↻ 새로고침")
            views.setTextColor(R.id.widget_sub, Color.parseColor("#6B7280"))
            views.setViewVisibility(R.id.widget_pots_img, View.GONE)
            return views
        }

        if (!state.ready) {
            views.setInt(R.id.widget_root, "setBackgroundResource", R.drawable.widget_bg_warn)
            views.setTextColor(R.id.widget_title, Color.parseColor("#6B7280"))
            views.setViewVisibility(R.id.widget_badge, View.GONE)
            views.setTextViewText(R.id.widget_remain, "설정 필요")
            views.setTextViewTextSize(R.id.widget_remain, TypedValue.COMPLEX_UNIT_SP, 18f)
            views.setTextColor(R.id.widget_remain, Color.parseColor("#B45309"))
            views.setTextViewText(R.id.widget_sub, "앱에서 설정을 확인해 주세요")
            views.setTextColor(R.id.widget_sub, Color.parseColor("#6B7280"))
            views.setViewVisibility(R.id.widget_pots_img, View.GONE)
            return views
        }

        if (!state.started) {
            views.setInt(R.id.widget_root, "setBackgroundResource", R.drawable.widget_bg_warn)
            views.setTextColor(R.id.widget_title, Color.parseColor("#6B7280"))
            views.setViewVisibility(R.id.widget_badge, View.GONE)
            views.setTextViewText(R.id.widget_remain, "시작 전")
            views.setTextViewTextSize(R.id.widget_remain, TypedValue.COMPLEX_UNIT_SP, 18f)
            views.setTextColor(R.id.widget_remain, Color.parseColor("#B45309"))
            views.setTextViewText(R.id.widget_sub, if (compact) "앱에서 솥 수 맞춤" else "앱에서 솥 수를 맞춰 주세요")
            views.setTextColor(R.id.widget_sub, Color.parseColor("#6B7280"))
            views.setViewVisibility(R.id.widget_pots_img, View.GONE)
            return views
        }

        val timeStr = SimpleDateFormat("HH:mm", Locale.KOREA).format(Date())
        val firstCook = state.pots.firstOrNull { it.cookingMin != null }?.cookingMin

        if (state.low) {
            views.setInt(R.id.widget_root, "setBackgroundResource", R.drawable.widget_bg_low)
            views.setTextColor(R.id.widget_title, Color.parseColor("#DC2626"))
            views.setViewVisibility(R.id.widget_badge, View.VISIBLE)
            views.setTextViewText(R.id.widget_badge, if (compact) " · 지으세요" else " · 밥 지으세요")
            views.setTextColor(R.id.widget_badge, Color.parseColor("#DC2626"))
            views.setTextViewText(R.id.widget_remain, "약 ${state.remain}공기")
            views.setTextViewTextSize(R.id.widget_remain, TypedValue.COMPLEX_UNIT_SP, 22f)
            views.setTextColor(R.id.widget_remain, Color.parseColor("#DC2626"))
            val sub = if (firstCook != null) {
                "짓는 중 ${firstCook}분 · $timeStr"
            } else {
                "${"%.1f".format(Locale.US, state.potsNow)}솥 · $timeStr"
            }
            views.setTextViewText(R.id.widget_sub, sub)
            views.setTextColor(R.id.widget_sub, Color.parseColor("#991B1B"))
        } else {
            views.setInt(R.id.widget_root, "setBackgroundResource", R.drawable.widget_bg_normal)
            views.setTextColor(R.id.widget_title, Color.parseColor("#6B7280"))
            if (firstCook != null) {
                views.setViewVisibility(R.id.widget_badge, View.VISIBLE)
                views.setTextViewText(R.id.widget_badge, if (compact) " · ${firstCook}분" else " · 짓는 중 ${firstCook}분")
                views.setTextColor(R.id.widget_badge, Color.parseColor("#B45309"))
            } else {
                views.setViewVisibility(R.id.widget_badge, View.GONE)
            }
            views.setTextViewText(R.id.widget_remain, "약 ${state.remain}공기")
            views.setTextViewTextSize(R.id.widget_remain, TypedValue.COMPLEX_UNIT_SP, 22f)
            views.setTextColor(R.id.widget_remain, Color.parseColor("#111827"))
            views.setTextViewText(R.id.widget_sub, "${"%.1f".format(Locale.US, state.potsNow)}솥 · $timeStr")
            views.setTextColor(R.id.widget_sub, Color.parseColor("#6B7280"))
        }

        val shownPots = state.pots.take(3)
        if (!compact && shownPots.isNotEmpty()) {
            views.setImageViewBitmap(R.id.widget_pots_img, renderPotsBitmap(ctx, shownPots))
            views.setViewVisibility(R.id.widget_pots_img, View.VISIBLE)
        } else {
            views.setViewVisibility(R.id.widget_pots_img, View.GONE)
        }

        return views
    }

    private fun bindActions(ctx: Context, views: RemoteViews) {
        val openIntent = Intent(ctx, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            ctx, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        views.setOnClickPendingIntent(R.id.widget_root, openPending)

        val refreshIntent = Intent(ctx, RiceWidgetProvider::class.java).apply {
            action = ACTION_RICE_REFRESH
        }
        val refreshPending = PendingIntent.getBroadcast(
            ctx, 1, refreshIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        views.setOnClickPendingIntent(R.id.widget_refresh_btn, refreshPending)
    }

    /** VesselView.pot() 스타일에 맞춘 위젯용 밥솥 비트맵 생성 (최대 3개, 높이 44dp) */
    private fun renderPotsBitmap(ctx: Context, pots: List<PotDraw>): Bitmap {
        val d = ctx.resources.displayMetrics.density
        val hPx = (44 * d).toInt().coerceAtLeast(1)
        val topPad = 6 * d
        val potH = hPx - topPad - 2 * d
        val potW = 38 * d
        val gap = 6 * d
        val totalW = (pots.size * potW + (pots.size - 1) * gap + 4 * d).toInt().coerceAtLeast(1)

        val bmp = Bitmap.createBitmap(totalW, hPx, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)

        val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2 * d }
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }
        val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
            style = Paint.Style.STROKE
            strokeWidth = 3 * d
            color = Color.WHITE
            strokeJoin = Paint.Join.ROUND
        }
        val dash = DashPathEffect(floatArrayOf(4 * d, 3 * d), 0f)

        var x = 2 * d
        for (p in pots) {
            val cook = p.cookingMin != null
            val body = RectF(x + 2 * d, topPad + 3 * d, x + potW - 2 * d, topPad + potH)
            val ratio = p.pct.coerceIn(0, 100) / 100f
            if (!cook && ratio > 0f) {
                val fy = body.bottom - (body.height() - 3 * d) * ratio
                c.save()
                c.clipRect(body.left, fy, body.right, body.bottom)
                fill.color = Color.parseColor("#F3EBD3")
                c.drawRoundRect(body, 8 * d, 8 * d, fill)
                c.restore()
            }
            stroke.color = Color.parseColor(if (cook) "#9CA3AF" else "#C9B98A")
            stroke.pathEffect = if (cook) dash else null
            c.drawRoundRect(body, 8 * d, 8 * d, stroke)

            val lid = RectF(x, topPad - 1 * d, x + potW, topPad + 3 * d)
            val knob = RectF(x + potW / 2 - 6 * d, topPad - 5 * d, x + potW / 2 + 6 * d, topPad - 1 * d)
            if (cook) {
                c.drawRoundRect(lid, 2 * d, 2 * d, stroke)
                c.drawRoundRect(knob, 2 * d, 2 * d, stroke)
            } else {
                fill.color = Color.parseColor("#C9B98A")
                c.drawRoundRect(lid, 2 * d, 2 * d, fill)
                c.drawRoundRect(knob, 2 * d, 2 * d, fill)
            }
            stroke.pathEffect = null

            val label = when {
                cook -> "${p.cookingMin}분"
                p.pct <= 0 -> "비었음"
                else -> "${p.pct}%"
            }
            val labelSize = if (!cook && p.pct <= 0) 9.5f * d else 11f * d
            val labelColor = when {
                cook -> "#6B7280"
                p.pct <= 0 -> "#9CA3AF"
                else -> "#1F2937"
            }
            text.textSize = labelSize
            halo.textSize = labelSize
            text.color = Color.parseColor(labelColor)
            val cy = topPad + potH / 2 + 5 * d
            c.drawText(label, x + potW / 2, cy, halo)
            c.drawText(label, x + potW / 2, cy, text)

            x += potW + gap
        }
        return bmp
    }
}
