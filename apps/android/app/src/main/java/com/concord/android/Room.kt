package com.concord.android

import android.app.Application
import android.content.Intent
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import io.socket.client.Ack
import io.socket.client.Socket
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

class RoomModel(app: Application) : AndroidViewModel(app) {
    var room by mutableStateOf<Room?>(null)
        private set
    var error by mutableStateOf("")

    fun join(target: Destination, name: String) {
        error = ""
        room = Room(getApplication(), target, ::leave).also { it.start(name) }
    }

    fun leave(reason: String = "") {
        room?.close()
        room = null
        error = reason
    }

    override fun onCleared() = leave()
}

data class Line(val sequence: Long, val name: String, val text: String)

private fun line(data: JSONObject) = Line(data.getLong("sequence"),
    data.getString("senderName"), data.getString("content"))

class Room(
    private val app: Application, val target: Destination,
    private val end: (String) -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val api = Api(target.server)
    private lateinit var signal: Signaling
    private val socket get() = signal.socket
    private var identity = ""
    private var conversation = ""
    private var deadline: Job? = null
    private var renewal: Job? = null
    internal var audio by mutableStateOf<CallAudio?>(null)
        private set
    private var media: Media? = null
    private var mediaScope: CoroutineScope? = null
    private val voiceService = CaptureBinding(app, MicrophoneService::class.java)
    private val negotiation = Mutex()
    private var tracks = emptyList<JSONObject>()
    var connected by mutableStateOf(false)
    var participants by mutableStateOf(emptyList<String>())
    var messages by mutableStateOf(emptyList<Line>())
    var draft by mutableStateOf("")
    var sending by mutableStateOf(false)
    var notice by mutableStateOf("")
    var screen by mutableStateOf<Screen?>(null)
    var muted by mutableStateOf(true)
    var micBusy by mutableStateOf(false)
    var mediaReady by mutableStateOf(false)
    var mediaError by mutableStateOf(false)
    var broadcasting by mutableStateOf(false)
        private set
    var shareBusy by mutableStateOf(false)
        private set
    private var captureId = 0

    private fun timeout() {
        if (deadline?.isActive == true) return
        deadline = scope.launch {
            delay(30000)
            end("A conexão expirou. Entre novamente.")
        }
    }

    fun start(name: String) {
        scope.launch {
            try {
                api.join(target.code, name)
                signal = Signaling(api)
                socket.on(Socket.EVENT_CONNECT) { scope.launch { synchronize() } }
                socket.on(Socket.EVENT_DISCONNECT) {
                    scope.launch { connected = false; timeout() }
                }
                socket.on(Socket.EVENT_CONNECT_ERROR) { args ->
                    if (args.firstOrNull() is JSONObject) scope.launch { end("Sessão recusada pelo servidor.") }
                }
                socket.on("session:ended") { scope.launch { end("A sessão terminou.") } }
                socket.on("room:presence") { args ->
                    scope.launch { if (connected) presence(args[0] as JSONObject) }
                }
                socket.on("chat:message") { args ->
                    scope.launch { if (connected) receive(args[0] as JSONObject) }
                }
                timeout()
                socket.connect()
            } catch (e: Exception) {
                if (isActive) end(when (e.message) {
                    "HTTP 426" -> "Atualize o Concord para entrar."
                    "HTTP 409" -> "A sala está cheia."
                    else -> "Não foi possível entrar. Confira o servidor e sua conexão."
                })
            }
        }
    }

    private fun request(event: String, vararg args: Any, callback: (JSONObject?) -> Unit) {
        val timer = scope.launch { delay(5000); callback(null) }
        socket.emit(event, *args, Ack { values ->
            scope.launch {
                if (timer.isActive) {
                    timer.cancel()
                    callback((values.firstOrNull() as? JSONObject)?.takeIf { it.optBoolean("ok") })
                }
            }
        })
    }

    private fun synchronize() {
        val id = socket.id()
        request("session:sync", signal.syncRequest()) { result ->
            if (!socket.connected() || socket.id() != id) return@request
            val snapshot = result?.getJSONObject("value") ?: return@request end("Não foi possível sincronizar a sala.")
            deadline?.cancel()
            signal.sync(snapshot)
            identity = snapshot.getJSONObject("credentials").getString("identity")
            conversation = snapshot.getString("conversation")
            messages = snapshot.getJSONArray("messages").objects().map(::line)
            connected = true
            presence(snapshot.getJSONObject("presence"))
            voice()
            confirm()
            if (mediaScope == null) startMedia()
        }
    }

    private fun confirm() {
        request("session:confirm", api.token) {}
        renewal?.cancel()
        renewal = scope.launch {
            delay(115 * 60_000L)
            if (connected) request("session:renew") { result ->
                if (result != null) {
                    signal.updateCredentials(result.getJSONObject("value"))
                    confirm()
                } else if (connected) synchronize()
            }
        }
    }

    private fun receive(data: JSONObject) {
        if (data.getString("conversation") != conversation) return
        val entry = line(data)
        if (messages.none { it.sequence == entry.sequence }) {
            messages = (messages + entry).sortedBy { it.sequence }.takeLast(500)
        }
    }

    fun send() {
        val text = draft.trim()
        if (!connected || sending || text.isEmpty()) return
        sending = true
        notice = ""
        request("chat:send", signal.message(text)) { result ->
            sending = false
            if (result == null) notice = "Envio não confirmado. Confira a conversa."
            else {
                receive(result.getJSONObject("value"))
                if (draft.trim() == text) draft = ""
            }
        }
    }

    private fun presence(data: JSONObject) {
        participants = data.getJSONArray("participants").objects().map {
            val self = it.getString("identity") == identity
            val status = when {
                it.getString("connection") == "reconnecting" -> " · reconectando"
                it.getJSONObject("voice").optBoolean("muted", true) -> " · mudo"
                else -> ""
            }
            it.getString("name") + (if (self) " (você)" else "") + status
        }
        tracks = data.getJSONArray("tracks").objects().filter { it.getString("participantIdentity") != identity }
        if (mediaReady) operate { subscribe(tracks) }
    }

    private fun voice() {
        if (connected) socket.emit("voice:state", json("muted" to muted))
    }

    fun startMedia() {
        mediaError = false
        val child = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext.job))
        mediaScope = child
        child.launch {
            try {
                val failed = { child.launch { failMedia() }; Unit }
                val display: (Screen?) -> Unit = { screen = it }
                val kind = api.request("media/config").getString("provider")
                io.livekit.android.LiveKit.init(app)
                val devices = CallAudio(app)
                audio = devices
                val provider = when (kind) {
                    "livekit" -> LiveMedia(app, api, child, display, failed, devices)
                    "cloudflare" -> CloudMedia(app, api, display, failed, devices)
                    else -> error("Unsupported provider")
                }
                media = provider
                provider.connect()
                mediaReady = true
                operate { subscribe(tracks) }
            } catch (e: Exception) {
                if (isActive) failMedia(e)
            }
        }
    }

    private fun operate(action: suspend Media.() -> Unit) {
        mediaScope?.launch {
            try {
                negotiation.withLock { media?.action() }
            } catch (e: Exception) {
                if (isActive) failMedia(e)
            }
        }
    }

    private fun failMedia(error: Exception? = null) {
        if (BuildConfig.DEBUG && error != null) {
            val site = error.stackTrace.firstOrNull { it.className.startsWith("com.concord.android") }
            android.util.Log.w("ConcordMedia", "${error.javaClass.simpleName} at $site")
        }
        if (micBusy) notice = "Falha ao alterar o microfone. Verifique a permissão e tente novamente."
        mediaScope?.cancel()
        voiceService.stop()
        media?.close()
        media = null
        audio?.close()
        audio = null
        screen = null
        mediaReady = false
        captureId++
        broadcasting = false
        shareBusy = false
        micBusy = false
        muted = true
        mediaError = true
        voice()
    }

    fun startBroadcast(permission: Intent) {
        if (!mediaReady || !connected || broadcasting || shareBusy) return
        val id = ++captureId
        shareBusy = true
        operate {
            broadcast(permission) {
                scope.launch { if (id == captureId) this@Room.stopBroadcast() }
            }
            if (id == captureId) {
                broadcasting = true
                shareBusy = false
            }
        }
    }

    fun stopBroadcast() {
        if (!broadcasting && !shareBusy) return
        captureId++
        shareBusy = true
        operate {
            this.stopBroadcast()
            broadcasting = false
            shareBusy = false
        }
    }

    fun toggle() {
        if (!mediaReady || micBusy || (muted && !connected)) return
        notice = ""
        audio?.refresh()
        micBusy = true
        operate {
            val enable = muted
            if (enable) voiceService.start { mediaScope?.launch { failMedia() } }
            microphone(enable)
            if (!enable) voiceService.stop()
            muted = !enable
            micBusy = false
            voice()
        }
    }

    fun close() {
        scope.cancel()
        voiceService.stop()
        if (::signal.isInitialized) {
            socket.off()
            socket.disconnect()
        }
        media?.close()
        audio?.close()
        audio = null
        if (api.token.isNotEmpty()) {
            CoroutineScope(Dispatchers.IO).launch { runCatching { api.request("leave", json()) } }
        }
    }
}
