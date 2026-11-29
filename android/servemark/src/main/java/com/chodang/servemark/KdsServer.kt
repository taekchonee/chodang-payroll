package com.chodang.servemark

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URL
import java.net.URLEncoder
import kotlin.concurrent.thread

/**
 * 주방 태블릿용 아주 작은 웹 서버 (매장 와이파이 안에서만, 포트 8080).
 *  GET  /             → 주방 화면 (assets/kds.html)
 *  GET  /api/state    → 주문표 JSON
 *  POST /api/cook?id= → 조리완료
 *  POST /api/undo?id= → 되돌리기
 *  GET  /api/announce?since= → 직원 폰: 새 방송 문장 (없으면 25초까지 기다림)
 *  GET  /say           → 사장님 폰용 직접 방송 화면
 *  POST /api/say?text= → 직접 방송 (홈미니 + 직원 폰)
 *  GET  /api/soup      → 국·공기밥 남은 양
 *  POST /api/soup/open?key= → 국 조리완료(+1배치) / key=rice 면 새로 지음(40분 뒤 +1솥)
 *  POST /api/soup/rice_done → 스마트 플러그 보온 전환 시 짓는 중인 밥 1솥 즉시 완료
 *  POST /api/soup/undo?key= → 방금 누른 것 되돌리기 (15초 안)
 *  POST /api/rice/start?pots= → 아침 시작 밥 솥 수
 *  POST /api/soup/set?key=&i=&pct= → 직원이 바트/솥 남은 % 를 고침
 *  GET  /api/busy      → 포스 혼잡 상태 (5분/10분 그릇 수)
 *  GET/POST /api/announce/menu → 신규주문 메뉴 첫 글자 읽기 토글
 *  POST /api/log?app=&msg= → 다른 앱(간판·주방·알림) 원격 로그 접수
 *  GET  /api/tts?text=&voice= → 고급 여성 TTS 오디오 프록시 + 메모리 LRU 캐시
 */
class KdsServer(context: Context, private val kitchen: Kitchen, private val announcer: Announcer, private val soup: Soup, private val busy: BusyMonitor, private val getMenu: () -> Boolean, private val setMenu: (Boolean) -> Unit, private val getShorts: () -> String, private val setShorts: (String) -> Boolean, private val onChange: () -> Unit) {

    companion object {
        const val PORT = 8080
        private const val TTS_CACHE_MAX_ITEMS = 40
        private const val TTS_CACHE_MAX_BYTES = 8 * 1024 * 1024
        private const val TTS_ITEM_MAX_BYTES = 2 * 1024 * 1024
        private val TTS_UPSTREAMS = listOf("http://127.0.0.1:8880/tts", "http://192.168.0.95:8880/tts")
    }

    private data class CachedAudio(val contentType: String, val bytes: ByteArray)

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var server: ServerSocket? = null
    private val ttsCache = LinkedHashMap<String, CachedAudio>(TTS_CACHE_MAX_ITEMS, 0.75f, true)
    private var ttsCacheBytes = 0
    private val todos = TodoStore(app)

    fun start() {
        if (server != null) return
        thread(name = "kds-server", isDaemon = true) {
            var attempt = 0
            while (server == null && attempt < 5) {
                try {
                    val s = ServerSocket().apply {
                        reuseAddress = true
                        bind(java.net.InetSocketAddress(PORT))
                    }.also { server = it }
                    Diag.add("주방 화면 서버 시작 (포트 $PORT)")
                    while (!s.isClosed) {
                        val c = try { s.accept() } catch (_: SocketException) { break }
                        thread(isDaemon = true) { runCatching { handle(c) } }
                    }
                    break
                } catch (e: Exception) {
                    attempt++
                    Diag.add("주방 화면 서버 오류($attempt): ${e.message}")
                    server = null
                    if (attempt < 5) runCatching { Thread.sleep(2000) }
                }
            }
        }
    }

    fun stop() { runCatching { server?.close() }; server = null }

