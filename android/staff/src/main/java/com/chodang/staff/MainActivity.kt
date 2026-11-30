package com.chodang.staff

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlin.concurrent.thread

/**
 * 주방 알림 앱 메인 화면 (상용 3단 정보 위계).
 * - 상단 앱바: 브랜드 타이틀 + 실시간 연결 상태 필(Wi-Fi/LTE/검색 중/꺼짐) + 벡터 아이콘 액션(소리 확인·알림 토글·설정)
 * - Tier 1: Pill 세그먼트 탭(주방 현황 / 직접 방송), 국·공기밥 히어로 카드, 수량 맞추기/용기 % 보정 바텀시트
 * - Tier 2: 설정 상단(주방 방송 옵션 · 목소리/속도)
 * - Tier 3: 설정 하단 접힘 아코디언(고급 · 연결 및 기기 설정)
 */
class MainActivity : Activity() {

    private lateinit var prefs: Prefs

    // 상단 앱바 & 탭
    private lateinit var mainAppBar: View
    private lateinit var statusPill: UiKit.StatusPill
    private lateinit var salesPill: TextView
    private lateinit var bellBtn: FrameLayout
    private lateinit var tabsWrap: View
    private lateinit var mainTabs: UiKit.SegmentedControl

    // 화면 컨테이너
    private lateinit var kitchenView: View
    private lateinit var recipesView: View
    private lateinit var sayView: View
    private lateinit var settingsView: View

    // 주방 탭 뷰
    private lateinit var noticeCard: LinearLayout
    private lateinit var noticeTextView: TextView
    private var lastNotice = "\u0000"
    private lateinit var todoCard: LinearLayout
    private lateinit var todoFlow: FlowBox
    private lateinit var todoEmptyText: TextView
    private var lastTodos = ""
    private var miyeokEndAt = 0L
    private var miyeokTimerView: TextView? = null
    private lateinit var recipeListBox: LinearLayout
    private var recipesLoaded = false
    private var lastRecipesJson = ""
    private lateinit var emptyCard: LinearLayout
    private lateinit var emptyIcon: ImageView
    private lateinit var emptyTitle: TextView
    private lateinit var emptyDesc: TextView
    private lateinit var emptyActionBox: FrameLayout
    private lateinit var soupBox: LinearLayout

    // 방송 탭 상태
    private val recentBroadcasts = ArrayDeque<String>()
    private lateinit var recentSection: LinearLayout
    private lateinit var recentChipsBox: LinearLayout
    private lateinit var sayInput: EditText

    // 설정 화면 뷰
    private lateinit var setupCard: LinearLayout
    private lateinit var setupNotifBadge: TextView
    private lateinit var setupBatBadge: TextView
    private lateinit var menuSwitch: Switch
    private lateinit var voiceText: TextView
    private lateinit var rateText: TextView

    // 되돌리기 스낵바
    private lateinit var undoBar: LinearLayout
    private lateinit var undoText: TextView
    private var undoKey = ""
    private val hideUndo = Runnable { undoBar.visibility = View.GONE }

