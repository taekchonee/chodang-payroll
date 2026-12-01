package com.chodang.staff

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.KeyEvent
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.sin

/**
 * TWS 이어폰 음성 명령 컨트롤러 (방식 B · MediaSession 다음 곡/이전 곡 가로채기).
 * - 서버(홀) 모드: 자연어 주문 입력 → 축약어 복창 → 확정 시 포스기 유휴 자동입력 (/api/voice_order)
 * - 주방(직원/사장) 모드(이어폰 명령 ON 시): 자연어 조리완료(전체/특정메뉴 제외/특정메뉴만) → 축약어 복창 → 확정 시 KDS 조리완료 & 서버 알림 (/api/cook_voice)
 */
class VoiceOrderController(
    private val ctx: Context,
    private val prefs: Prefs,
    private val speakFn: (String) -> Unit,
    private val stopSpeakFn: () -> Unit,
    private val logFn: (String) -> Unit,
    private val onStateChanged: (StateInfo) -> Unit = {}
) {
    enum class State { IDLE, LISTENING, CONFIRMING, SENDING }

    data class StateInfo(
        val state: State,
        val statusText: String,
        val pendingSummary: String = ""
    )

    private sealed class PendingAction {
        data class Order(val order: VoiceOrderParser.ParsedOrder) : PendingAction()
        data class Cook(val cook: VoiceOrderParser.ParsedCook) : PendingAction()
    }

    private val main = Handler(Looper.getMainLooper())
    private val am = ctx.getSystemService(AudioManager::class.java)
    private var mediaSession: MediaSession? = null
    private var recognizer: SpeechRecognizer? = null

    @Volatile var state: State = State.IDLE
        private set
    @Volatile var lastInfo: StateInfo = StateInfo(State.IDLE, "대기 중 · 이어폰 두번(다음 곡)으로 음성 명령")
        private set

    private var pendingAction: PendingAction? = null
    private var lastKeyAt = 0L
    private var scoActive = false

    private val confirmTimeout = Runnable {
        if (state == State.CONFIRMING) {
            pendingAction = null
            setState(State.IDLE, "시간 초과로 음성 명령을 취소했습니다")
            speakFn("시간이 지나 취소했습니다.")
            logFn("음성명령: 확인 시간 초과 취소")
        }
    }

    private val listenTimeout = Runnable {
        if (state == State.LISTENING) {
            cleanupRecognition()
            setState(State.IDLE, "음성 입력 시간이 초과되었습니다")
            speakFn("음성이 들리지 않아 취소했습니다.")
        }
    }

    fun hasMicPermission(): Boolean =
        ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** 서버 모드이거나, 주방/사장 모드에서 '이어폰 음성 명령'을 켠 경우에만 MediaSession 활성화 */
    fun syncActivation() {
        main.post {
            if (prefs.on && prefs.isVoiceCmdActive) activateMediaSession()
            else deactivateMediaSession()
        }
    }

    fun destroy() {
        main.post {
            cancelInternal(silent = true)
            deactivateMediaSession()
        }
    }

    /** 화면 버튼이나 이어폰 '다음 곡' 탭으로 호출 */
    fun onNextAction() {
        main.post {
            when (state) {
                State.IDLE -> startListening()
                State.CONFIRMING -> confirmPending()
                State.LISTENING -> runCatching { recognizer?.stopListening() }
                State.SENDING -> {}
            }
        }
    }

    /** 화면 버튼이나 이어폰 '이전 곡' 탭으로 호출 */
    fun onPrevAction() {
        main.post {
            when (state) {
                State.LISTENING, State.CONFIRMING -> cancelInternal(silent = false)
                else -> {}
            }
        }
    }

    private fun setState(next: State, text: String, summary: String = "") {
        state = next
        val info = StateInfo(next, text, summary)
        lastInfo = info
        onStateChanged(info)
    }

    private fun activateMediaSession() {
        if (mediaSession != null) return
        val session = MediaSession(ctx, "ChodangServerVoice").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    val ke = if (Build.VERSION.SDK_INT >= 33) {
                        mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                    } ?: return super.onMediaButtonEvent(mediaButtonIntent)
                    if (ke.action != KeyEvent.ACTION_DOWN) return true
                    return handleMediaKey(ke.keyCode)
                }

                override fun onSkipToNext() {
                    handleMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
                }

                override fun onSkipToPrevious() {
                    handleMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                }
            }, main)

            val pb = PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or
                        PlaybackState.ACTION_PAUSE or
                        PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_SKIP_TO_NEXT or
                        PlaybackState.ACTION_SKIP_TO_PREVIOUS
                )
                .setState(PlaybackState.STATE_PLAYING, 0L, 1.0f)
                .build()
            setPlaybackState(pb)
            isActive = true
        }
        mediaSession = session
        playSilentPulse()
        logFn("음성명령 MediaSession 활성화 (${prefs.role})")
        setState(State.IDLE, "대기 중 · 이어폰 두번(다음 곡)으로 음성 명령")
    }

    private fun deactivateMediaSession() {
        val s = mediaSession ?: return
        runCatching {
            s.isActive = false
            s.release()
        }
        mediaSession = null
        cancelInternal(silent = true)
    }

    private fun handleMediaKey(keyCode: Int): Boolean {
        if (!prefs.isVoiceCmdActive) return false
        val now = System.currentTimeMillis()
        if (now - lastKeyAt < 500L) return true
        lastKeyAt = now
        return when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                onNextAction()
                true
            }
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                onPrevAction()
                true
            }
            else -> false
        }
    }

    private fun startListening() {
        if (!hasMicPermission()) {
            setState(State.IDLE, "마이크 권한이 필요합니다 (설정에서 허용)")
            speakFn("마이크 권한이 필요합니다. 앱 설정에서 허용해 주세요.")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
            setState(State.IDLE, "이 기기에서 음성 인식을 사용할 수 없습니다")
            speakFn("이 기기에서 음성 인식을 사용할 수 없습니다.")
            return
        }
        if (AlertService.baseUrl(prefs).isEmpty()) {
            setState(State.IDLE, "포스기 연결이 끊겨 있습니다")
            speakFn("포스기 연결을 먼저 확인해 주세요.")
            return
        }

        stopSpeakFn()
        main.removeCallbacks(confirmTimeout)
        main.removeCallbacks(listenTimeout)
        pendingAction = null
        setState(State.LISTENING, "이어폰 마이크 연결 중… 말씀해 주세요")

        val btUsed = startBluetoothMic()
        val delayMs = if (btUsed) 480L else 120L
        main.postDelayed({
            if (state != State.LISTENING) return@postDelayed
            playCueTone(high = true)
            main.postDelayed({
                if (state != State.LISTENING) return@postDelayed
                beginSpeechRecognizer()
            }, 140L)
        }, delayMs)
        main.postDelayed(listenTimeout, 12_000L)
    }

    private fun beginSpeechRecognizer() {
        runCatching { recognizer?.destroy() }
        val sr = SpeechRecognizer.createSpeechRecognizer(ctx)
        recognizer = sr
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                val hint = if (prefs.isServerMode) {
                    "듣는 중… (예: 3번 테이블 짬뽕 하나 초당 둘)"
                } else {
                    "듣는 중… (예: 3번 다 나갔어 / 3번 손두부김치만 빼고 다 나갔어)"
                }
                setState(State.LISTENING, hint)
            }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                setState(State.LISTENING, "음성 해석 중…")
            }
            override fun onError(error: Int) {
                if (state != State.LISTENING) return
                cleanupRecognition()
                val msg = when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "음성을 못 들었습니다. 다시 두번 눌러 말씀해 주세요."
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "마이크 권한이 필요합니다."
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "음성 인식 네트워크 오류입니다. 다시 시도해 주세요."
                    else -> "음성 인식에 실패했습니다. 다시 시도해 주세요."
                }
                logFn("음성인식 오류($error)")
                setState(State.IDLE, msg)
                speakFn(msg)
            }
            override fun onResults(results: Bundle?) {
                if (state != State.LISTENING) return
                cleanupRecognition()
                val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                if (list.isEmpty()) {
                    setState(State.IDLE, "인식된 문장이 없습니다")
                    speakFn("음성을 못 들었습니다. 다시 시도해 주세요.")
                    return
                }
                logFn("음성인식 후보(${prefs.role}): ${list.take(3).joinToString(" / ")}")
                var parsedAction: PendingAction? = null
                var firstErr = "명령을 이해하지 못했습니다."
                for (cand in list.take(4)) {
                    when (val cmd = VoiceOrderParser.parseForRole(prefs.role, cand)) {
                        is VoiceOrderParser.VoiceCommand.Order -> {
                            parsedAction = PendingAction.Order(cmd.order)
                            break
                        }
                        is VoiceOrderParser.VoiceCommand.Cook -> {
                            parsedAction = PendingAction.Cook(cmd.cook)
                            break
                        }
                        is VoiceOrderParser.VoiceCommand.Error -> {
                            if (cand == list.first()) firstErr = cmd.message
                        }
                    }
                }
                if (parsedAction == null) {
                    setState(State.IDLE, "인식 실패: ${list.first()}")
                    speakFn(firstErr)
                    return
                }
                pendingAction = parsedAction
                val (spoken, short) = when (parsedAction) {
                    is PendingAction.Order -> parsedAction.order.spokenSummary() to parsedAction.order.shortSummary()
                    is PendingAction.Cook -> parsedAction.cook.spokenSummary() to parsedAction.cook.shortSummary()
                }
                setState(State.CONFIRMING, "확인 대기 · 맞으면 두번(다음 곡), 취소는 세번(이전 곡)", short)
                main.removeCallbacks(confirmTimeout)
                main.postDelayed(confirmTimeout, 15_000L)
                speakFn("$spoken. 맞으면 두번, 취소는 세번을 누르세요.")
            }
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 4)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1600L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
        }
        runCatching { sr.startListening(intent) }.onFailure { e ->
            cleanupRecognition()
            logFn("음성인식 시작 실패: ${e.message}")
            setState(State.IDLE, "음성 인식을 시작하지 못했습니다")
            speakFn("음성 인식을 시작하지 못했습니다.")
        }
    }

    private fun confirmPending() {
        val action = pendingAction ?: return
        pendingAction = null
        main.removeCallbacks(confirmTimeout)
        stopSpeakFn()

        val base = AlertService.baseUrl(prefs).trimEnd('/')
        if (base.isEmpty()) {
            setState(State.IDLE, "포스기 연결 없음")
            speakFn("포스기 연결이 끊겨 전송하지 못했습니다.")
            return
        }

        when (action) {
            is PendingAction.Order -> sendOrderToPos(base, action.order)
            is PendingAction.Cook -> sendCookToPos(base, action.cook)
        }
    }

    private fun sendOrderToPos(base: String, order: VoiceOrderParser.ParsedOrder) {
        setState(State.SENDING, "포스기로 주문 전송 중…", order.shortSummary())
        thread(name = "voice-order-send", isDaemon = true) {
            val res = postJsonData("$base/api/voice_order", order.toJson().toString())
            main.post {
                if (res != null && res.first in 200..299) {
                    val j = runCatching { JSONObject(res.second) }.getOrNull()
                    val ok = j?.optBoolean("ok", false) == true
                    val idle = j?.optBoolean("idle", true) == true
                    if (ok) {
                        logFn("음성주문 전송 성공: ${order.shortSummary()} (idle=$idle)")
                        setState(State.IDLE, "전송 완료: ${order.shortSummary()}")
                        val msg = if (idle) {
                            "${order.shortTable()} 주문 입력합니다."
                        } else {
                            "${order.shortTable()} 주문 접수. 포스 비면 자동 입력됩니다."
                        }
                        speakFn(msg)
                    } else {
                        val reason = j?.optString("error", "접수 거부").orEmpty()
                        logFn("음성주문 거부: $reason")
                        setState(State.IDLE, "전송 실패: $reason")
                        speakFn("주문을 접수하지 못했습니다. $reason")
                    }
                } else {
                    logFn("음성주문 전송 실패: ${res?.first ?: "연결오류"}")
                    setState(State.IDLE, "포스기 전송 실패")
                    speakFn("포스기 전송에 실패했습니다. 연결을 확인해 주세요.")
                }
            }
        }
    }

    private fun sendCookToPos(base: String, cook: VoiceOrderParser.ParsedCook) {
        setState(State.SENDING, "조리완료 처리 중…", cook.shortSummary())
        thread(name = "voice-cook-send", isDaemon = true) {
            val res = postJsonData("$base/api/cook_voice", cook.toJson().toString())
            main.post {
                if (res != null && res.first in 200..299) {
                    val j = runCatching { JSONObject(res.second) }.getOrNull()
                    val ok = j?.optBoolean("ok", false) == true
                    if (ok) {
                        val partial = j?.optBoolean("partial", false) == true
                        val rem = j?.optString("remaining", "").orEmpty()
                        logFn("음성 조리완료 성공: ${cook.shortSummary()} (남음=$rem)")
                        setState(State.IDLE, "완료 처리됨: ${cook.shortSummary()}")
                        val msg = if (partial && rem.isNotEmpty()) {
                            "${cook.shortTable()} 부분 완료. $rem 남았습니다."
                        } else {
                            "${cook.shortTable()} 조리완료 처리했습니다."
                        }
                        speakFn(msg)
                    } else {
                        val reason = j?.optString("error", "처리 실패").orEmpty()
                        logFn("음성 조리완료 실패: $reason")
                        setState(State.IDLE, "완료 실패: $reason")
                        speakFn("${cook.shortTable()} 처리 실패. $reason")
                    }
                } else {
                    logFn("음성 조리완료 전송 실패: ${res?.first ?: "연결오류"}")
                    setState(State.IDLE, "포스기 전송 실패")
                    speakFn("포스기 전송에 실패했습니다. 연결을 확인해 주세요.")
                }
            }
        }
    }

    private fun postJsonData(endpoint: String, json: String): Pair<Int, String>? = runCatching {
        val enc = URLEncoder.encode(json, "UTF-8")
        val conn = (URL("$endpoint?data=$enc").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 4000
            readTimeout = 5000
        }
        try {
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.readText().orEmpty()
            code to body
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    private fun cancelInternal(silent: Boolean) {
        main.removeCallbacks(confirmTimeout)
        main.removeCallbacks(listenTimeout)
        pendingAction = null
        cleanupRecognition()
        setState(State.IDLE, "대기 중 · 이어폰 두번(다음 곡)으로 음성 명령")
        if (!silent) {
            stopSpeakFn()
            playCueTone(high = false)
            speakFn("취소했습니다.")
        }
    }

    private fun cleanupRecognition() {
        main.removeCallbacks(listenTimeout)
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
        stopBluetoothMic()
    }

    private fun startBluetoothMic(): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= 31) {
                val devs = am.availableCommunicationDevices
                val bt = devs.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }
                if (bt != null) {
                    val ok = am.setCommunicationDevice(bt)
                    if (ok) {
                        scoActive = true
                        return@runCatching true
                    }
                }
                false
            } else {
                @Suppress("DEPRECATION")
                if (am.isBluetoothScoAvailableOffCall) {
                    @Suppress("DEPRECATION")
                    am.isBluetoothScoOn = true
                    @Suppress("DEPRECATION")
                    am.startBluetoothSco()
                    scoActive = true
                    true
                } else false
            }
        }.getOrDefault(false)
    }

    private fun stopBluetoothMic() {
        if (!scoActive) return
        scoActive = false
        runCatching {
            if (Build.VERSION.SDK_INT >= 31) {
                am.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                am.stopBluetoothSco()
                @Suppress("DEPRECATION")
                am.isBluetoothScoOn = false
            }
        }
    }

    private fun playCueTone(high: Boolean) {
        thread(isDaemon = true) {
            runCatching {
                val sr = 22050
                val n = (sr * 0.11).toInt()
                val buf = ShortArray(n)
                val freq = if (high) 1046.5 else 523.25
                for (i in 0 until n) {
                    val env = sin(PI * i / n)
                    buf[i] = (sin(2.0 * PI * freq * i / sr) * env * 12000).toInt().toShort()
                }
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                val fmt = AudioFormat.Builder()
                    .setSampleRate(sr)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
                val t = AudioTrack(attrs, fmt, buf.size * 2, AudioTrack.MODE_STATIC, AudioManager.AUDIO_SESSION_ID_GENERATE)
                t.write(buf, 0, buf.size)
                t.play()
                Thread.sleep(160)
                t.stop()
                t.release()
            }
        }
    }

    private fun playSilentPulse() {
        thread(isDaemon = true) {
            runCatching {
                val sr = 8000
                val buf = ShortArray((sr * 0.08).toInt())
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                val fmt = AudioFormat.Builder()
                    .setSampleRate(sr)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
                val t = AudioTrack(attrs, fmt, buf.size * 2, AudioTrack.MODE_STATIC, AudioManager.AUDIO_SESSION_ID_GENERATE)
                t.write(buf, 0, buf.size)
                t.play()
                Thread.sleep(100)
                t.stop()
                t.release()
            }
        }
    }
}