    private fun handle(c: Socket) = c.use { sock ->
        sock.soTimeout = 5000
        val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
        val first = reader.readLine() ?: return@use
        // 헤더는 읽고 버립니다(본문 없음).
        while (true) { val l = reader.readLine() ?: break; if (l.isEmpty()) break }
        val parts = first.split(" ")
        val method = parts.getOrNull(0) ?: ""
        val target = parts.getOrNull(1) ?: "/"
        val path = target.substringBefore('?')
        val id = Regex("id=(\\d+)").find(target)?.groupValues?.get(1)?.toLongOrNull()

        fun q(name: String) = Regex("[?&]$name=([^&]*)").find(target)?.groupValues?.get(1)
            ?.let { java.net.URLDecoder.decode(it, "UTF-8") }
        when {
            method == "GET" && (path == "/" || path == "/index.html") ->
                send(sock, 200, "text/html; charset=utf-8", RemoteConfig.kdsHtml())
            method == "GET" && path == "/api/state" ->
                send(sock, 200, "application/json; charset=utf-8", kitchen.json().toByteArray())
            method == "POST" && path == "/api/cook" && id != null -> {
                main.post { kitchen.cook(id, System.currentTimeMillis()); Diag.add("주방 조리완료: $id"); onChange() }
                send(sock, 200, "application/json", "{\"ok\":true}".toByteArray())
            }
            method == "POST" && path == "/api/undo" && id != null -> {
                main.post { kitchen.undo(id); Diag.add("주방 되돌리기: $id"); onChange() }
                send(sock, 200, "application/json", "{\"ok\":true}".toByteArray())
            }
            method == "GET" && path == "/api/announce" -> {
                sock.soTimeout = 40_000
                val since = q("since")?.toLongOrNull() ?: -1L
                val ip = sock.inetAddress?.hostAddress ?: "?"
                send(sock, 200, "application/json; charset=utf-8", announcer.poll(since, ip, 25_000).toString().toByteArray())
            }
            method == "GET" && path == "/api/diag" -> {
                val appFilter = q("app")
                val limit = q("n")?.toIntOrNull()?.coerceIn(1, 3000) ?: 500
                send(sock, 200, "text/plain; charset=utf-8", (Diag.readLogs(appFilter, limit) +
                    "\n\n마지막 화면 읽기: " + Diag.lastScan).toByteArray())
            }
            method == "POST" && path == "/api/log" -> {
                val appName = q("app")?.trim().orEmpty().ifEmpty { "etc" }.take(20)
                val msgText = q("msg")?.trim().orEmpty().take(500)
                if (msgText.isNotEmpty()) Diag.add(appName, msgText)
                send(sock, 200, "application/json", "{\"ok\":${msgText.isNotEmpty()}}".toByteArray())
            }
            method == "GET" && path == "/api/soup" ->
                send(sock, 200, "application/json; charset=utf-8", soup.json().toByteArray())
            method == "GET" && path == "/api/busy" ->
                send(sock, 200, "application/json; charset=utf-8", busy.json().toByteArray())
            method == "POST" && path == "/api/soup/open" -> {
                val ok = q("key")?.let { soup.open(it) } ?: false
                send(sock, 200, "application/json; charset=utf-8", soup.json().replaceFirst("{", "{\"ok\":$ok,").toByteArray())
            }
            method == "POST" && path == "/api/soup/rice_done" -> {
                val ok = soup.finishRiceCook()
                send(sock, 200, "application/json; charset=utf-8", soup.json().replaceFirst("{", "{\"ok\":$ok,").toByteArray())
            }
            method == "POST" && path == "/api/soup/undo" -> {
                val ok = q("key")?.let { soup.undo(it) } ?: false
                send(sock, 200, "application/json; charset=utf-8", soup.json().replaceFirst("{", "{\"ok\":$ok,").toByteArray())
            }
            method == "POST" && path == "/api/soup/set" -> {
                val ok = run {
                    val k = q("key"); val i = q("i")?.toIntOrNull(); val p = q("pct")?.toIntOrNull()
                    if (k == null || i == null || p == null) false else soup.set(k, i, p)
                }
                send(sock, 200, "application/json; charset=utf-8", soup.json().replaceFirst("{", "{\"ok\":$ok,").toByteArray())
            }
            method == "POST" && path == "/api/rice/start" -> {
                val ok = q("pots")?.toDoubleOrNull()?.let { soup.riceStart(it) } ?: false
                send(sock, 200, "application/json; charset=utf-8", soup.json().replaceFirst("{", "{\"ok\":$ok,").toByteArray())
            }
            method == "GET" && path == "/say" ->
                send(sock, 200, "text/html; charset=utf-8", sayPage().toByteArray())
            method == "POST" && path == "/api/say" -> {
                val t = q("text")?.trim().orEmpty().take(200)
                val to = q("to") ?: "both"   // both / mini / phones
                if (t.isNotEmpty()) announcer.say(t, mini = to != "phones", phones = to != "mini")
                send(sock, 200, "application/json", "{\"ok\":${t.isNotEmpty()}}".toByteArray())
            }
            path == "/api/announce/menu" -> {
                if (method == "POST") {
                    val v = q("on")
                    val next = when (v) { "1", "true" -> true; "0", "false" -> false; else -> !getMenu() }
                    main.post { setMenu(next) }
                    send(sock, 200, "application/json", "{\"ok\":true,\"on\":$next}".toByteArray())
                } else {
                    send(sock, 200, "application/json", "{\"on\":${getMenu()}}".toByteArray())
                }
            }
            path == "/api/announce/shorts" -> {
                if (method == "POST") {
                    val ok = q("data")?.let { setShorts(it) } ?: false
                    send(sock, 200, "application/json; charset=utf-8", "{\"ok\":$ok,\"shorts\":${getShorts()}}".toByteArray())
                } else {
                    send(sock, 200, "application/json; charset=utf-8", "{\"shorts\":${getShorts()}}".toByteArray())
                }
            }
            method == "GET" && path == "/api/tts" -> {
                val text = q("text")?.trim().orEmpty().take(200)
                val voice = q("voice")?.trim().orEmpty().ifEmpty { "F3" }.take(20)
                val audio = if (text.isNotEmpty()) fetchOrCachedTts(voice, text) else null
                if (audio != null) send(sock, 200, audio.contentType, audio.bytes)
                else send(sock, 404, "text/plain", "tts unavailable".toByteArray())
            }
            method == "GET" && path == "/api/todos" ->
                send(sock, 200, "application/json; charset=utf-8", todos.listJson().toByteArray())
            method == "POST" && path == "/api/todos/add" -> {
                val text = q("text")?.trim().orEmpty()
                send(sock, 200, "application/json; charset=utf-8", todos.add(text).toByteArray())
            }
            method == "POST" && path == "/api/todos/state" -> {
                val id = q("id").orEmpty()
                val st = q("status").orEmpty()
                send(sock, 200, "application/json; charset=utf-8", todos.setState(id, st).toByteArray())
            }
            method == "POST" && path == "/api/todos/delete" -> {
                val id = q("id").orEmpty()
                send(sock, 200, "application/json; charset=utf-8", todos.delete(id).toByteArray())
            }
            else -> send(sock, 404, "text/plain", "not found".toByteArray())
        }
    }

