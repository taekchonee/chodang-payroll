package com.chodang.kds

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * 주방 태블릿(KDS) 직통 TTS 수신·재생기.
 * - 포스기 /api/announce?since=... 를 롱폴링으로 받아 미디어 스트림(STREAM_MUSIC)으로 재생
 * - 블루투스 스피커(홈미니)로 연결 시 태블릿 알림음과 무관하게 방송만 선명하게 출력
 * - 1순위: 포스기 /api/tts (Supertonic 3 여성 음성), 2순위: 안드로이드 내장 TTS 폴백
 */
class KdsAnnouncer(private val ctx: Context, private val port: Int = 8080) {

    @Volatile private var running = false
    @Volatile private var currentHost: String? = null
    @Volatile private var speechRate: Float = 1.2f
    private val queue = LinkedBlockingQueue<String>()
    private val ttsLock = Any()
    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    @Volatile private var ttsInitLatch = CountDownLatch(1)
    @Volatile private var lastSpokeAt = 0L
    @Volatile private var loggedServerTtsUnavailable = false

    private val audioManager by lazy { ctx.applicationContext.getSystemService(AudioManager::class.java) }
    private val navAttrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    fun start(host: String) {
        currentHost = host
        if (running) return
        running = true
        initTts()
        thread(isDaemon = true, name = "kds-announce-poll") { pollLoop() }
        thread(isDaemon = true, name = "kds-announce-play") { playLoop() }
    }

    fun stop() {
        running = false
        queue.clear()
        synchronized(ttsLock) {
            runCatching { tts?.stop(); tts?.shutdown() }
            tts = null
            ttsReady = false
        }
    }