    private var tab = 0            // 0 주방 현황, 1 직접 방송
    private var showingSettings = false
    private var lastSoup = ""
    private var ticks = 0
    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            refresh()
            if (ticks++ % 5 == 0) loadSoup()
            handler.postDelayed(this, 1000)
        }
    }

    private fun dp(v: Int) = UiKit.dp(this, v)
    private fun dpF(v: Float) = UiKit.dpF(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Thread.setDefaultUncaughtExceptionHandler { _, e ->
            val trace = android.util.Log.getStackTraceString(e).take(400)
            val base = runCatching { AlertService.baseUrl(Prefs(this)) }.getOrDefault("")
            if (base.isNotEmpty()) {
                runCatching {
                    val q = URLEncoder.encode("CRASH: ${e.javaClass.simpleName}: ${e.message} | $trace", "UTF-8")
                    (URL("$base/api/log?app=staff&msg=$q").openConnection() as HttpURLConnection).run {
                        requestMethod = "POST"; connectTimeout = 1000; readTimeout = 1500
                        responseCode; disconnect()
                    }
                }
            }
        }
        prefs = Prefs(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiColors.BG_CANVAS)
        }

        // ---- 상단 브랜드 앱바 ----
        mainAppBar = buildMainAppBar()
        root.addView(mainAppBar)

        // ---- Pill 세그먼트 탭 ----
        mainTabs = UiKit.SegmentedControl(this, listOf("주방 현황", "레시피", "직접 방송"), initialIndex = 0) { idx ->
            tab = idx
            showTab()
            if (idx == 0) loadSoup()
            if (idx == 1 && !recipesLoaded) loadRecipes()
        }
        tabsWrap = FrameLayout(this).apply {
            setPadding(dp(16), dp(12), dp(16), dp(6))
            addView(mainTabs, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        root.addView(tabsWrap)

        // ---- 본문 컨테이너 ----
        val body = FrameLayout(this)
        kitchenView = buildKitchen()
        recipesView = buildRecipes()
        sayView = buildSay()
        settingsView = buildSettings()
        listOf(kitchenView, recipesView, sayView, settingsView).forEach {
            body.addView(it, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        root.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // ---- 플로팅 되돌리기 스낵바 ----
        undoBar = buildUndoBar()
        root.addView(
            undoBar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                setMargins(dp(16), dp(6), dp(16), dp(16))
            }
        )

        setContentView(root)
        runCatching { UiKit.setupLightStatusBar(this) }

        showTab()
        showSettings(needsSetup())
        if (prefs.on) startAlerts()
        refresh()
    }

    override fun onResume() {
        super.onResume()
        ticks = 0
        handler.post(tick)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(tick)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (showingSettings) showSettings(false) else super.onBackPressed()
    }

    // ---------------- 상단 앱바 ----------------

    private fun buildMainAppBar(): View {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiColors.BG_SURFACE)
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(18), dp(8), dp(12), dp(8))
        }
        val titleGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleGroup.addView(UiKit.text(this, "초당예반", 20f, UiColors.TEXT_PRIMARY, bold = true))
        salesPill = UiKit.badge(this, "", UiColors.BG_SUBTLE, UiColors.TEXT_SECONDARY).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(8)
            }
        }
        titleGroup.addView(salesPill)
        statusPill = UiKit.StatusPill(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(6)
            }
        }
        titleGroup.addView(statusPill)
        row.addView(titleGroup, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val soundBtn = UiKit.iconButton(
            ctx = this,
            iconRes = R.drawable.ic_volume,
            desc = "소리 확인",
            iconColor = UiColors.TEXT_SECONDARY,
            bgColor = UiColors.BG_SUBTLE
        ) { soundCheck() }
        row.addView(soundBtn)

        bellBtn = UiKit.iconButton(
            ctx = this,
            iconRes = R.drawable.ic_bell,
            desc = "알림 켜기/끄기",
            iconColor = UiColors.PRIMARY,
            bgColor = UiColors.SUCCESS_SOFT_BG
        ) { toggleBell() }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.leftMargin = dp(6)
        }
        row.addView(bellBtn)

        val settingsBtn = UiKit.iconButton(
            ctx = this,
            iconRes = R.drawable.ic_settings,
            desc = "설정",
            iconColor = UiColors.TEXT_SECONDARY,
            bgColor = Color.TRANSPARENT
        ) { showSettings(true) }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.leftMargin = dp(4)
        }
        row.addView(settingsBtn)

        wrap.addView(row)
        wrap.addView(View(this).apply {
            setBackgroundColor(UiColors.BORDER_SUBTLE)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1))
        })
        return wrap
    }

    // ---------------- 화면 전환 ----------------

    private fun showTab() {
        kitchenView.visibility = if (!showingSettings && tab == 0) View.VISIBLE else View.GONE
        recipesView.visibility = if (!showingSettings && tab == 1) View.VISIBLE else View.GONE
        sayView.visibility = if (!showingSettings && tab == 2) View.VISIBLE else View.GONE
        mainTabs.setSelected(tab)
    }

    private fun showSettings(on: Boolean) {
        showingSettings = on
        settingsView.visibility = if (on) View.VISIBLE else View.GONE
        mainAppBar.visibility = if (on) View.GONE else View.VISIBLE
        tabsWrap.visibility = if (on) View.GONE else View.VISIBLE
        showTab()
        refreshSetupCard()
        val base = AlertService.baseUrl(prefs)
        if (on && base.isNotEmpty()) {
            thread {
                val cur = runCatching { JSONObject(http("GET", "$base/api/announce/menu")).optBoolean("on") }.getOrNull()
                if (cur != null) handler.post { menuSwitch.isChecked = cur }
            }
        }
    }

    private fun hasNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun isBatteryUnrestricted(): Boolean =
        getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

    /** 처음 설치했거나, 알림 허용·배터리 '제한 없음'이 빠졌을 때 */
    private fun needsSetup(): Boolean {
        if (!prefs.setupDone) return true
        if (!hasNotificationPermission()) return true
        return !isBatteryUnrestricted()
    }

    // ---------------- Tier 1: 주방 현황 탭 ----------------

    private fun buildKitchen(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(28))
            clipToPadding = false
        }

        // ---- 사장님 공지 배너 (최상단) ----
        noticeCard = UiKit.card(this, fill = UiColors.WARNING_SOFT_BG, stroke = UiColors.WARNING_BORDER, padH = 14, padV = 11).apply {
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
            val row = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            row.addView(UiKit.badge(this@MainActivity, "공지", UiColors.WARNING, Color.WHITE).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = dp(8)
                }
            })
            noticeTextView = UiKit.text(this@MainActivity, "사장님 공지를 적으려면 탭하세요", 13.5f, UiColors.TEXT_PRIMARY, bold = true)
            row.addView(noticeTextView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(UiKit.text(this@MainActivity, "수정", 12f, UiColors.WARNING_TEXT, bold = true).apply {
                setPadding(dp(8), 0, 0, 0)
            })
            addView(row)
            setOnClickListener { showEditNoticeSheet() }
        }
        col.addView(noticeCard)

        // ---- 오늘 할 일 카드 ----
        todoCard = UiKit.card(this, padH = 16, padV = 14).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        }
        val todoHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        todoHead.addView(UiKit.text(this, "오늘 할 일", 16.5f, UiColors.TEXT_PRIMARY, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        todoHead.addView(UiKit.button(this, "+ 추가", UiKit.ButtonStyle.TONAL_PRIMARY, minHeightDp = 34, textSizeSp = 13f) {
            showAddTodoSheet()
        })
        todoCard.addView(todoHead)

        todoEmptyText = UiKit.text(this, "등록된 할 일이 없습니다 · + 추가를 눌러 적어 두세요", 12.5f, UiColors.TEXT_MUTED).apply {
            setPadding(0, dp(10), 0, dp(2))
        }
        todoCard.addView(todoEmptyText)

        todoFlow = FlowBox(this, dp(8), dp(8)).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        }
        todoCard.addView(todoFlow)
        col.addView(todoCard)

        // 미연결 / 상태 안내 카드
        emptyCard = UiKit.card(this, padH = 20, padV = 22).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
            }
        }
        emptyIcon = UiKit.iconView(this, R.drawable.ic_alert_circle, 36, UiColors.TEXT_MUTED)
        emptyTitle = UiKit.text(this, "", 16.5f, UiColors.TEXT_PRIMARY, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(4))
        }
        emptyDesc = UiKit.text(this, "", 13.5f, UiColors.TEXT_SECONDARY).apply {
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.3f)
        }
        emptyActionBox = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(16)
            }
        }
        emptyCard.addView(emptyIcon)
        emptyCard.addView(emptyTitle)
        emptyCard.addView(emptyDesc)
        emptyCard.addView(emptyActionBox)
        col.addView(emptyCard)

        soupBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipToPadding = false
        }
        col.addView(soupBox)
        return ScrollView(this).apply {
            isFillViewport = true
            addView(col)
        }
    }

    private fun connected() = prefs.on && AlertService.status.contains("받는 중") && AlertService.baseUrl(prefs).isNotEmpty()

    private fun showEmptyState(off: Boolean, title: String, desc: String) {
        emptyCard.visibility = View.VISIBLE
        emptyIcon.setImageDrawable(
            UiKit.tintedIcon(
                this,
                if (off) R.drawable.ic_bell_off else R.drawable.ic_alert_circle,
                if (off) UiColors.TEXT_MUTED else UiColors.WARNING
            )
        )
        emptyTitle.text = title
        emptyDesc.text = desc
        emptyActionBox.removeAllViews()
        val btn = if (off) {
            UiKit.button(this, "알림 켜기", UiKit.ButtonStyle.PRIMARY, iconRes = R.drawable.ic_bell) {
                prefs.on = true
                startAlerts()
                toast("알림 켬")
                lastSoup = ""
                loadSoup()
                refresh()
            }
        } else {
            UiKit.button(this, "다시 연결 시도", UiKit.ButtonStyle.SECONDARY, iconRes = R.drawable.ic_refresh) {
                AlertService.instance?.wake()
                toast("포스기에 다시 연결을 시도합니다")
                loadSoup()
            }
        }
        emptyActionBox.addView(btn, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun loadSoup() {
        if (showingSettings || tab != 0) return
        val base = AlertService.baseUrl(prefs)
        if (!connected() || base.isEmpty()) {
            if (!prefs.on) {
                showEmptyState(
                    off = true,
                    title = "주방 알림이 꺼져 있어요",
                    desc = "알림을 켜면 실시간 주문 방송과\n국·공기밥 남은 양을 바로 확인할 수 있어요."
                )
            } else {
                showEmptyState(
                    off = false,
                    title = "매장 포스기와 연결을 기다리고 있어요",
                    desc = "매장 Wi-Fi 또는 LTE가 연결되면\n남은 양이 자동으로 표시됩니다."
                )
            }
            if (lastSoup.isNotEmpty()) {
                lastSoup = ""
                soupBox.removeAllViews()
            }
            return
        }
        thread {
            val s = runCatching { http("GET", "$base/api/soup") }.getOrNull()
            val td = runCatching { http("GET", "$base/api/todos") }.getOrNull()
            val nt = runCatching { http("GET", "$base/api/notice") }.getOrNull()
            handler.post {
                if (nt != null) renderNotice(nt)
                if (td != null) renderTodos(td)
                if (s != null) {
                    updateSalesFromSoup(s)
                    showSoup(s)
                } else if (lastSoup.isEmpty()) {
                    showEmptyState(
                        off = false,
                        title = "남은 양을 불러오지 못했어요",
                        desc = "잠시 뒤 자동으로 다시 시도합니다."
                    )
                }
            }
        }
    }

    private fun updateSalesFromSoup(raw: String) {
        val total = runCatching { JSONObject(raw).optJSONObject("stats")?.optLong("totalSales", 0L) ?: 0L }.getOrDefault(0L)
        if (total > 0L) {
            val man = total / 10000.0
            salesPill.text = "%.1f만".format(Locale.US, man)
            salesPill.visibility = View.VISIBLE
        } else {
            salesPill.visibility = View.GONE
        }
    }

    private fun renderNotice(raw: String) {
        val text = runCatching { JSONObject(raw).optString("text", "") }.getOrDefault("").trim()
        if (text == lastNotice) return
        lastNotice = text
        if (text.isEmpty()) {
            noticeTextView.text = "사장님 공지 없음 · 탭해서 작성"
            noticeTextView.setTextColor(UiColors.TEXT_MUTED)
            noticeTextView.typeface = Typeface.DEFAULT
        } else {
            noticeTextView.text = text
            noticeTextView.setTextColor(UiColors.TEXT_PRIMARY)
            noticeTextView.typeface = Typeface.DEFAULT_BOLD
        }
    }

    private fun showEditNoticeSheet() {
        val base = AlertService.baseUrl(prefs)
        if (!connected() || base.isEmpty()) return toast("포스기와 연결된 뒤에 바꿀 수 있습니다")
        UiKit.showBottomSheet(this, "사장님 공지", "직원 폰과 주방 화면에 함께 표시됩니다") { body, dlg ->
            val cur = if (lastNotice == "\u0000") "" else lastNotice
            val ed = UiKit.inputField(this, hintStr = "예: 오늘 단체예약 12시 16명", initial = cur, singleLine = false, minLinesCount = 2)
            body.addView(ed, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            val btnRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(14)
                }
            }
            btnRow.addView(
                UiKit.button(this, "비우기", UiKit.ButtonStyle.SECONDARY, minHeightDp = 48) {
                    dlg.dismiss()
                    thread {
                        val res = runCatching { http("POST", "$base/api/notice?text=") }.getOrNull()
                        handler.post { if (res != null) { lastNotice = "\u0000"; renderNotice(res) } }
                    }
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            btnRow.addView(
                UiKit.button(this, "저장하기", UiKit.ButtonStyle.PRIMARY, minHeightDp = 48) {
                    val t = ed.text.toString().trim()
                    dlg.dismiss()
                    thread {
                        val res = runCatching { http("POST", "$base/api/notice?text=" + URLEncoder.encode(t, "UTF-8")) }.getOrNull()
                        handler.post { if (res != null) { lastNotice = "\u0000"; renderNotice(res) } else toast("저장 실패") }
                    }
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.5f).apply { leftMargin = dp(8) }
            )
            body.addView(btnRow)
        }
    }

    private fun renderTodos(raw: String) {
        val items = runCatching { JSONObject(raw).optJSONArray("items") }.getOrNull() ?: return
        val sig = items.toString()
        if (sig == lastTodos) return
        lastTodos = sig
        todoFlow.removeAllViews()
        if (items.length() == 0) {
            todoEmptyText.visibility = View.VISIBLE
            todoFlow.visibility = View.GONE
            return
        }
        todoEmptyText.visibility = View.GONE
        todoFlow.visibility = View.VISIBLE

        val order = mapOf("doing" to 0, "today" to 1, "tomorrow" to 2, "done" to 3)
        val list = (0 until items.length()).map { items.getJSONObject(it) }
            .sortedBy { order[it.optString("status", "today")] ?: 1 }

        list.forEach { o ->
            val id = o.optString("id")
            val text = o.optString("text")
            val st = o.optString("status", "today")
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(11), dp(7), dp(12), dp(7))
                isClickable = true
                isFocusable = true
                val (bg, border, textColor) = when (st) {
                    "doing" -> Triple(UiColors.PRIMARY_SOFT_BG, UiColors.PRIMARY, UiColors.PRIMARY_PRESSED)
                    "tomorrow" -> Triple(UiColors.WARNING_SOFT_BG, UiColors.WARNING_BORDER, UiColors.WARNING_TEXT)
                    "done" -> Triple(UiColors.BG_SUBTLE, UiColors.BORDER_SUBTLE, UiColors.TEXT_MUTED)
                    else -> Triple(UiColors.BG_SURFACE, UiColors.BORDER_STRONG, UiColors.TEXT_PRIMARY)
                }
                background = UiKit.rippleBg(bg, border, dp(1), dpF(999f), UiColors.RIPPLE_LIGHT)

                val prefix = when (st) {
                    "doing" -> "[진행] "
                    "tomorrow" -> "[내일] "
                    "done" -> "[완료] "
                    else -> "[오늘] "
                }
                val tv = TextView(this@MainActivity).apply {
                    this.text = prefix + text
                    textSize = 13.5f
                    setTextColor(textColor)
                    typeface = if (st == "doing") Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    if (st == "done") paintFlags = paintFlags or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
                }
                addView(tv)
                setOnClickListener { showTodoActionSheet(id, text, st) }
            }
            todoFlow.addView(chip)
        }
    }

    private fun showAddTodoSheet() {
        val base = AlertService.baseUrl(prefs)
        if (!connected() || base.isEmpty()) return toast("포스기와 연결된 뒤에 추가할 수 있습니다")
        UiKit.showBottomSheet(this, "오늘 할 일 추가", "모든 직원 폰에 함께 공유됩니다") { body, dlg ->
            val ed = UiKit.inputField(this, hintStr = "예 : 제육 소분, 야채 손질")
            body.addView(ed, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            body.addView(
                UiKit.button(this, "추가하기", UiKit.ButtonStyle.PRIMARY) {
                    val t = ed.text.toString().trim()
                    if (t.isEmpty()) return@button toast("내용을 입력해 주세요")
                    dlg.dismiss()
                    thread {
                        val res = runCatching { http("POST", "$base/api/todos/add?text=" + URLEncoder.encode(t, "UTF-8")) }.getOrNull()
                        handler.post {
                            if (res != null) { lastTodos = ""; renderTodos(res) }
                            else toast("추가 실패")
                        }
                    }
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(14)
                    }
                }
            )
        }
    }

    private fun showTodoActionSheet(id: String, text: String, curStatus: String) {
        val base = AlertService.baseUrl(prefs)
        if (!connected() || base.isEmpty()) return toast("포스기와 연결된 뒤에 바꿀 수 있습니다")
        UiKit.showBottomSheet(this, text, "상태를 선택하세요") { body, dlg ->
            fun sendState(st: String) {
                dlg.dismiss()
                thread {
                    val res = runCatching { http("POST", "$base/api/todos/state?id=" + URLEncoder.encode(id, "UTF-8") + "&status=$st") }.getOrNull()
                    handler.post {
                        if (res != null) { lastTodos = ""; renderTodos(res) }
                        else toast("변경 실패")
                    }
                }
            }
            val options = listOf(
                Triple("doing", "진행중으로 표시", UiColors.PRIMARY_SOFT_BG),
                Triple("today", "오늘 할 일로 표시", UiColors.BG_SUBTLE),
                Triple("tomorrow", "내일 할 일 (내일 09:00 복귀)", UiColors.WARNING_SOFT_BG),
                Triple("done", "완료 (취소선 · 48시간 뒤 삭제)", UiColors.SUCCESS_SOFT_BG)
            )
            options.forEach { (st, label, _) ->
                val active = st == curStatus
                body.addView(
                    UiKit.button(
                        this,
                        if (active) "✓ $label" else label,
                        if (active) UiKit.ButtonStyle.TONAL_PRIMARY else UiKit.ButtonStyle.SECONDARY,
                        minHeightDp = 46,
                        textSizeSp = 14.5f
                    ) { sendState(st) }.apply {
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = dp(8)
                        }
                    }
                )
            }
            body.addView(
                UiKit.button(this, "삭제", UiKit.ButtonStyle.DANGER, minHeightDp = 44, textSizeSp = 14f) {
                    dlg.dismiss()
                    thread {
                        val res = runCatching { http("POST", "$base/api/todos/delete?id=" + URLEncoder.encode(id, "UTF-8")) }.getOrNull()
                        handler.post {
                            if (res != null) { lastTodos = ""; renderTodos(res) }
                            else toast("삭제 실패")
                        }
                    }
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(4)
                    }
                }
            )
        }
    }

    private fun showSoup(s: String) {
        emptyCard.visibility = View.GONE
        val items = runCatching { JSONObject(s).getJSONArray("items") }.getOrNull() ?: return
        val sig = items.toString()
        if (sig == lastSoup) return
        lastSoup = sig
        soupBox.removeAllViews()
        for (i in 0 until items.length()) {
            items.getJSONObject(i).let { o ->
                val v = if (o.optString("kind") == "rice") riceCard(o) else soupCard(o)
                soupBox.addView(v)
            }
        }
    }

    private fun kitchenCard(low: Boolean, warn: Boolean = false, muted: Boolean = false): LinearLayout {
        val fill = when {
            low -> UiColors.DANGER_SOFT_BG
            warn -> UiColors.WARNING_SOFT_BG
            muted -> UiColors.BG_INPUT
            else -> UiColors.BG_SURFACE
        }
        val stroke = when {
            low -> UiColors.DANGER
            warn -> UiColors.WARNING
            else -> UiColors.BORDER_SUBTLE
        }
        val strokeDp = if (low || warn) 1.5f else 1f
        return UiKit.card(this, fill = fill, stroke = stroke, strokeDp = strokeDp, radiusDp = 20, elevationDp = if (muted) 0f else 2f).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        }
    }

    private fun vesselView(list: List<VesselView.Item>) = VesselView(this).apply {
        items = list
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(14)
        }
    }

    /** 국 카드 (Tier 1) */
    private fun soupCard(o: JSONObject): View {
        val name = o.optString("name")
        val unit = o.optString("unit", "인분")
        val key = o.optString("key")
        val ready = o.optBoolean("ready")
        val started = o.optBoolean("started")
        val low = o.optBoolean("low")
        val remain = o.optInt("remain")
        val pot = o.optInt("pot")
        val action = o.optString("action", "조리완료")

        val card = kitchenCard(low = low, muted = !ready)

        // 상단 헤더 행
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(UiKit.text(this, name, 18f, UiColors.TEXT_PRIMARY, bold = true))
        if (low) {
            titleCol.addView(UiKit.text(this, "약 ${remain}${unit} 남음", 14f, UiColors.DANGER_TEXT, bold = true).apply {
                setPadding(0, dp(2), 0, 0)
            })
        }
        header.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        when {
            !ready -> header.addView(UiKit.badge(this, "설정 필요", UiColors.BG_SUBTLE, UiColors.TEXT_SECONDARY))
            !started -> header.addView(UiKit.badge(this, "시작 전", UiColors.BG_SUBTLE, UiColors.TEXT_SECONDARY))
            low -> {
                val urgent = o.optString("say").removePrefix(name).trim().ifEmpty { "끓이세요" }
                header.addView(UiKit.badge(this, urgent, UiColors.DANGER, Color.WHITE))
            }
            else -> {
                header.addView(UiKit.text(this, "약 ${remain}${unit}", 22f, UiColors.TEXT_PRIMARY, bold = true))
            }
        }
        card.addView(header)

        if (ready) {
            val v = o.optJSONArray("vats")
            val caps = mutableMapOf<Int, Double>()
            val list = (0 until (v?.length() ?: 0)).map { i ->
                v!!.getJSONObject(i).let {
                    caps[i] = it.optDouble("cap")
                    VesselView.Item(it.optString("size"), it.optInt("pct"), it.optString("label"), it.optBoolean("now"), key, idx = if (started) i else -1)
                }
            }
            card.addView(vesselView(list).apply {
                onLongPressItem = { item ->
                    val cap = caps[item.idx] ?: 0.0
                    val rest = list.sumOf { x -> (caps[x.idx] ?: 0.0) * x.pct / 100.0 } - cap * item.pct / 100.0
                    editAmount(key, "$name · ${item.type} 바트", item, cap, rest, unit)
                }
            })
            card.addView(
                UiKit.text(
                    this,
                    if (started) "용기를 길게 눌러 실제 남은 양을 보정할 수 있어요" else "조리완료를 누르면 그때부터 셉니다",
                    12f,
                    UiColors.TEXT_MUTED
                ).apply { setPadding(0, dp(4), 0, 0) }
            )
            if (key == "miyeok") {
                val mEnd = o.optLong("miyeokCookEndAt", 0L)
                miyeokEndAt = mEnd
                val cooking = mEnd > System.currentTimeMillis()
                val timerBadge = UiKit.text(
                    this,
                    if (cooking) formatMiyeokLeft(mEnd) else "",
                    13.5f,
                    UiColors.PRIMARY_PRESSED,
                    bold = true
                ).apply {
                    visibility = if (cooking) View.VISIBLE else View.GONE
                    setPadding(0, dp(6), 0, 0)
                }
                miyeokTimerView = timerBadge
                card.addView(timerBadge)

                val actRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(12)
                    }
                }
                val startBtn = UiKit.button(
                    ctx = this,
                    label = if (cooking) "타이머 취소" else "조리시작(120분)",
                    style = if (cooking) UiKit.ButtonStyle.OUTLINE else UiKit.ButtonStyle.SECONDARY,
                    minHeightDp = 48,
                    textSizeSp = 13.5f
                ) {
                    if (cooking) {
                        confirm("미역국 타이머 취소", "120분 조리 타이머를 취소할까요?", "네, 취소") {
                            post("/api/soup/miyeok_timer?action=cancel", "miyeok", "미역국 타이머 취소")
                        }
                    } else {
                        confirm("미역국 120분 조리시작", "120분 뒤 자동으로 가스밸브가 잠기고 조리완료(+${pot}${unit}) 처리됩니다. 시작할까요?", "네, 시작") {
                            post("/api/soup/miyeok_timer?action=start", "miyeok", "미역국 120분 조리 시작")
                        }
                    }
                }
                val doneBtn = UiKit.button(
                    ctx = this,
                    label = "$action (+${pot}${unit})",
                    style = if (low) UiKit.ButtonStyle.DANGER else UiKit.ButtonStyle.PRIMARY,
                    minHeightDp = 48,
                    textSizeSp = 14f
                ) {
                    confirm(
                        "$name $action",
                        if (started) "남은 ${remain}${unit} + ${pot}${unit} = ${remain + pot}${unit}으로 바꿉니다. 맞나요?\n(새 1/4 바트 · 새 1/2 바트 추가)"
                        else "${pot}${unit}(1/4 바트 + 1/2 바트)부터 셉니다. 맞나요?",
                        "네, $action"
                    ) { post("/api/soup/open?key=$key", key, "$name $action") }
                }
                actRow.addView(startBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                actRow.addView(doneBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f).apply {
                    leftMargin = dp(8)
                })
                card.addView(actRow)
            } else {
                card.addView(
                    UiKit.button(
                        ctx = this,
                        label = "$action (+${pot}${unit})",
                        style = if (low) UiKit.ButtonStyle.DANGER else UiKit.ButtonStyle.PRIMARY
                    ) {
                        confirm(
                            "$name $action",
                            if (started) "남은 ${remain}${unit} + ${pot}${unit} = ${remain + pot}${unit}으로 바꿉니다. 맞나요?\n(새 1/4 바트 · 새 1/2 바트 추가)"
                            else "${pot}${unit}(1/4 바트 + 1/2 바트)부터 셉니다. 맞나요?",
                            "네, $action"
                        ) { post("/api/soup/open?key=$key", key, "$name $action") }
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            topMargin = dp(12)
                        }
                    }
                )
            }
        }
        return card
    }

    /** 공기밥 카드 (Tier 1: 히어로 수치 + 깔끔한 2버튼, ±스텝퍼는 바텀시트로 분리) */
    private fun riceCard(o: JSONObject): View {
        val per = o.optInt("perPot", 17)
        val cookMin = o.optInt("cookMin", 40)
        if (!o.optBoolean("ready")) {
            return kitchenCard(low = false, muted = true).apply {
                val row = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                row.addView(UiKit.text(this@MainActivity, "공기밥", 18f, UiColors.TEXT_PRIMARY, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(UiKit.badge(this@MainActivity, "설정 필요", UiColors.BG_SUBTLE, UiColors.TEXT_SECONDARY))
                addView(row)
            }
        }

        val started = o.optBoolean("started")
        val low = started && o.optBoolean("low")
        val remain = o.optInt("remain")
        val potsNow = Math.round(o.optDouble("potsNow", 0.0) * 10) / 10.0

        val card = kitchenCard(low = low, warn = !started)

        // 상단 헤더
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(UiKit.text(this, "공기밥", 18f, UiColors.TEXT_PRIMARY, bold = true))
        if (low) {
            titleCol.addView(UiKit.text(this, "약 ${remain}공기 남음 · ${"%.1f".format(Locale.US, potsNow)}솥", 14f, UiColors.DANGER_TEXT, bold = true).apply {
                setPadding(0, dp(2), 0, 0)
            })
        } else if (started) {
            titleCol.addView(UiKit.text(this, "현재 ${"%.1f".format(Locale.US, potsNow)}솥 기준", 12.5f, UiColors.TEXT_SECONDARY).apply {
                setPadding(0, dp(2), 0, 0)
            })
        }
        header.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        when {
            !started -> header.addView(UiKit.badge(this, "오늘 수량 설정 필요", UiColors.WARNING_SOFT_BG, UiColors.WARNING_TEXT, UiColors.WARNING_BORDER))
            low -> header.addView(UiKit.badge(this, "밥 지으세요", UiColors.DANGER, Color.WHITE))
            else -> header.addView(UiKit.text(this, "약 ${remain}공기", 22f, UiColors.TEXT_PRIMARY, bold = true))
        }
        card.addView(header)

        // 평균 사용량 인사이트 칩
        val avgPots = o.optDouble("avgPots", 0.0)
        if (avgPots > 0) {
            val dayType = if (o.optBoolean("weekend")) "주말" else "평일"
            val tip = UiKit.text(
                this,
                "최근 ${dayType} 평균 ${"%.1f".format(Locale.US, avgPots)}솥 (약 ${o.optInt("avgBowls")}공기)",
                13f,
                UiColors.INFO_TEXT,
                bold = true
            ).apply {
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = UiKit.roundedBg(UiColors.INFO_SOFT_BG, UiColors.INFO_BORDER, dp(1), dpF(12f))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(10)
                }
            }
            card.addView(tip)
        }

        // 밥솥 그래픽
        val pots = o.optJSONArray("pots")
        val cooking = o.optJSONArray("cooking")
        val list = if (started) {
            (0 until (pots?.length() ?: 0)).map { i ->
                VesselView.Item("pot", pots!!.getInt(i), if (i == 0) "지금" else "${i + 1}솥", i == 0, "rice", idx = i)
            } + (0 until (cooking?.length() ?: 0)).map { i ->
                VesselView.Item("cook", 0, "짓는 중", false, "rice", "${cooking!!.getInt(i)}분")
            }
        } else {
            listOf(
                VesselView.Item("pot", 100, "1솥", false, "rice"),
                VesselView.Item("pot", 100, "2솥", false, "rice")
            )
        }
        val pv = vesselView(list.ifEmpty { listOf(VesselView.Item("pot", 0, "비었음", false, "rice")) }).apply {
            onLongPressItem = { item ->
                if (started && item.idx >= 0) {
                    val rest = list.filter { it.type == "pot" }.sumOf { x -> per * x.pct / 100.0 } - per * item.pct / 100.0
                    editAmount("rice", "공기밥 · ${if (item.idx == 0) "지금 솥" else "${item.idx + 1}번째 솥"}", item, per.toDouble(), rest, "공기")
                }
            }
        }
        card.addView(pv)

        if (!started) {
            card.addView(
                UiKit.text(this, "오늘 남은 솥 수를 맞추면 그때부터 판매만큼 자동으로 셉니다", 12.5f, UiColors.TEXT_SECONDARY).apply {
                    setPadding(0, dp(4), 0, 0)
                }
            )
            card.addView(
                UiKit.button(this, "오늘 첫 밥 수량 맞추기", UiKit.ButtonStyle.PRIMARY, iconRes = R.drawable.ic_sliders) {
                    showRiceAdjustSheet(o)
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(12)
                    }
                }
            )
            return card
        }

        // 마감 예측 & 롱프레스 안내
        val runOut = o.optInt("runOut", -1)
        val urgentRunOut = runOut in 0..cookMin
        val statusMsg = when {
            o.optBoolean("closed") -> "영업 마감 시간"
            runOut >= 0 -> "약 ${runOut}분 뒤 부족 예상"
            else -> "마감까지 예상 ${o.optInt("toClose")}공기 · 여유 있음"
        }
        card.addView(
            UiKit.text(this, statusMsg, 13f, if (urgentRunOut) UiColors.DANGER_TEXT else UiColors.TEXT_SECONDARY, bold = urgentRunOut).apply {
                setPadding(0, dp(6), 0, 0)
            }
        )
        card.addView(
            UiKit.text(this, "솥을 길게 눌러 %를 직접 보정할 수 있어요", 12f, UiColors.TEXT_MUTED).apply {
                setPadding(0, dp(2), 0, 0)
            }
        )

        card.addView(
            UiKit.button(
                ctx = this,
                label = "수량 맞추기",
                style = if (low) UiKit.ButtonStyle.DANGER else UiKit.ButtonStyle.PRIMARY,
                iconRes = R.drawable.ic_sliders,
                minHeightDp = 50,
                textSizeSp = 15f
            ) { showRiceAdjustSheet(o) }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(12)
                }
            }
        )
        return card
    }

    /** 모던 바텀시트: 공기밥 0.1/1솥 단위 수량 맞추기 */
    private fun showRiceAdjustSheet(o: JSONObject) {
        val per = o.optInt("perPot", 17)
        val cookMin = o.optInt("cookMin", 40)
        val started = o.optBoolean("started")
        var want = if (started) Math.round(o.optDouble("potsNow", 0.0) * 10) / 10.0 else 2.0

        UiKit.showBottomSheet(
            act = this,
            title = "공기밥 수량 맞추기",
            subtitle = "실제 남은 밥솥 수에 맞춰 주세요 (0.1솥 단위)"
        ) { body, dialog ->
            val preview = VesselView(this).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            body.addView(preview)

            val readoutRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(0, dp(10), 0, dp(14))
            }
            val potText = UiKit.text(this, "", 28f, UiColors.TEXT_PRIMARY, bold = true)
            val bowlBadge = UiKit.badge(this, "", UiColors.PRIMARY_SOFT_BG, UiColors.PRIMARY_PRESSED, UiColors.PRIMARY_LIGHT).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    leftMargin = dp(10)
                }
            }
            readoutRow.addView(potText)
            readoutRow.addView(bowlBadge)
            body.addView(readoutRow)

            fun updatePreview() {
                val tenths = Math.round(want * 10).toInt()
                val full = tenths / 10
                val rem = tenths % 10
                val previewList = (if (rem > 0) listOf(VesselView.Item("pot", rem * 10, "0.${rem}솥", true, "rice")) else emptyList()) +
                    List(full) { VesselView.Item("pot", 100, "${it + 1}솥", rem == 0 && it == 0, "rice") }
                preview.items = previewList.ifEmpty { listOf(VesselView.Item("pot", 0, "없음", false, "rice")) }
                val bowls = Math.round(want * per).toInt()
                potText.text = if (rem > 0) "${full}.${rem}솥" else "${full}솥"
                bowlBadge.text = "약 ${bowls}공기"
            }

            // 4분할 스텝퍼 행 [ −1 | −0.1 | +0.1 | +1 ]
            val stepRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            fun stepBtn(label: String, delta: Double) = UiKit.button(
                ctx = this,
                label = label,
                style = UiKit.ButtonStyle.SECONDARY,
                minHeightDp = 48,
                textSizeSp = 15f
            ) {
                want = (Math.round((want + delta) * 10) / 10.0).coerceIn(0.0, 8.0)
                updatePreview()
            }
            stepRow.addView(stepBtn("−1", -1.0), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            stepRow.addView(stepBtn("−0.1", -0.1), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(6) })
            stepRow.addView(stepBtn("+0.1", 0.1), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(6) })
            stepRow.addView(stepBtn("+1", 1.0), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(6) })
            body.addView(stepRow)

            // 하단 액션 행 [ 취소 | 적용하기 ]
            val actRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(16)
                }
            }
            actRow.addView(
                UiKit.button(this, "취소", UiKit.ButtonStyle.OUTLINE, minHeightDp = 50) { dialog.dismiss() },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            actRow.addView(
                UiKit.button(this, "적용하기", UiKit.ButtonStyle.PRIMARY, minHeightDp = 50) {
                    val p = want
                    confirm(
                        "공기밥 솥 수 맞춤",
                        "현재 남은 밥을 ${"%.1f".format(Locale.US, p)}솥(약 ${(p * per).toInt()}공기)으로 맞출까요?",
                        "네, 맞춤"
                    ) {
                        dialog.dismiss()
                        post("/api/rice/start?pots=$p", "rice", "공기밥 ${"%.1f".format(Locale.US, p)}솥으로 맞춤")
                    }
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.5f).apply { leftMargin = dp(10) }
            )
            body.addView(actRow)
            body.addView(
                UiKit.button(this, "새로 지음 (+1솥 · ${cookMin}분)", UiKit.ButtonStyle.SECONDARY, minHeightDp = 46, textSizeSp = 14f) {
                    confirm(
                        "공기밥 새로 지음",
                        "${cookMin}분 뒤에 ${per}공기(1솥)가 더해집니다. 맞나요?",
                        "네, 지음"
                    ) {
                        dialog.dismiss()
                        post("/api/soup/open?key=rice", "rice", "공기밥 새로 지음 · ${cookMin}분 뒤 +1솥")
                    }
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(10)
                    }
                }
            )
            updatePreview()
        }
    }

    /** 모던 바텀시트: 바트/솥 길게 누름 → 실제 남은 % 보정 */
    private fun editAmount(key: String, title: String, item: VesselView.Item, cap: Double, rest: Double, unit: String) {
        var pct = (item.pct / 5) * 5
        UiKit.showBottomSheet(
            act = this,
            title = title,
            subtitle = "실제로 남은 양에 맞게 슬라이더나 버튼으로 조절해 주세요"
        ) { body, dialog ->
            val pic = VesselView(this).apply {
                big = true
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            body.addView(pic)

            val bigText = UiKit.text(this, "", 32f, UiColors.TEXT_PRIMARY, bold = true).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(4), 0, 0)
            }
            val infoText = UiKit.text(this, "", 13.5f, UiColors.TEXT_SECONDARY).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(2), 0, dp(10))
            }
            body.addView(bigText)
            body.addView(infoText)

            val bar = UiKit.styledSeekBar(this, maxVal = 20, initialProgress = pct / 5)
            body.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            })

            fun upd(fromBar: Boolean = false) {
                pic.items = listOf(item.copy(pct = pct, label = "", now = true))
                bigText.text = "$pct%"
                val mine = cap * pct / 100.0
                infoText.text = "이 용기 약 ${"%.0f".format(mine)}$unit · 전체 약 ${"%.0f".format(rest + mine)}$unit"
                if (!fromBar) bar.progress = pct / 5
            }

            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, v: Int, fromUser: Boolean) {
                    if (fromUser) {
                        pct = v * 5
                        upd(true)
                    }
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })

            val presetRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            fun preset(label: String, action: () -> Unit) = UiKit.button(
                ctx = this,
                label = label,
                style = UiKit.ButtonStyle.SECONDARY,
                minHeightDp = 44,
                textSizeSp = 13.5f
            ) { action(); upd() }
            presetRow.addView(preset("비었음") { pct = 0 }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            presetRow.addView(preset("−10%") { pct = (pct - 10).coerceAtLeast(0) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(6) })
            presetRow.addView(preset("+10%") { pct = (pct + 10).coerceAtMost(100) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(6) })
            presetRow.addView(preset("가득") { pct = 100 }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(6) })
            body.addView(presetRow)

            val actRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(16)
                }
            }
            actRow.addView(
                UiKit.button(this, "취소", UiKit.ButtonStyle.OUTLINE, minHeightDp = 50) { dialog.dismiss() },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            actRow.addView(
                UiKit.button(this, "저장하기", UiKit.ButtonStyle.PRIMARY, minHeightDp = 50) {
                    dialog.dismiss()
                    post("/api/soup/set?key=$key&i=${item.idx}&pct=$pct", key, "${title.substringAfter("· ")} ${pct}%로 보정")
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.5f).apply { leftMargin = dp(10) }
            )
            body.addView(actRow)
            upd()
        }
    }

    private fun confirm(title: String, msg: String, yes: String, onYes: () -> Unit) {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this).setTitle(title).setMessage(msg)
            .setPositiveButton(yes) { _, _ -> onYes() }
            .setNegativeButton("취소", null)
            .show()
    }

    /** 포스기에 보내고 화면 갱신 + 10초 되돌리기 스낵바 */
    private fun post(path: String, key: String, done: String) {
        val base = AlertService.baseUrl(prefs)
        if (!connected() || base.isEmpty()) return toast("포스기와 연결된 뒤에 할 수 있습니다")
        thread {
            val s = runCatching { http("POST", "$base$path") }.getOrNull()
            handler.post {
                if (s == null || !JSONObject(s).optBoolean("ok")) {
                    toast("실패했습니다. 다시 눌러 주세요")
                } else {
                    lastSoup = ""
                    showSoup(s)
                    showUndo(done, key)
                    RiceWidgetProvider.refreshAll(this@MainActivity)
                }
            }
        }
    }

    private fun showUndo(msg: String, key: String) {
        undoKey = key
        undoText.text = msg
        undoBar.visibility = View.VISIBLE
        handler.removeCallbacks(hideUndo)
        handler.postDelayed(hideUndo, 10_000)
    }

    private fun buildUndoBar(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), dp(12), dp(12), dp(12))
        background = UiKit.roundedBg(UiColors.DARK_SURFACE, radiusPx = dpF(16f))
        elevation = dpF(6f)
        outlineProvider = ViewOutlineProvider.BACKGROUND
        visibility = View.GONE

        addView(UiKit.iconView(this@MainActivity, R.drawable.ic_check_circle, 18, UiColors.ACCENT_EMERALD_LIGHT).apply {
            (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(10)
        })
        undoText = UiKit.text(this@MainActivity, "", 14f, Color.WHITE)
        addView(undoText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(UiKit.text(this@MainActivity, "되돌리기", 14.5f, UiColors.ACCENT_EMERALD_LIGHT, bold = true).apply {
            setPadding(dp(12), dp(6), dp(6), dp(6))
            background = UiKit.rippleBg(Color.TRANSPARENT, radiusPx = dpF(8f), rippleColor = UiColors.RIPPLE_DARK)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                handler.removeCallbacks(hideUndo)
                undoBar.visibility = View.GONE
                val base = AlertService.baseUrl(prefs)
                val k = undoKey
                if (base.isEmpty()) return@setOnClickListener toast("연결 끊김")
                thread {
                    val s = runCatching { http("POST", "$base/api/soup/undo?key=" + URLEncoder.encode(k, "UTF-8")) }.getOrNull()
                    handler.post {
                        if (s == null || !JSONObject(s).optBoolean("ok")) {
                            toast("되돌리지 못했습니다 (시간이 지났거나 연결 끊김)")
                        } else {
                            toast("되돌렸습니다")
                            lastSoup = ""
                            showSoup(s)
                            RiceWidgetProvider.refreshAll(this@MainActivity)
                        }
                    }
                }
            }
        })
    }

    // ---------------- Tier 1: 레시피 탭 ----------------

    private fun buildRecipes(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(28))
            clipToPadding = false
        }
        col.addView(
            UiKit.text(this, "양념 · 육수 계량 레시피", 13.5f, UiColors.TEXT_SECONDARY, bold = true).apply {
                setPadding(dp(4), dp(2), 0, dp(10))
            }
        )
        recipeListBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(recipeListBox)
        renderRecipes(defaultRecipesJson())
        return ScrollView(this).apply {
            isFillViewport = true
            addView(col)
        }
    }

    private fun loadRecipes() {
        val base = AlertService.baseUrl(prefs)
        if (base.isEmpty()) return
        thread {
            val raw = runCatching { http("GET", "$base/api/recipes") }.getOrNull()
            if (raw != null && raw.contains("\"recipes\"")) {
                recipesLoaded = true
                handler.post { renderRecipes(raw) }
            }
        }
    }

    private fun renderRecipes(raw: String) {
        if (raw == lastRecipesJson) return
        val arr = runCatching { JSONObject(raw).optJSONArray("recipes") }.getOrNull() ?: return
        lastRecipesJson = raw
        recipeListBox.removeAllViews()
        for (i in 0 until arr.length()) {
            val r = arr.getJSONObject(i)
            val name = r.optString("name")
            val baseName = r.optString("baseName")
            val baseWeight = if (r.has("baseAmount")) r.optDouble("baseAmount", 0.0) else r.optDouble("baseWeight", 0.0)
            val baseUnit = r.optString("unit").ifEmpty { r.optString("baseUnit", "g") }
            val subs = r.optJSONArray("items") ?: r.optJSONArray("ingredients")
            val subCount = subs?.length() ?: 0
            val card = UiKit.card(this, padH = 16, padV = 14).apply {
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(10)
                }
                val row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val left = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
                left.addView(UiKit.text(this@MainActivity, name, 16.5f, UiColors.TEXT_PRIMARY, bold = true))
                val bwText = if (baseWeight == baseWeight.toLong().toDouble()) "${baseWeight.toLong()}$baseUnit" else "${baseWeight}$baseUnit"
                left.addView(
                    UiKit.text(this@MainActivity, "기준: $baseName $bwText · 부재료 ${subCount}종", 13f, UiColors.TEXT_SECONDARY).apply {
                        setPadding(0, dp(3), 0, 0)
                    }
                )
                row.addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(UiKit.badge(this@MainActivity, "계량", UiColors.PRIMARY_SOFT_BG, UiColors.PRIMARY_PRESSED, UiColors.PRIMARY_LIGHT))
                addView(row)
                setOnClickListener { showRecipeCalcSheet(r) }
            }
            recipeListBox.addView(card)
        }
    }

    private fun todayDateKey(): String = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).format(java.util.Date())

    private fun getSavedRecipeWeight(name: String): Double? {
        val sp = getSharedPreferences("recipe_daily", Context.MODE_PRIVATE)
        if (sp.getString("date", "") != todayDateKey()) {
            sp.edit().clear().putString("date", todayDateKey()).apply()
            return null
        }
        val raw = sp.getString("w_$name", null) ?: return null
        return raw.toDoubleOrNull()
    }

    private fun saveRecipeWeight(name: String, weight: Double) {
        val sp = getSharedPreferences("recipe_daily", Context.MODE_PRIVATE)
        val today = todayDateKey()
        val ed = sp.edit()
        if (sp.getString("date", "") != today) ed.clear().putString("date", today)
        ed.putString("w_$name", weight.toString()).apply()
    }

    private fun showRecipeCalcSheet(r: JSONObject) {
        val name = r.optString("name")
        val baseName = r.optString("baseName")
        val origWeight = (if (r.has("baseAmount")) r.optDouble("baseAmount", 100.0) else r.optDouble("baseWeight", 100.0)).coerceAtLeast(0.1)
        val baseUnit = r.optString("unit").ifEmpty { r.optString("baseUnit", "g") }
        val savedWeight = getSavedRecipeWeight(name)
        val initWeight = savedWeight ?: origWeight
        val initLabel = if (initWeight == initWeight.toLong().toDouble()) "${initWeight.toLong()}" else "$initWeight"
        val subs = r.optJSONArray("items") ?: r.optJSONArray("ingredients") ?: org.json.JSONArray()

        UiKit.showBottomSheet(this, name, "원하는 $baseName 무게($baseUnit)를 입력하면 비율대로 계산합니다") { body, dlg ->
            val ed = UiKit.inputField(
                ctx = this,
                hintStr = "$baseName ($baseUnit)",
                initial = initLabel,
                inputTypeFlags = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            )
            body.addView(ed, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            val listBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(14), 0, dp(4))
            }
            body.addView(listBox)

            fun fmtVal(v: Double): String = Math.round(v).toString()

            fun recalc(w: Double) {
                listBox.removeAllViews()
                val ratio = (w.coerceAtLeast(0.0)) / origWeight
                for (i in 0 until subs.length()) {
                    val ing = subs.getJSONObject(i)
                    val iName = ing.optString("name")
                    val iUnit = ing.optString("unit").ifEmpty { baseUnit }
                    val rawAmt = if (ing.has("baseAmount")) ing.optDouble("baseAmount", 0.0) else ing.optDouble("amount", 0.0)
                    val iAmt = rawAmt * ratio
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(4), dp(8), dp(4), dp(8))
                    }
                    row.addView(UiKit.text(this, iName, 15f, UiColors.TEXT_PRIMARY), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    row.addView(UiKit.text(this, "${fmtVal(iAmt)}$iUnit", 16f, UiColors.PRIMARY_PRESSED, bold = true))
                    listBox.addView(row)
                    if (i < subs.length() - 1) listBox.addView(UiKit.divider(this, marginV = 2))
                }
            }

            ed.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    val v = s?.toString()?.trim()?.toDoubleOrNull() ?: 0.0
                    recalc(v)
                }
            })
            recalc(initWeight)

            val btnRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(12)
                }
            }
            btnRow.addView(
                UiKit.button(this, "닫기", UiKit.ButtonStyle.SECONDARY, minHeightDp = 46) { dlg.dismiss() },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
            )
            btnRow.addView(
                UiKit.button(this, "오늘 저장", UiKit.ButtonStyle.PRIMARY, minHeightDp = 46) {
                    val v = ed.text.toString().trim().toDoubleOrNull()
                    if (v == null || v <= 0.0) {
                        toast("올바른 무게를 입력해 주세요")
                        return@button
                    }
                    saveRecipeWeight(name, v)
                    toast("오늘 자정까지 저장되었습니다")
                    dlg.dismiss()
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            body.addView(btnRow)
        }
    }

    private fun defaultRecipesJson(): String = """{"recipes":[
{"name":"오이무침","baseName":"오이","baseAmount":3200,"unit":"g","items":[{"name":"다진마늘","baseAmount":300.0},{"name":"고추가루","baseAmount":150.0},{"name":"간장","baseAmount":150.0},{"name":"설탕","baseAmount":150.0},{"name":"2배사과식초","baseAmount":90.0},{"name":"참기름","baseAmount":90.0},{"name":"통깨","baseAmount":40.0}]},
{"name":"봄동겉절이","baseName":"봄동","baseAmount":800,"unit":"g","items":[{"name":"다진마늘","baseAmount":112.5},{"name":"고추가루","baseAmount":56.25},{"name":"간장","baseAmount":56.25},{"name":"설탕","baseAmount":56.25},{"name":"2배사과식초","baseAmount":33.75},{"name":"참기름","baseAmount":33.75},{"name":"통깨","baseAmount":15.0}]},
{"name":"닭가슴살냉채","baseName":"닭가슴살","baseAmount":3200,"unit":"g","items":[{"name":"파프리카","baseAmount":800.0},{"name":"겨자참소스","baseAmount":290.91},{"name":"겨자냉채소스","baseAmount":218.18},{"name":"진간장","baseAmount":75.0},{"name":"참소스","baseAmount":150.0},{"name":"2배사과식초","baseAmount":60.0}]},
{"name":"아삭이고추","baseName":"아삭이","baseAmount":800,"unit":"g","items":[{"name":"쌈장","baseAmount":266.67},{"name":"고추가루","baseAmount":26.67},{"name":"미원","baseAmount":3.33},{"name":"통깨","baseAmount":13.33},{"name":"땅콩분태","baseAmount":40.0},{"name":"참기름","baseAmount":26.67},{"name":"다진마늘","baseAmount":40.0}]},
{"name":"미역국","baseName":"자른미역","baseAmount":190,"unit":"g","items":[{"name":"다진마늘","baseAmount":166.25},{"name":"참기름","baseAmount":142.5},{"name":"물","baseAmount":9500.0},{"name":"디포리액기스","baseAmount":95.0},{"name":"후추","baseAmount":2.0},{"name":"소고기다시다","baseAmount":23.75},{"name":"미담채황태내음","baseAmount":23.75},{"name":"한주꽃소금","baseAmount":23.75},{"name":"국간장","baseAmount":71.25}]},
{"name":"황태해장국","baseName":"황태채","baseAmount":220,"unit":"g","items":[{"name":"무우","baseAmount":1320.0},{"name":"참기름/들기름 각각","baseAmount":82.5},{"name":"다진마늘","baseAmount":192.5},{"name":"물","baseAmount":11000.0},{"name":"디포리액기스","baseAmount":110.0},{"name":"후추","baseAmount":5.5},{"name":"미담채황태내음","baseAmount":77.0},{"name":"한주꽃소금","baseAmount":33.0},{"name":"청양초조미분말","baseAmount":16.5}]},
{"name":"장조림","baseName":"깐메추리알","baseAmount":12000,"unit":"g","items":[{"name":"진간장","baseAmount":1100.0},{"name":"국간장","baseAmount":500.0},{"name":"물","baseAmount":6000.0},{"name":"노추간장","baseAmount":175.0},{"name":"참치액","baseAmount":175.0},{"name":"물엿","baseAmount":400.0},{"name":"혼다시","baseAmount":20.0},{"name":"미림","baseAmount":175.0}]},
{"name":"쌈장소스(당조고추)","baseName":"쌈장","baseAmount":600,"unit":"g","items":[{"name":"물","baseAmount":200.0},{"name":"올리고당","baseAmount":120.0},{"name":"참기름","baseAmount":30.0},{"name":"연두(순)","baseAmount":50.0},{"name":"고추가루","baseAmount":20.0},{"name":"땅콩분태","baseAmount":40.0},{"name":"들깨가루","baseAmount":20.0}]},
{"name":"꼬막(문어)샐러드","baseName":"다진마늘","baseAmount":150,"unit":"g","items":[{"name":"고추가루","baseAmount":20.0},{"name":"백설탕","baseAmount":20.0},{"name":"통깨","baseAmount":20.0},{"name":"참기름","baseAmount":80.0},{"name":"해선간장","baseAmount":60.0},{"name":"연두(순)","baseAmount":30.0}]}
]}"""

    // ---------------- Tier 1: 직접 방송 탭 ----------------

    private fun buildSay(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(28))
            clipToPadding = false
        }

        val card = UiKit.card(this)
        card.addView(UiKit.text(this, "직접 음성 방송", 17f, UiColors.TEXT_PRIMARY, bold = true))
        card.addView(
            UiKit.text(this, "주방 스피커(홈미니)와 직원 폰으로 음성 안내를 보냅니다.", 13f, UiColors.TEXT_SECONDARY).apply {
                setPadding(0, dp(4), 0, dp(12))
            }
        )

        sayInput = UiKit.inputField(
            ctx = this,
            hintStr = "주방으로 전달할 안내 문구를 입력하세요",
            singleLine = false,
            minLinesCount = 3
        )
        card.addView(sayInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        card.addView(
            UiKit.text(this, "보낼 대상", 13f, UiColors.TEXT_SECONDARY, bold = true).apply {
                setPadding(0, dp(16), 0, dp(8))
            }
        )
        var targetIdx = 0 // 0=both, 1=mini, 2=phones
        val targetSeg = UiKit.SegmentedControl(this, listOf("전체", "홈미니", "직원 폰"), initialIndex = 0, heightDp = 44) {
            targetIdx = it
        }
        card.addView(targetSeg, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        card.addView(
            UiKit.button(this, "방송 보내기", UiKit.ButtonStyle.PRIMARY, iconRes = R.drawable.ic_send) {
                val t = sayInput.text.toString().trim()
                if (t.isEmpty()) return@button toast("보낼 문구를 입력해 주세요")
                val to = when (targetIdx) {
                    1 -> "mini"
                    2 -> "phones"
                    else -> "both"
                }
                val base = AlertService.baseUrl(prefs)
                if (!connected() || base.isEmpty()) {
                    return@button toast("포스기와 연결된 뒤에 보낼 수 있습니다")
                }
                thread {
                    val ok = runCatching {
                        http("POST", "$base/api/say?text=" + URLEncoder.encode(t, "UTF-8") + "&to=" + to)
                        true
                    }.getOrDefault(false)
                    handler.post {
                        toast(if (ok) "보냄: $t" else "보내기 실패")
                        if (ok) {
                            sayInput.setText("")
                            pushRecentBroadcast(t)
                        }
                    }
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(16)
                }
            }
        )
        col.addView(card)

        // 최근 보낸 방송 (인메모리 세션 히스토리)
        recentSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(18)
            }
        }
        recentSection.addView(
            UiKit.text(this, "최근 보낸 방송 · 탭해서 다시 입력", 13f, UiColors.TEXT_SECONDARY, bold = true).apply {
                setPadding(dp(4), 0, 0, dp(8))
            }
        )
        recentChipsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        recentSection.addView(recentChipsBox)
        col.addView(recentSection)

        return ScrollView(this).apply {
            isFillViewport = true
            addView(col)
        }
    }

    private fun pushRecentBroadcast(msg: String) {
        recentBroadcasts.remove(msg)
        recentBroadcasts.addFirst(msg)
        while (recentBroadcasts.size > 5) recentBroadcasts.removeLast()
        renderRecentBroadcasts()
    }

    private fun renderRecentBroadcasts() {
        recentChipsBox.removeAllViews()
        if (recentBroadcasts.isEmpty()) {
            recentSection.visibility = View.GONE
            return
        }
        recentSection.visibility = View.VISIBLE
        recentBroadcasts.forEach { msg ->
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(44)
                setPadding(dp(14), dp(10), dp(12), dp(10))
                background = UiKit.rippleBg(UiColors.BG_SURFACE, UiColors.BORDER_SUBTLE, dp(1), dpF(14f), UiColors.RIPPLE_LIGHT)
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
                addView(UiKit.iconView(this@MainActivity, R.drawable.ic_volume, 16, UiColors.PRIMARY).apply {
                    (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(10)
                })
                addView(UiKit.text(this@MainActivity, msg, 14f, UiColors.TEXT_PRIMARY).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(UiKit.text(this@MainActivity, "입력", 12f, UiColors.PRIMARY, bold = true).apply {
                    setPadding(dp(8), 0, 0, 0)
                })
                setOnClickListener {
                    sayInput.setText(msg)
                    sayInput.setSelection(msg.length)
                }
            }
            recentChipsBox.addView(chip)
        }
    }

    // ---------------- 설정 화면 (Tier 2 + Tier 3 접힘 아코디언) ----------------

    private fun buildSettings(): View {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiColors.BG_CANVAS)
        }

        // 설정 전용 상단 앱바
        val barWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiColors.BG_SURFACE)
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(10), dp(8), dp(12), dp(8))
        }
        bar.addView(UiKit.iconButton(this, R.drawable.ic_back, "돌아가기", UiColors.TEXT_PRIMARY) {
            showSettings(false)
        })
        bar.addView(UiKit.text(this, "설정", 19.5f, UiColors.TEXT_PRIMARY, bold = true).apply {
            setPadding(dp(6), 0, 0, 0)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        barWrap.addView(bar)
        barWrap.addView(View(this).apply {
            setBackgroundColor(UiColors.BORDER_SUBTLE)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1))
        })
        outer.addView(barWrap)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(32))
            clipToPadding = false
        }

        // ---- 초기 설정 체크리스트 카드 (미완료 시에만 노출) ----
        setupCard = UiKit.card(this, fill = UiColors.PRIMARY_SOFT_BG, stroke = UiColors.PRIMARY_LIGHT, strokeDp = 1.5f).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(14)
            }
        }
        setupCard.addView(UiKit.text(this, "처음 한 번만 설정해 주세요", 16.5f, UiColors.PRIMARY_PRESSED, bold = true))
        setupCard.addView(
            UiKit.text(this, "화면이 꺼져 있어도 주문 알림이 끊기지 않도록 아래 항목을 확인해 주세요.", 13f, UiColors.TEXT_SECONDARY).apply {
                setPadding(0, dp(4), 0, dp(12))
                setLineSpacing(0f, 1.3f)
            }
        )

        setupNotifBadge = UiKit.badge(this, "필요", UiColors.WARNING_SOFT_BG, UiColors.WARNING_TEXT, UiColors.WARNING_BORDER)
        setupBatBadge = UiKit.badge(this, "필요", UiColors.WARNING_SOFT_BG, UiColors.WARNING_TEXT, UiColors.WARNING_BORDER)

        fun setupItemRow(title: String, badge: TextView?, btnLabel: String, onClick: () -> Unit): LinearLayout {
            return LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, dp(6))
                addView(UiKit.text(this@MainActivity, title, 14.5f, UiColors.TEXT_PRIMARY, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                if (badge != null) {
                    addView(badge, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(8) })
                }
                addView(UiKit.button(this@MainActivity, btnLabel, UiKit.ButtonStyle.OUTLINE, minHeightDp = 38, textSizeSp = 13f, onClick = onClick))
            }
        }
        setupCard.addView(setupItemRow("1. 알림 권한 허용", setupNotifBadge, "허용") {
            if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            else toast("이 기기는 따로 허용할 필요 없습니다")
        })
        setupCard.addView(setupItemRow("2. 배터리 제한 없음", setupBatBadge, "열기") {
            toast("배터리 → '제한 없음'을 골라 주세요")
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        })
        setupCard.addView(setupItemRow("3. 이어폰 소리 확인", null, "시험") { soundCheck() })
        setupCard.addView(
            UiKit.button(this, "설정 완료하고 시작하기", UiKit.ButtonStyle.PRIMARY) {
                prefs.setupDone = true
                showSettings(false)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(12)
                }
            }
        )
        col.addView(setupCard)

        // ---- Tier 2: 카드 1 — 주방 방송 옵션 ----
        col.addView(sectionLabel("방송 옵션"))
        val optCard = UiKit.card(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(14)
            }
        }
        val swRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
        }
        val swTextCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        swTextCol.addView(UiKit.text(this, "신규주문 메뉴 축약 읽기", 15.5f, UiColors.TEXT_PRIMARY, bold = true))
        swTextCol.addView(UiKit.text(this, "긴 메뉴명을 짧은 약어로 빠르게 안내 (예: 초, 초, 한미)", 12.5f, UiColors.TEXT_SECONDARY).apply {
            setPadding(0, dp(2), dp(8), 0)
        })
        swRow.addView(swTextCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        menuSwitch = UiKit.styledSwitch(this).apply {
            setOnClickListener {
                val on = isChecked
                val base = AlertService.baseUrl(prefs)
                if (base.isEmpty()) {
                    isChecked = !on
                    return@setOnClickListener toast("포스기와 연결된 뒤에 바꿀 수 있습니다")
                }
                thread {
                    val ok = runCatching {
                        JSONObject(http("POST", "$base/api/announce/menu?on=${if (on) 1 else 0}")).optBoolean("ok")
                    }.getOrDefault(false)
                    handler.post {
                        if (!ok) {
                            isChecked = !on
                            toast("변경 실패")
                        } else {
                            toast(if (on) "신규주문 메뉴 읽기 켜짐" else "신규주문 메뉴 읽기 꺼짐")
                        }
                    }
                }
            }
        }
        swRow.addView(menuSwitch)
        optCard.addView(swRow)
        col.addView(optCard)

        // ---- Tier 2: 카드 2 — 목소리 · 알림음 (아코디언 접힘) ----
        val voiceAccordion = UiKit.accordionSection(
            ctx = this,
            title = "목소리 · 알림음",
            subtitle = "AI 여성 음성, 알림음 스타일, 폰 음성 속도",
            iconRes = R.drawable.ic_volume,
            initiallyExpanded = false
        ) { voiceCard ->

        // 1) 목소리 모드 토글: 고급 AI 여성 음성(자동) vs 폰 기본 음성만
        voiceCard.addView(UiKit.text(this, "음성 모드", 14.5f, UiColors.TEXT_PRIMARY, bold = true))
        voiceCard.addView(
            UiKit.text(this, "자동 모드는 고급 AI 여성 음성을 우선 사용하고, 연결 불가 시 폰 음성으로 즉시 전환합니다.", 12f, UiColors.TEXT_SECONDARY).apply {
                setPadding(0, dp(3), 0, dp(10))
                setLineSpacing(0f, 1.25f)
            }
        )
        val presetWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (prefs.ttsMode == "auto") View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            }
        }
        val modeSeg = UiKit.SegmentedControl(
            ctx = this,
            labels = listOf("고급 AI 여성 음성 (자동)", "폰 기본 음성만"),
            initialIndex = if (prefs.ttsMode == "device") 1 else 0,
            heightDp = 44
        ) { idx ->
            prefs.ttsMode = if (idx == 1) "device" else "auto"
            presetWrap.visibility = if (prefs.ttsMode == "auto") View.VISIBLE else View.GONE
        }
        voiceCard.addView(modeSeg, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 2) 고급 AI 보이스 프리셋 2×2 칩 (F3 / F1 / F4 / F5)
        presetWrap.addView(UiKit.text(this, "고급 보이스 프리셋", 13.5f, UiColors.TEXT_SECONDARY, bold = true).apply {
            setPadding(0, 0, 0, dp(8))
        })
        val presets = listOf(
            "F3" to "F3 · 아나운서",
            "F1" to "F1 · 차분함",
            "F4" to "F4 · 또렷함",
            "F5" to "F5 · 부드러움"
        )
        val presetViews = linkedMapOf<String, TextView>()
        fun renderPresetChips() {
            val cur = prefs.ttsVoicePreset
            presetViews.forEach { (code, tv) ->
                val active = code == cur
                tv.setTextColor(if (active) UiColors.PRIMARY_PRESSED else UiColors.TEXT_SECONDARY)
                tv.typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                tv.background = UiKit.rippleBg(
                    fill = if (active) UiColors.PRIMARY_SOFT_BG else UiColors.BG_SUBTLE,
                    stroke = if (active) UiColors.PRIMARY else Color.TRANSPARENT,
                    strokePx = if (active) dpF(1.5f).toInt().coerceAtLeast(1) else 0,
                    radiusPx = dpF(12f),
                    rippleColor = UiColors.RIPPLE_LIGHT
                )
            }
        }
        for (rowIdx in 0..1) {
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (rowIdx > 0) topMargin = dp(8)
                }
            }
            for (colIdx in 0..1) {
                val (code, label) = presets[rowIdx * 2 + colIdx]
                val chip = TextView(this).apply {
                    text = label
                    textSize = 13.5f
                    gravity = Gravity.CENTER
                    minimumHeight = dp(42)
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        prefs.ttsVoicePreset = code
                        renderPresetChips()
                    }
                }
                presetViews[code] = chip
                r.addView(chip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (colIdx > 0) leftMargin = dp(8)
                })
            }
            presetWrap.addView(r)
        }
        renderPresetChips()
        voiceCard.addView(presetWrap)

        voiceCard.addView(UiKit.divider(this, marginV = 14))

        // 3) 알림음 스타일 선택 (고급 벨 / 기존 실로폰 / 끔)
        voiceCard.addView(UiKit.text(this, "알림음 스타일", 14.5f, UiColors.TEXT_PRIMARY, bold = true).apply {
            setPadding(0, 0, 0, dp(8))
        })
        val chimeIdx = when (prefs.chimeStyle) {
            "xylophone" -> 1
            "off" -> 2
            else -> 0
        }
        val chimeSeg = UiKit.SegmentedControl(
            ctx = this,
            labels = listOf("고급 벨", "기존 실로폰", "끔"),
            initialIndex = chimeIdx,
            heightDp = 44
        ) { idx ->
            prefs.chimeStyle = when (idx) {
                1 -> "xylophone"
                2 -> "off"
                else -> "luxury"
            }
        }
        voiceCard.addView(chimeSeg, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        voiceCard.addView(
            UiKit.button(this, "현재 목소리 · 알림음 미리 듣기", UiKit.ButtonStyle.TONAL_PRIMARY, iconRes = R.drawable.ic_volume, minHeightDp = 46, textSizeSp = 14f) {
                AlertService.instance?.speak("신규주문, 제육 2개 추가") ?: toast("먼저 알림을 켜 주세요")
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(12)
                }
            }
        )

        voiceCard.addView(UiKit.divider(this, marginV = 14))

        // 4) 폰 기본 음성 (폴백) 세부 설정
        voiceCard.addView(UiKit.text(this, "폰 기본 음성 · 폴백 설정", 13.5f, UiColors.TEXT_SECONDARY, bold = true))
        voiceText = UiKit.text(this, "", 13f, UiColors.TEXT_MUTED).apply {
            setPadding(0, dp(4), 0, 0)
        }
        voiceCard.addView(voiceText)

        val vBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        }
        vBtnRow.addView(
            UiKit.button(this, "음성 엔진", UiKit.ButtonStyle.SECONDARY, minHeightDp = 44, textSizeSp = 13.5f) { pickEngine() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        vBtnRow.addView(
            UiKit.button(this, "목소리 선택", UiKit.ButtonStyle.SECONDARY, minHeightDp = 44, textSizeSp = 13.5f) { pickVoice() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(8) }
        )
        voiceCard.addView(vBtnRow)

        val rateHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(14)
            }
        }
        rateHeader.addView(UiKit.text(this, "폰 음성 속도", 14.5f, UiColors.TEXT_PRIMARY, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        rateText = UiKit.badge(this, "", UiColors.PRIMARY_SOFT_BG, UiColors.PRIMARY_PRESSED, UiColors.PRIMARY_LIGHT)
        rateHeader.addView(rateText)
        voiceCard.addView(rateHeader)

        val rateBar = UiKit.styledSeekBar(this, maxVal = 15, initialProgress = ((prefs.rate - 0.5f) * 10).toInt().coerceIn(0, 15)).apply {
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, v: Int, fromUser: Boolean) {
                    if (fromUser) {
                        prefs.rate = 0.5f + v / 10f
                        refresh()
                    }
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        voiceCard.addView(rateBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })
        }
        voiceAccordion.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(14)
        }
        col.addView(voiceAccordion)

        // ---- Tier 3: 접기/펼치기 아코디언 (기본 접힘) ----
        val advanced = UiKit.accordionSection(
            ctx = this,
            title = "고급 · 연결 및 기기 설정",
            subtitle = "LTE 외부 접속, 권한 확인, 포스기 재검색, 업데이트",
            iconRes = R.drawable.ic_settings,
            initiallyExpanded = false
        ) { body ->
            // 0. 사장님 전용 알림 (호출 · AI 보고)
            val ownerRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val ownerTxt = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            ownerTxt.addView(UiKit.text(this, "사장님 전용 알림 듣기", 14.5f, UiColors.TEXT_PRIMARY, bold = true))
            ownerTxt.addView(
                UiKit.text(this, "켜면 사장님 호출·AI 작업 보고까지 모두 듣습니다. 직원 폰은 꺼 두세요.", 12f, UiColors.TEXT_SECONDARY).apply {
                    setPadding(0, dp(2), dp(8), 0)
                    setLineSpacing(0f, 1.2f)
                }
            )
            ownerRow.addView(ownerTxt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            ownerRow.addView(
                android.widget.Switch(this).apply {
                    isChecked = prefs.ownerMode
                    setOnCheckedChangeListener { _, checked ->
                        prefs.ownerMode = checked
                        toast(if (checked) "사장님 전용 알림 켜짐" else "주방 알림만 듣기")
                    }
                }
            )
            body.addView(ownerRow)
            body.addView(UiKit.divider(this, marginV = 14))

            // 1. 외부(LTE) 접속
            body.addView(UiKit.text(this, "외부(LTE) 접속", 14.5f, UiColors.TEXT_PRIMARY, bold = true))
            body.addView(
                UiKit.text(this, "매장 Wi-Fi가 잡히지 않을 때 공유기 외부 주소로 자동 전환합니다.", 12.5f, UiColors.TEXT_SECONDARY).apply {
                    setPadding(0, dp(3), 0, dp(10))
                }
            )
            val extHostEd = UiKit.inputField(this, hintStr = "예: taekchonee.iptime.org", initial = prefs.extHost)
            val extPortEd = UiKit.inputField(
                this,
                hintStr = "포트",
                initial = if (prefs.extPort > 0) prefs.extPort.toString() else "",
                inputTypeFlags = InputType.TYPE_CLASS_NUMBER
            )
            val extRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            extRow.addView(extHostEd, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2.1f))
            extRow.addView(extPortEd, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(8) })
            body.addView(extRow)
            body.addView(
                UiKit.button(this, "LTE 접속 주소 저장", UiKit.ButtonStyle.SECONDARY, minHeightDp = 46) {
                    prefs.extHost = extHostEd.text.toString().trim()
                    prefs.extPort = extPortEd.text.toString().trim().toIntOrNull() ?: 0
                    prefs.activeBase = ""
                    AlertService.instance?.wake()
                    toast(if (prefs.extHost.isNotEmpty() && prefs.extPort > 0) "저장됨 (${prefs.extHost}:${prefs.extPort})" else "LTE 접속 사용 안 함")
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(10)
                    }
                }
            )

            body.addView(UiKit.divider(this, marginV = 16))

            // 2. 권한 · 배터리 다시 확인
            body.addView(UiKit.text(this, "기기 권한 · 절전 설정", 14.5f, UiColors.TEXT_PRIMARY, bold = true))
            val permRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(8)
                }
            }
            permRow.addView(
                UiKit.button(this, "알림 허용", UiKit.ButtonStyle.OUTLINE, minHeightDp = 44, textSizeSp = 13.5f) {
                    if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
                    else toast("이 폰은 따로 허용할 필요 없습니다")
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            permRow.addView(
                UiKit.button(this, "배터리 '제한 없음'", UiKit.ButtonStyle.OUTLINE, minHeightDp = 44, textSizeSp = 13.5f) {
                    toast("배터리 → '제한 없음'을 골라 주세요")
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(8) }
            )
            body.addView(permRow)
            body.addView(
                UiKit.text(this, "삼성 폰: 배터리 → '제한 없음'으로 설정해야 화면이 꺼져도 계속 알림을 받습니다.", 12f, UiColors.TEXT_MUTED).apply {
                    setPadding(0, dp(6), 0, 0)
                    setLineSpacing(0f, 1.3f)
                }
            )

            body.addView(UiKit.divider(this, marginV = 16))

            // 3. 포스기 재검색 & 앱 업데이트
            body.addView(UiKit.text(this, "연결 및 앱 관리", 14.5f, UiColors.TEXT_PRIMARY, bold = true))
            val appRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(8)
                }
            }
            appRow.addView(
                UiKit.button(this, "포스기 다시 찾기", UiKit.ButtonStyle.OUTLINE, minHeightDp = 44, textSizeSp = 13.5f) {
                    prefs.host = ""
                    AlertService.instance?.wake()
                    toast("포스기를 다시 찾습니다")
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )
            appRow.addView(
                UiKit.button(this, "앱 업데이트", UiKit.ButtonStyle.OUTLINE, minHeightDp = 44, textSizeSp = 13.5f) {
                    runUpdate()
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(8) }
            )
            body.addView(appRow)

            val verName = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrDefault("?")
            body.addView(UiKit.text(this, "앱 버전 v$verName", 12f, UiColors.TEXT_MUTED).apply {
                setPadding(0, dp(8), 0, 0)
            })

            body.addView(UiKit.divider(this, marginV = 16))

            // 4. 앱 안내 & 개인정보 보호 요약
            val infoBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = UiKit.roundedBg(UiColors.BG_INPUT, UiColors.BORDER_SUBTLE, dp(1), dpF(14f))
            }
            infoBox.addView(UiKit.text(this, "개인정보 및 앱 안내", 13.5f, UiColors.TEXT_PRIMARY, bold = true))
            infoBox.addView(
                UiKit.text(
                    this,
                    "• 매장 포스기의 주방 안내와 국·공기밥 남은 양만 받아 음성으로 읽어 줍니다.\n" +
                        "• 안내할 때만 다른 앱 소리를 잠깐 멈추고 끝나면 원래대로 돌아갑니다.\n" +
                        "• 연락처·사진·위치·마이크·카메라 등 개인 정보 권한을 일절 요구하지 않으며, 매장 포스기 외에는 어떤 정보도 전송하지 않습니다.",
                    12.5f,
                    UiColors.TEXT_SECONDARY
                ).apply {
                    setPadding(0, dp(6), 0, 0)
                    setLineSpacing(0f, 1.35f)
                }
            )
            body.addView(infoBox)
        }
        col.addView(advanced)

        outer.addView(
            ScrollView(this).apply {
                isFillViewport = true
                addView(col)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        return outer
    }

    private fun sectionLabel(str: String) = UiKit.text(this, str, 13f, UiColors.TEXT_SECONDARY, bold = true).apply {
        letterSpacing = 0.03f
        setPadding(dp(4), 0, 0, dp(8))
    }

    private fun refreshSetupCard() {
        val show = needsSetup()
        setupCard.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) return
        val nOk = hasNotificationPermission()
        setupNotifBadge.text = if (nOk) "완료" else "필요"
        setupNotifBadge.setTextColor(if (nOk) UiColors.SUCCESS_TEXT else UiColors.WARNING_TEXT)
        setupNotifBadge.background = UiKit.roundedBg(
            if (nOk) UiColors.SUCCESS_SOFT_BG else UiColors.WARNING_SOFT_BG,
            if (nOk) UiColors.PRIMARY_LIGHT else UiColors.WARNING_BORDER,
            dp(1),
            dpF(999f)
        )
        val bOk = isBatteryUnrestricted()
        setupBatBadge.text = if (bOk) "완료" else "필요"
        setupBatBadge.setTextColor(if (bOk) UiColors.SUCCESS_TEXT else UiColors.WARNING_TEXT)
        setupBatBadge.background = UiKit.roundedBg(
            if (bOk) UiColors.SUCCESS_SOFT_BG else UiColors.WARNING_SOFT_BG,
            if (bOk) UiColors.PRIMARY_LIGHT else UiColors.WARNING_BORDER,
            dp(1),
            dpF(999f)
        )
    }

    // ---------------- 알림 토글 · 소리 확인 · 상태 갱신 ----------------

    private fun toggleBell() {
        if (prefs.on) {
            if (isFinishing || isDestroyed) return
            AlertDialog.Builder(this).setTitle("주방 알림 끄기")
                .setMessage("알림을 끄면 주문 방송과 국/밥 알림도 함께 멈춥니다. 끌까요?")
                .setPositiveButton("끄기") { _, _ ->
                    prefs.on = false
                    AlertService.stop(this)
                    toast("알림 끔 (포스기 연결도 끊음)")
                    lastSoup = ""
                    loadSoup()
                    refresh()
                }
                .setNegativeButton("유지", null)
                .show()
        } else {
            prefs.on = true
            startAlerts()
            toast("알림 켬")
            lastSoup = ""
            loadSoup()
            refresh()
        }
    }

    private fun formatMiyeokLeft(endAt: Long): String {
        val sec = ((endAt - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
        return "끓이는 중 · %02d:%02d".format(sec / 60L, sec % 60L)
    }

    private fun soundCheck() {
        val issues = mutableListOf<String>()
        if (!prefs.on) issues += "• 상단 종 버튼(주방 알림)이 꺼져 있습니다"
        if (!hasNotificationPermission()) issues += "• 알림 권한이 허용되지 않았습니다"
        if (!isBatteryUnrestricted()) issues += "• 배터리 사용이 '제한 없음'이 아닙니다"
        val s = AlertService.instance
        if (s == null || !s.isTtsReady()) issues += "• 폰 음성 엔진이 아직 준비되지 않았습니다"
        val base = AlertService.baseUrl(prefs)
        if (!connected() || base.isEmpty()) {
            issues += "• 포스기와 연결되지 않았습니다"
            if (!isFinishing && !isDestroyed) {
                AlertDialog.Builder(this)
                    .setTitle("연결 점검 결과")
                    .setMessage("아래 항목을 확인해 주세요:\n\n" + issues.joinToString("\n"))
                    .setPositiveButton("확인", null)
                    .show()
            }
            return
        }
        toast("연결 상태를 확인하는 중...")
        thread {
            val soupOk = runCatching { http("GET", "$base/api/soup").isNotEmpty() }.getOrDefault(false)
            val ttsOk = runCatching {
                val c = (URL("$base/api/tts?text=" + URLEncoder.encode("테스트", "UTF-8") + "&voice=${prefs.ttsVoicePreset}").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"; connectTimeout = 1500; readTimeout = 2500
                }
                try { c.responseCode == 200 } finally { c.disconnect() }
            }.getOrDefault(false)
            if (!soupOk) issues += "• 포스기 응답(/api/soup)이 없습니다"
            if (!ttsOk) issues += "• AI 음성 서버(/api/tts)가 응답하지 않습니다"
            if (issues.isEmpty()) {
                val ok = runCatching {
                    http("POST", "$base/api/say?text=" + URLEncoder.encode("연결 확인 완료. 알림을 받을 준비가 되었습니다.", "UTF-8") + "&to=both")
                    true
                }.getOrDefault(false)
                handler.post {
                    if (ok) toast("연결 확인 완료 · 홈미니와 폰에서 소리를 확인하세요")
                    else toast("방송 전송에 실패했습니다")
                }
            } else {
                handler.post {
                    if (!isFinishing && !isDestroyed) {
                        AlertDialog.Builder(this)
                            .setTitle("연결 점검 결과")
                            .setMessage("아래 항목을 확인해 주세요:\n\n" + issues.joinToString("\n"))
                            .setPositiveButton("확인", null)
                            .show()
                    }
                }
            }
        }
    }

    private fun startAlerts() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        AlertService.start(this)
    }

    private fun refresh() {
        val s = AlertService.status
        when {
            !prefs.on -> {
                statusPill.setState("꺼짐", UiColors.TEXT_MUTED, UiColors.BG_SUBTLE, UiColors.TEXT_SECONDARY)
                UiKit.updateIconButton(bellBtn, R.drawable.ic_bell_off, UiColors.TEXT_MUTED, UiColors.BG_SUBTLE, desc = "알림 꺼짐 · 눌러서 켜기")
            }
            s.contains("받는 중") && s.contains("LTE") -> {
                statusPill.setState("LTE", UiColors.LTE_DOT, UiColors.LTE_SOFT_BG, UiColors.LTE_TEXT)
                UiKit.updateIconButton(bellBtn, R.drawable.ic_bell, UiColors.PRIMARY, UiColors.SUCCESS_SOFT_BG, UiColors.PRIMARY_LIGHT, desc = s)
            }
            s.contains("받는 중") -> {
                statusPill.setState("Wi-Fi", UiColors.SUCCESS, UiColors.SUCCESS_SOFT_BG, UiColors.SUCCESS_TEXT)
                UiKit.updateIconButton(bellBtn, R.drawable.ic_bell, UiColors.PRIMARY, UiColors.SUCCESS_SOFT_BG, UiColors.PRIMARY_LIGHT, desc = s)
            }
            s.contains("찾는 중") || s.contains("시작") -> {
                statusPill.setState("검색 중", UiColors.WARNING, UiColors.WARNING_SOFT_BG, UiColors.WARNING_TEXT)
                UiKit.updateIconButton(bellBtn, R.drawable.ic_bell, UiColors.WARNING_TEXT, UiColors.WARNING_SOFT_BG, UiColors.WARNING_BORDER, desc = s)
            }
            else -> {
                statusPill.setState("대기", UiColors.WARNING, UiColors.WARNING_SOFT_BG, UiColors.WARNING_TEXT)
                UiKit.updateIconButton(bellBtn, R.drawable.ic_bell, UiColors.WARNING_TEXT, UiColors.WARNING_SOFT_BG, UiColors.WARNING_BORDER, desc = s)
            }
        }
        voiceText.text = "엔진: " + prefs.engine.ifEmpty { "폰 기본값" } + "  ·  목소리: " + prefs.voice.ifEmpty { "기본 한국어" }
        rateText.text = "%.1f배".format(Locale.US, prefs.rate)
        miyeokTimerView?.let { tv ->
            if (miyeokEndAt > System.currentTimeMillis()) {
                tv.visibility = View.VISIBLE
                tv.text = formatMiyeokLeft(miyeokEndAt)
            } else {
                tv.visibility = View.GONE
            }
        }
        if (showingSettings) refreshSetupCard()
    }

    private fun pickEngine() {
        var t: TextToSpeech? = null
        t = TextToSpeech(this) {
            val engines = t?.engines.orEmpty()
            t?.shutdown()
            val names = listOf("폰 기본값") + engines.map { it.label }
            if (isFinishing || isDestroyed) return@TextToSpeech
            AlertDialog.Builder(this).setTitle("음성 엔진").setItems(names.toTypedArray()) { _, i ->
                prefs.engine = if (i == 0) "" else engines[i - 1].name
                prefs.voice = ""
                AlertService.instance?.initTts()
                refresh()
            }.show()
        }
    }

    private fun pickVoice() {
        var t: TextToSpeech? = null
        t = TextToSpeech(this, {
            val voices = t?.voices.orEmpty().filter { it.locale.language == Locale.KOREAN.language }.sortedBy { it.name }
            t?.shutdown()
            if (isFinishing || isDestroyed) return@TextToSpeech
            if (voices.isEmpty()) {
                toast("한국어 목소리가 없습니다. 음성 엔진 설정에서 한국어 음성을 내려받아 주세요")
                return@TextToSpeech
            }
            val names = listOf("기본 한국어") + voices.map { it.name + if (it.isNetworkConnectionRequired) " (인터넷 필요)" else "" }
            AlertDialog.Builder(this).setTitle("목소리").setItems(names.toTypedArray()) { _, i ->
                prefs.voice = if (i == 0) "" else voices[i - 1].name
                AlertService.instance?.initTts()
                refresh()
            }.show()
        }, prefs.engine.ifEmpty { null })
    }

    private fun runUpdate() {
        val u = Updater(this, "staff-alert.apk")
        toast("새 버전 확인 중…")
        u.check { latest, cur ->
            if (latest == null) toast("업데이트 확인 실패 (인터넷 연결 확인)")
            else if (latest <= cur) toast("최신 버전입니다 (버전 $cur)")
            else u.install { toast(it) }
        }
    }

    /** 모던 바텀시트: 메뉴 축약어 편집 */
    private fun editMenuShorts() {
        val base = AlertService.baseUrl(prefs)
        if (base.isEmpty()) return toast("포스기와 연결된 뒤에 바꿀 수 있습니다")
        thread {
            val res = runCatching { JSONObject(http("GET", "$base/api/announce/shorts")).optJSONObject("shorts") }.getOrNull()
            handler.post {
                if (isFinishing || isDestroyed) return@post
                if (res == null) return@post toast("포스기에서 축약어를 불러오지 못했습니다")
                val defaults = linkedMapOf(
                    "초당순두부" to "초", "짬뽕순두부" to "짬", "제육불고기" to "제",
                    "한우미역국" to "한미", "전복미역국" to "전미", "황태해장국" to "황태",
                    "열무비빔국수" to "열무", "손두부김치" to "손두부김치"
                )
                res.keys().forEach { k -> defaults[k] = res.optString(k, defaults[k] ?: "") }

                UiKit.showBottomSheet(
                    act = this,
                    title = "메뉴 축약어 설정",
                    subtitle = "메뉴 이름이 포함되면 아래 축약어로 읽습니다 (빈 칸이면 기본 첫 글자)",
                    scrollable = true
                ) { body, dialog ->
                    val edits = linkedMapOf<String, EditText>()
                    defaults.forEach { (menu, shortVal) ->
                        val r = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(0, dp(5), 0, dp(5))
                        }
                        r.addView(UiKit.text(this, menu, 14.5f, UiColors.TEXT_PRIMARY, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                        val ed = UiKit.inputField(this, hintStr = "축약어", initial = shortVal)
                        edits[menu] = ed
                        r.addView(ed, LinearLayout.LayoutParams(dp(128), ViewGroup.LayoutParams.WRAP_CONTENT))
                        body.addView(r)
                    }

                    val actRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            topMargin = dp(16)
                        }
                    }
                    actRow.addView(
                        UiKit.button(this, "취소", UiKit.ButtonStyle.OUTLINE, minHeightDp = 48) { dialog.dismiss() },
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    )
                    actRow.addView(
                        UiKit.button(this, "저장하기", UiKit.ButtonStyle.PRIMARY, minHeightDp = 48) {
                            val out = JSONObject()
                            edits.forEach { (k, ed) ->
                                val v = ed.text.toString().trim()
                                if (v.isNotEmpty()) out.put(k, v)
                            }
                            dialog.dismiss()
                            thread {
                                val ok = runCatching {
                                    JSONObject(http("POST", "$base/api/announce/shorts?data=" + URLEncoder.encode(out.toString(), "UTF-8"))).optBoolean("ok")
                                }.getOrDefault(false)
                                handler.post { toast(if (ok) "축약어가 저장되었습니다" else "저장 실패") }
                            }
                        },
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.5f).apply { leftMargin = dp(10) }
                    )
                    body.addView(actRow)
                }
            }
        }
    }

    private fun http(method: String, url: String): String = (URL(url).openConnection() as HttpURLConnection).run {
        requestMethod = method
        connectTimeout = 2000
        readTimeout = 4000
        try {
            if (responseCode != 200) throw IllegalStateException("응답 $responseCode")
            inputStream.bufferedReader().readText()
        } finally {
            disconnect()
        }
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_LONG).show()
}