    /** 메모리 LRU 캐시(최대 40건 / 8MB)에서 TTS 오디오를 찾고, 없으면 로컬 TTS 서버에 요청 */
    private fun fetchOrCachedTts(voice: String, text: String): CachedAudio? {
        val key = "$voice|$text"
        synchronized(ttsCache) {
            ttsCache[key]?.let { return it }
        }
        val encText = URLEncoder.encode(text, "UTF-8")
        val encVoice = URLEncoder.encode(voice, "UTF-8")
        for (base in TTS_UPSTREAMS) {
            val fetched = runCatching {
                val conn = (URL("$base?text=$encText&voice=$encVoice").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 800
                    readTimeout = 2500
                    useCaches = false
                }
                try {
                    if (conn.responseCode != 200) return@runCatching null
                    val bytes = conn.inputStream.use { it.readBytes() }
                    if (bytes.isEmpty() || bytes.size > TTS_ITEM_MAX_BYTES) return@runCatching null
                    val rawType = conn.contentType?.substringBefore(';')?.trim().orEmpty()
                    val contentType = if (rawType.startsWith("audio/")) rawType else "audio/wav"
                    CachedAudio(contentType, bytes)
                } finally {
                    conn.disconnect()
                }
            }.getOrNull()
            if (fetched != null) {
                synchronized(ttsCache) {
                    ttsCache.remove(key)?.let { ttsCacheBytes -= it.bytes.size }
                    ttsCache[key] = fetched
                    ttsCacheBytes += fetched.bytes.size
                    val it = ttsCache.entries.iterator()
                    while (it.hasNext() && (ttsCache.size > TTS_CACHE_MAX_ITEMS || ttsCacheBytes > TTS_CACHE_MAX_BYTES)) {
                        val oldest = it.next()
                        ttsCacheBytes -= oldest.value.bytes.size
                        it.remove()
                    }
                }
                return fetched
            }
        }
        return null
    }

