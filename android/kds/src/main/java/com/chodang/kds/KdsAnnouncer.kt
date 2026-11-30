package com.chodang.kds

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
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
import kotlin.concurrent.thread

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
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false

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
        runCatching { tts?.stop(); tts?.shutdown() }
        tts = null
        ttsReady = false
    }

    private fun initTts() {
        runCatching {
            tts = TextToSpeech(ctx.applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    tts?.language = Locale.KOREAN
                    tts?.setSpeechRate(speechRate)
                    ttsReady = true
                }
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
                            if (item.optString("target") == "owner") continue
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
        while (running) {
            val text = try { queue.poll(1, TimeUnit.SECONDS) } catch (_: Exception) { null } ?: continue
            val played = playViaServerTts(text)
            if (!played) playViaLocalTts(text)
        }
    }

    private fun playViaServerTts(text: String): Boolean {
        val h = currentHost ?: return false
        var tmpFile: File? = null
        return try {
            val q = URLEncoder.encode(text, "UTF-8")
            val url = URL("http://$h:$port/api/tts?voice=F3&text=$q")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 3000
                readTimeout = 8000
            }
            if (conn.responseCode != 200) {
                conn.disconnect()
                return false
            }
            tmpFile = File.createTempFile("kds_tts_", ".wav", ctx.cacheDir)
            conn.inputStream.use { inp -> tmpFile.outputStream().use { out -> inp.copyTo(out) } }
            conn.disconnect()
            if (tmpFile.length() < 100) return false

            val latch = CountDownLatch(1)
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(tmpFile.absolutePath)
                setOnCompletionListener { latch.countDown() }
                setOnErrorListener { _, _, _ -> latch.countDown(); true }
                prepare()
                val rate = speechRate.coerceIn(0.5f, 2.0f)
                runCatching { playbackParams = playbackParams.setSpeed(rate) }
                if (!isPlaying) start()
            }
            latch.await(20, TimeUnit.SECONDS)
            runCatching { mp.release() }
            true
        } catch (_: Exception) {
            false
        } finally {
            runCatching { tmpFile?.delete() }
        }
    }

    private fun playViaLocalTts(text: String) {
        val engine = tts
        if (!ttsReady || engine == null) return
        val latch = CountDownLatch(1)
        val uttId = "kds_${System.currentTimeMillis()}"
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { if (id == uttId) latch.countDown() }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) { if (id == uttId) latch.countDown() }
        })
        val params = Bundle().apply {
            putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
        }
        engine.setSpeechRate(speechRate.coerceIn(0.5f, 2.0f))
        engine.speak(text, TextToSpeech.QUEUE_FLUSH, params, uttId)
        latch.await(15, TimeUnit.SECONDS)
    }
}