/** 폰을 켜거나 앱이 업데이트되면 다시 시작 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (Prefs(c).on) runCatching { AlertService.start(c) }
    }
}

/** 칩이 가로 폭을 넘으면 자동으로 다음 줄로 내려가는 심플 FlowLayout */
class FlowBox(ctx: Context, private val hGap: Int, private val vGap: Int) : ViewGroup(ctx) {
    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val maxW = MeasureSpec.getSize(wSpec)
        var x = 0; var y = 0; var rowH = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == View.GONE) continue
            measureChild(c, MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.AT_MOST), hSpec)
            val cw = c.measuredWidth; val ch = c.measuredHeight
            if (x > 0 && x + cw > maxW) {
                x = 0; y += rowH + vGap; rowH = 0
            }
            x += cw + hGap
            if (ch > rowH) rowH = ch
        }
        setMeasuredDimension(maxW, (y + rowH).coerceAtLeast(0))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val maxW = r - l
        var x = 0; var y = 0; var rowH = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == View.GONE) continue
            val cw = c.measuredWidth; val ch = c.measuredHeight
            if (x > 0 && x + cw > maxW) {
                x = 0; y += rowH + vGap; rowH = 0
            }
            c.layout(x, y, x + cw, y + ch)
            x += cw + hGap
            if (ch > rowH) rowH = ch
        }
    }
}
