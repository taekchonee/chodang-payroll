package com.chodang.staff

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * 매장 와이파이에서 포스기(서빙 표시 앱)의 방송 문장을 기다렸다가 폰 자체 음성으로 읽습니다.
 * - 매장 와이파이가 아니면 아무것도 하지 않고 기다림 (와이파이가 바뀔 때만 다시 확인)
 * - 포스기에 '기다리는 요청'을 걸어 두는 방식이라 평소엔 폰이 거의 쉼
 */
class AlertService : Service() {

    companion object {
        const val PORT = 8080
        private const val CH = "alert"
        @Volatile var status = "꺼짐"; private set
        @Volatile var instance: AlertService? = null; private set

        fun start(ctx: Context) {
            val i = Intent(ctx, AlertService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }
        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, AlertService::class.java)) }

        fun baseUrl(prefs: Prefs): String = prefs.activeBase.ifEmpty {
            if (prefs.host.isNotEmpty()) "http://${prefs.host}:$PORT"
            else if (prefs.extHost.isNotBlank() && prefs.extPort > 0) "http://${prefs.extHost.trim()}:${prefs.extPort}"
            else ""
        }
    }

    private val lock = Object()
    @Volatile private var running = false
    private lateinit var prefs: Prefs
    private lateinit var cm: ConnectivityManager
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false

    private val netCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = wake()
        override fun onLost(network: Network) = wake()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = Prefs(this)
        cm = getSystemService(ConnectivityManager::class.java)
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel(CH, "주방 알림 상태", NotificationManager.IMPORTANCE_LOW))
        val n = notification("시작하는 중…")
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(1, n)
        cm.registerDefaultNetworkCallback(netCallback)
        initTts()
        running = true
        thread(name = "alert-loop", isDaemon = true) { loop() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int { wake(); return START_STICKY }

    override fun onDestroy() {
        running = false
        wake()
        runCatching { cm.unregisterNetworkCallback(netCallback) }
        tts?.shutdown()
        instance = null
        status = "꺼짐"
        super.onDestroy()
    }

    fun wake() = synchronized(lock) { lock.notifyAll() }
    private fun sleep(ms: Long) = synchronized(lock) { if (running) lock.wait(ms) }

    // ---------------- 음성 ----------------

    fun initTts() {
        ttsReady = false
        tts?.shutdown()
        val engine = prefs.engine.ifEmpty { null }
        tts = TextToSpeech(this, { ok ->
            if (ok == TextToSpeech.SUCCESS) {
                val t = tts ?: return@TextToSpeech
                t.language = Locale.KOREAN
                t.voices?.firstOrNull { it.name == prefs.voice }?.let { t.voice = it }
                t.setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) { if (id == null || id == currentUtteranceId) afterSpeak() }
                    @Deprecated("Deprecated in Java") override fun onError(id: String?) { if (id == null || id == currentUtteranceId) afterSpeak() }
                })
                ttsReady = true
                sendLog("TTS 준비 완료")
            } else {
                sendLog("TTS 초기화 실패 ($ok)")
            }
        }, engine)
    }

    private var focus: AudioFocusRequest? = null
    private val navAttrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val speakQueue = ArrayDeque<String>()
    private var speaking = false
    @Volatile private var currentUtteranceId: String? = null
    private var ttsErrors = 0
    private val speakWatchdog = Runnable {
        if (speaking) {
            currentUtteranceId = null
            drainSpeak()
        }
    }

    fun isTtsReady(): Boolean = tts != null && ttsReady

    /**
     * 다른 소리(유튜브 등)를 잠깐 멈추고 → 짧은 멜로디(쉬고 있던 블루투스 이어폰을 깨워 첫 글자 씹힘 방지)
     * → 안내 읽기 → 끝나면 다른 소리 원래대로. 여러 문장이 와도 하나씩 순서대로 읽음.
     */
    fun speak(text: String) {
        main.post {
            if (tts == null || !ttsReady) return@post
            speakQueue.addLast(text)
            if (!speaking) drainSpeak()
        }
    }

    private fun drainSpeak() {
        main.removeCallbacks(speakWatchdog)
        val t = tts
        if (t == null || !ttsReady || speakQueue.isEmpty()) {
            speaking = false
            currentUtteranceId = null
            releaseFocus()
            return
        }
        speaking = true
        val next = speakQueue.removeFirst()
        val am = getSystemService(AudioManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && focus == null) {
            focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE).setAudioAttributes(navAttrs).build()
            am.requestAudioFocus(focus!!)
        }
        val chimeMs = playChime()
        main.postDelayed(speakWatchdog, chimeMs + 15_000L)
        main.postDelayed({
            if (!running) { main.removeCallbacks(speakWatchdog); speaking = false; currentUtteranceId = null; releaseFocus(); return@postDelayed }
            t.setSpeechRate(prefs.rate)
            val uid = "a" + System.nanoTime()
            currentUtteranceId = uid
            val rc = t.speak(next, TextToSpeech.QUEUE_FLUSH, null, uid)
            if (rc != TextToSpeech.SUCCESS) {
                ttsErrors++
                if (ttsErrors >= 2) { ttsErrors = 0; initTts() }
                afterSpeak()
            } else {
                ttsErrors = 0
            }
        }, chimeMs + 120L)
    }

    private fun releaseFocus() {
        val am = getSystemService(AudioManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            focus?.let { runCatching { am.abandonAudioFocusRequest(it) } }
            focus = null
        }
    }

    /**
     * 안내 앞 짧은 멜로디 (안내와 같은 소리 경로) — 재생 길이(ms) 반환
     * 0.4초: 거의 안 들리는 소리로 쉬고 있던 블루투스 이어폰을 먼저 깨움
     * 이어서: 도-미-솔-도 실로폰 느낌의 부드러운 화음(귀를 찌르지 않게 중간 음역, 천천히 사라짐)
     */
    private fun playChime(): Long {
        val rate = 44100
        val lead = 0.40
        val notes = listOf(523.25, 659.25, 783.99, 1046.50)   // C5 E5 G5 C6
        val step = 0.16
        val ring = 0.75
        val total = ((lead + step * (notes.size - 1) + ring) * rate).toInt()
        val buf = DoubleArray(total)
        // 깨우기용: 아주 작은 소리(사람 귀엔 거의 안 들림)
        for (i in 0 until (lead * rate).toInt()) buf[i] = Math.sin(2 * Math.PI * 200 * i / rate) * 0.002
        notes.forEachIndexed { k, f ->
            val start = ((lead + step * k) * rate).toInt()
            val n = (ring * rate).toInt()
            for (i in 0 until n) {
                val t = i.toDouble() / rate
                val env = minOf(1.0, t / 0.008) * Math.exp(-t * 5.0)      // 톡 치고 천천히 사라짐
                val v = Math.sin(2 * Math.PI * f * t) + 0.25 * Math.sin(4 * Math.PI * f * t) + 0.08 * Math.sin(6 * Math.PI * f * t)
                if (start + i < total) buf[start + i] += v * env * (if (k == notes.size - 1) 0.30 else 0.24)
            }
        }
        val pcm = ShortArray(total) { (buf[it].coerceIn(-1.0, 1.0) * Short.MAX_VALUE).toInt().toShort() }
        return runCatching {
            val track = android.media.AudioTrack.Builder()
                .setAudioAttributes(navAttrs)
                .setAudioFormat(android.media.AudioFormat.Builder().setSampleRate(rate)
                    .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(android.media.AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.size * 2).build()
            track.write(pcm, 0, pcm.size)
            track.play()
            val ms = total * 1000L / rate
            main.postDelayed({ runCatching { track.release() } }, ms + 500)
            ms
        }.getOrDefault(0L)
    }

    private fun afterSpeak() {
        main.post {
            main.removeCallbacks(speakWatchdog)
            currentUtteranceId = null
            drainSpeak()
        }
    }

    // ---------------- 포스기 기다리기 (와이파이 우선 → LTE 자동 전환) ----------------

    private fun loop() {
        var since = -1L
        var fails = 0
        var backoffMs = 15_000L
        var lastOkAt = 0L
        while (running) {
            val prefix = wifiPrefix()
            var base: String? = null
            var viaLte = false
            if (prefix != null) {
                val host = prefs.host.takeIf { it.isNotEmpty() && it.startsWith("$prefix.") && aliveBase("http://$it:$PORT") } ?: find(prefix)
                if (host != null) {
                    prefs.host = host
                    base = "http://$host:$PORT"
                }
            }
            if (base == null && hasNetwork() && prefs.extHost.isNotBlank() && prefs.extPort > 0) {
                val ext = "http://${prefs.extHost.trim()}:${prefs.extPort}"
                if (aliveBase(ext)) { base = ext; viaLte = true }
            }
            if (base == null) {
                prefs.activeBase = ""
                since = -1L
                set("포스기 대기 중 (와이파이·LTE)")
                sleep(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(120_000L)
                continue
            }
            if (lastOkAt > 0L && System.currentTimeMillis() - lastOkAt > 90_000L) since = -1L
            prefs.activeBase = base
            backoffMs = 15_000L
            set(if (viaLte) "주방 알림 받는 중 (LTE)" else "주방 알림 받는 중")
            try {
                val j = get("$base/api/announce?since=$since", 35_000)
                val seq = j.optLong("seq", since)
                val items = j.optJSONArray("items")
                if (since >= 0 && items != null) {
                    if (items.length() > 8) {
                        sendLog("밀린 방송 ${items.length()}건 건너뜀")
                    } else {
                        for (i in 0 until items.length()) {
                            val txt = items.getJSONObject(i).getString("text")
                            speak(txt)
                            sendLog("방송 읽음: $txt")
                        }
                    }
                }
                since = seq
                fails = 0
                lastOkAt = System.currentTimeMillis()
            } catch (e: Exception) {
                fails++
                if (fails == 3) sendLog("연결 끊김 (${e.message ?: "오류"})")
                if (fails >= 3) {
                    if (!viaLte) prefs.host = ""
                    prefs.activeBase = ""
                    since = -1L
                    fails = 0
                }
                sleep(5_000)
            }
        }
    }

    private fun hasNetwork(): Boolean {
        val n = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(n) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /** 지금 와이파이에 붙어 있으면 그 주소 앞 3자리 (예: 192.168.0) */
    private fun wifiPrefix(): String? {
        val n = cm.activeNetwork ?: return null
        val caps = cm.getNetworkCapabilities(n) ?: return null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null
        return cm.getLinkProperties(n)?.linkAddresses?.map { it.address }
            ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress?.substringBeforeLast('.')
    }

    private fun find(prefix: String): String? {
        set("포스기 찾는 중…")
        val found = AtomicReference<String?>(null)
        val pool = Executors.newFixedThreadPool(32)
        (1..254).forEach { i -> pool.execute { if (found.get() == null && aliveBase("http://$prefix.$i:$PORT")) found.compareAndSet(null, "$prefix.$i") } }
        pool.shutdown()
        pool.awaitTermination(15, TimeUnit.SECONDS)
        pool.shutdownNow()
        return found.get()
    }

    private fun aliveBase(base: String) = runCatching {
        val j = get("$base/api/announce?since=-1", 1500)
        j.has("seq") && j.has("items")
    }.getOrDefault(false)

    private fun get(url: String, readMs: Int): JSONObject = (URL(url).openConnection() as HttpURLConnection).run {
        connectTimeout = 800; readTimeout = readMs
        try { JSONObject(inputStream.bufferedReader().readText()) } finally { disconnect() }
    }

    // ---------------- 알림창 ----------------

    private fun set(s: String) {
        if (s == status) return
        status = s
        sendLog("상태: $s")
        getSystemService(NotificationManager::class.java).notify(1, notification(s))
    }

    private fun sendLog(text: String) {
        val b = baseUrl(prefs).ifEmpty { return }
        thread(isDaemon = true) {
            runCatching {
                val q = java.net.URLEncoder.encode(text, "UTF-8")
                (URL("$b/api/log?app=staff&msg=$q").openConnection() as HttpURLConnection).run {
                    requestMethod = "POST"; connectTimeout = 1000; readTimeout = 1500
                    responseCode; disconnect()
                }
            }
        }
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CH) else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setSmallIcon(android.R.drawable.ic_lock_idle_alarm).setContentTitle("주방 알림")
            .setContentText(text).setOngoing(true).setContentIntent(open).build()
    }
}

/** 설정 (이 폰 안에만 저장) */
class Prefs(ctx: Context) {
    private val p = ctx.getSharedPreferences("staff", Context.MODE_PRIVATE)
    var on: Boolean get() = p.getBoolean("on", true); set(v) = p.edit().putBoolean("on", v).apply()
    var host: String get() = p.getString("host", "") ?: ""; set(v) = p.edit().putString("host", v).apply()
    var extHost: String get() = p.getString("extHost", "taekchonee.iptime.org") ?: "taekchonee.iptime.org"; set(v) = p.edit().putString("extHost", v.trim()).apply()
    var extPort: Int get() = p.getInt("extPort", 8080); set(v) = p.edit().putInt("extPort", v).apply()
    var activeBase: String get() = p.getString("activeBase", "") ?: ""; set(v) = p.edit().putString("activeBase", v).apply()
    var engine: String get() = p.getString("engine", "") ?: ""; set(v) = p.edit().putString("engine", v).apply()
    var voice: String get() = p.getString("voice", "") ?: ""; set(v) = p.edit().putString("voice", v).apply()
    var rate: Float get() = p.getFloat("rate", 1.1f); set(v) = p.edit().putFloat("rate", v).apply()
    /** 설정 화면에서 '확인 완료'를 한 번 눌렀는지 */
    var setupDone: Boolean get() = p.getBoolean("setupDone", false); set(v) = p.edit().putBoolean("setupDone", v).apply()
}