    /** 사장님 폰 크롬용: 문구 입력 */
    private fun sayPage(): String {
        return """<!doctype html><html lang=ko><head><meta charset=utf-8><meta name=viewport content="width=device-width,initial-scale=1">
<title>직접 방송</title><style>
body{margin:0;font-family:-apple-system,"Noto Sans KR",sans-serif;background:#0F1117;color:#E8EAF0;padding:18px}
h1{font-size:20px;margin:0 0 4px}p{color:#888780;font-size:13px;margin:0 0 14px}
textarea{width:100%;box-sizing:border-box;height:110px;font-size:20px;border-radius:12px;border:1px solid #262A35;background:#181B23;color:#E8EAF0;padding:12px}
#go{width:100%;height:58px;margin-top:10px;border:none;border-radius:12px;background:#1D9E75;color:#fff;font-size:20px;font-weight:700}
.p{display:block;width:100%;margin-top:8px;height:50px;border-radius:10px;border:1px solid #262A35;background:#181B23;color:#E8EAF0;font-size:17px;text-align:left;padding:0 14px}
#m{margin-top:12px;color:#5DCAA5;min-height:20px}</style></head><body>
<h1>직접 방송</h1><p>매장주방홈미니와 주방 직원 폰으로 보냅니다. 매장 와이파이에서만 됩니다.</p>
<textarea id=t placeholder="보낼 문구"></textarea>
<div style="margin-top:10px;font-size:17px"><label><input type=checkbox id=cm checked style="width:20px;height:20px;vertical-align:-4px"> 홈미니</label>
&nbsp;&nbsp;<label><input type=checkbox id=cp checked style="width:20px;height:20px;vertical-align:-4px"> 직원 폰</label></div>
<button id=go>보내기</button><div id=m></div>
<script>
async function send(x){x=x.trim();if(!x)return;
const to=cm.checked&&cp.checked?'both':cm.checked?'mini':cp.checked?'phones':'';if(!to){m.textContent='보낼 곳을 하나 이상 골라 주세요';return}
go.disabled=true;m.textContent='보내는 중…';
try{const r=await fetch('/api/say?text='+encodeURIComponent(x)+'&to='+to,{method:'POST'});
if(r.ok){m.textContent='보냄: '+x;t.value=''}else{m.textContent='실패'}}catch(e){m.textContent='실패 (매장 와이파이인지 확인)'}finally{go.disabled=false}}
go.onclick=()=>send(t.value);
</script></body></html>"""
    }

    private fun send(sock: Socket, code: Int, type: String, body: ByteArray) {
        val head = "HTTP/1.1 $code ${if (code == 200) "OK" else "Not Found"}\r\n" +
            "Content-Type: $type\r\nContent-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\nConnection: close\r\n\r\n"
        sock.getOutputStream().apply { write(head.toByteArray()); write(body); flush() }
    }
}