    private fun initTts() {
        synchronized(ttsLock) {
            runCatching { tts?.stop(); tts?.shutdown() }
            tts = null
            ttsReady = false
            val latch = CountDownLatch(1)
            ttsInitLatch = latch
            runCatching {
                var engineRef: TextToSpeech? = null
                engineRef = TextToSpeech(ctx.applicationContext) { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        val e = engineRef ?: tts
                        val langRc = runCatching { e?.setLanguage(Locale.KOREAN) }.getOrNull()
                        runCatching { e?.setAudioAttributes(navAttrs) }
                        runCatching { e?.setSpeechRate(speechRate.coerceIn(0.5f, 2.0f)) }
                        ttsReady = true
                        val vol = runCatching {
                            "${audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)}/${audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}"
                        }.getOrDefault("?")
                        sendLog("내장 TTS 준비 완료 (lang=$langRc, 미디어음량=$vol)")
                    } else {
                        ttsReady = false
                        sendLog("내장 TTS 초기화 실패 (status=$status)")
                    }
                    latch.countDown()
                }
                tts = engineRef
            }.onFailure {
                sendLog("내장 TTS 생성 예외: ${it.message}")
                latch.countDown()
            }
        }
    }

    private fun pollLoop() {
        var lastId = -1L
        while (running) {
            val h = currentHost
            if (h == null) {
                Thread.sleep(1000)
                continue
            }
            try {
                val url = URL("http://$h:$port/api/announce?since=$lastId")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 3000
                    readTimeout = 28_000
                }
                if (conn.responseCode == 200) {
                    val body = conn.inputStream.bufferedReader().readText()
                    conn.disconnect()
                    val obj = JSONObject(body)
                    if (obj.has("rate")) {
                        val r = obj.optDouble("rate", speechRate.toDouble()).toFloat()
                        if (r in 0.5f..2.0f) speechRate = r
                    }
                    val nextId = if (obj.has("seq")) obj.optLong("seq", lastId) else obj.optLong("last", lastId)
                    val arr = obj.optJSONArray("items")
                    if (lastId >= 0 && arr != null) {
                        for (i in 0 until arr.length()) {
                            val item = arr.optJSONObject(i) ?: continue
                            val target = item.optString("target", "all")
                            if (target == "owner" || target == "phones") continue
                            val text = item.optString("text").trim()
                            if (text.isNotEmpty() && queue.size < 10) {
                                queue.offer(text)
                            }
                        }
                    }
                    lastId = nextId
                } else {
                    conn.disconnect()
                    Thread.sleep(2000)
                }
            } catch (_: Exception) {
                Thread.sleep(2000)
            }
        }
    }

    private fun playLoop() {
        var activeFocus: AudioFocusRequest? = null
        var hasFocus = false
        while (running) {
            val text = try {
                queue.poll(if (hasFocus) 350 else 1000, TimeUnit.MILLISECONDS)
            } catch (_: Exception) { null }
            if (text == null) {
                if (hasFocus) {
                    abandonFocus(activeFocus)
                    activeFocus = null
                    hasFocus = false
                }
                continue
            }
            if (!hasFocus) {
                activeFocus = requestFocus()
                hasFocus = true
                // 재생 중인 미디어가 완전히 일시정지되고 블루투스 스피커가 깨어날 여유 확보
                if (System.currentTimeMillis() - lastSpokeAt > 5_000L) {
                    wakeBluetoothStream()
                } else {
                    runCatching { Thread.sleep(150) }
                }
            }
            if (isOrderAnnouncement(text)) {
                playOrderChime()
            }
            val played = playViaServerTts(text)
            if (!played) {
                playViaLocalTts(text)
            }
            lastSpokeAt = System.currentTimeMillis()
        }
        if (hasFocus) {
            abandonFocus(activeFocus)
        }
    }

    private fun requestFocus(): AudioFocusRequest? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= 26) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(navAttrs)
                    .build()
                audioManager.requestAudioFocus(req)
                req
            } else {
                @Suppress("DEPRECATION")
                audioManager.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                null
            }
        }.getOrNull()
    }

    private fun abandonFocus(req: AudioFocusRequest?) {
        runCatching {
            if (Build.VERSION.SDK_INT >= 26) {
                req?.let { audioManager.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(null)
            }
        }
    }

    /** 블루투스 A2DP 스피커 절전 해제용 극미세 신호 (0.28초, 청감상 무음) */
    private fun wakeBluetoothStream() {
        runCatching {
            val sampleRate = 22050
            val count = (sampleRate * 0.28).toInt()
            val pcm = ShortArray(count) { i ->
                (Math.sin(2.0 * Math.PI * 200.0 * i / sampleRate) * 0.002 * Short.MAX_VALUE).toInt().toShort()
            }
            val track = AudioTrack.Builder()
                .setAudioAttributes(navAttrs)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.size * 2)
                .build()
            track.write(pcm, 0, pcm.size)
            track.play()
            Thread.sleep(280)
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    private fun isOrderAnnouncement(text: String): Boolean =
        text.startsWith("신규주문") || text.startsWith("추가주문") || text.startsWith("메뉴변경")

    /** 주문 방송 직전 재생하는 부드러운 2음 차임 (단독 오디오 포커스 안에서 TTS와 충돌 없이 순차 재생) */
    private fun playOrderChime() {
        runCatching {
            val sampleRate = 22050
            val note1Samples = (sampleRate * 0.11).toInt()
            val note2Samples = (sampleRate * 0.15).toInt()
            val total = note1Samples + note2Samples
            val pcm = ShortArray(total) { i ->
                val isFirst = i < note1Samples
                val localIdx = if (isFirst) i else i - note1Samples
                val localLen = if (isFirst) note1Samples else note2Samples
                val freq = if (isFirst) 659.25 else 880.0
                val attack = (localIdx / (sampleRate * 0.012)).coerceAtMost(1.0)
                val decay = Math.exp(-3.2 * localIdx / localLen)
                val v = Math.sin(2.0 * Math.PI * freq * localIdx / sampleRate) * attack * decay * 0.28
                (v * Short.MAX_VALUE).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
            val track = AudioTrack.Builder()
                .setAudioAttributes(navAttrs)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.size * 2)
                .build()
            track.write(pcm, 0, pcm.size)
            track.play()
            Thread.sleep(275)
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    private fun playViaServerTts(text: String): Boolean {
        val h = currentHost ?: return false
        var tmpFile: File? = null
        return try {
            val q = URLEncoder.encode(text, "UTF-8")
            val url = URL("http://$h:$port/api/tts?voice=F3&text=$q")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 2500
                readTimeout = 6000
            }
            val code = conn.responseCode
            if (code != 200) {
                conn.disconnect()
                if (!loggedServerTtsUnavailable) {
                    loggedServerTtsUnavailable = true
                    sendLog("서버 TTS 응답 $code → 내장 TTS로 전환")
                }
                return false
            }
            loggedServerTtsUnavailable = false
            tmpFile = File.createTempFile("kds_tts_", ".wav", ctx.cacheDir)
            conn.inputStream.use { inp -> tmpFile.outputStream().use { out -> inp.copyTo(out) } }
            conn.disconnect()
            if (tmpFile.length() < 100) return false

            val rate = speechRate.coerceIn(0.5f, 2.0f)
            val useSpeed = abs(rate - 1.0f) >= 0.05f
            if (playMediaFile(tmpFile, rate, useSpeed)) {
                return true
            }
            // 일부 태블릿은 WAV 배속(playbackParams)을 지원하지 않아 오류 발생 → 1.0x로 1회 재시도
            if (useSpeed) {
                sendLog("서버 TTS 배속 재생 실패 → 1.0x 재시도")
                if (playMediaFile(tmpFile, 1.0f, false)) {
                    return true
                }
            }
            false
        } catch (e: Exception) {
            sendLog("서버 TTS 예외(${e.message}) → 내장 TTS 폴백")
            false
        } finally {
            runCatching { tmpFile?.delete() }
        }
    }

    private fun playMediaFile(file: File, rate: Float, applySpeed: Boolean): Boolean {
        val latch = CountDownLatch(1)
        val completed = AtomicBoolean(false)
        val failed = AtomicBoolean(false)
        var mp: MediaPlayer? = null
        return try {
            mp = MediaPlayer().apply {
                setAudioAttributes(navAttrs)
                setDataSource(file.absolutePath)
                setOnCompletionListener {
                    completed.set(true)
                    latch.countDown()
                }
                setOnErrorListener { _, what, extra ->
                    failed.set(true)
                    sendLog("MediaPlayer 오류 (what=$what, extra=$extra)")
                    latch.countDown()
                    true
                }
                prepare()
                start()
                if (applySpeed) {
                    runCatching { playbackParams = playbackParams.setSpeed(rate) }
                }
            }
            latch.await(20, TimeUnit.SECONDS)
            completed.get() && !failed.get()
        } catch (e: Exception) {
            sendLog("MediaPlayer 예외: ${e.message}")
            false
        } finally {
            runCatching { mp?.stop() }
            runCatching { mp?.release() }
        }
    }

    private fun playViaLocalTts(text: String) {
        if (!ttsReady || tts == null) {
            initTts()
            runCatching { ttsInitLatch.await(2500, TimeUnit.MILLISECONDS) }
        }
        val engine = tts
        if (!ttsReady || engine == null) {
            sendLog("내장 TTS 재생 불가(초기화 안됨): $text")
            return
        }
        val latch = CountDownLatch(1)
        val uttId = "kds_${System.currentTimeMillis()}"
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { if (id == uttId) latch.countDown() }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) {
                if (id == uttId) {
                    sendLog("내장 TTS 재생 오류")
                    latch.countDown()
                }
            }
            override fun onError(id: String?, errorCode: Int) {
                if (id == uttId) {
                    sendLog("내장 TTS 재생 오류(code=$errorCode)")
                    latch.countDown()
                }
            }
        })
        val params = Bundle().apply {
            putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
        }
        runCatching { engine.setAudioAttributes(navAttrs) }
        engine.setSpeechRate(speechRate.coerceIn(0.5f, 2.0f))
        val rc = engine.speak(text, TextToSpeech.QUEUE_FLUSH, params, uttId)
        if (rc != TextToSpeech.SUCCESS) {
            sendLog("내장 TTS speak 실패(rc=$rc) → 재초기화")
            initTts()
            return
        }
        latch.await(15, TimeUnit.SECONDS)
    }

    private fun sendLog(msg: String) {
        val h = currentHost ?: return
        thread(isDaemon = true) {
            runCatching {
                val q = URLEncoder.encode(msg, "UTF-8")
                (URL("http://$h:$port/api/log?app=kds&msg=$q").openConnection() as HttpURLConnection).run {
                    requestMethod = "POST"
                    connectTimeout = 1000
                    readTimeout = 1500
                    responseCode
                    disconnect()
                }
            }
        }
    }
}
