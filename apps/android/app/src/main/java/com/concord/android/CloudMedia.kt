package com.concord.android

import android.app.Application
import android.content.Intent
import android.media.projection.MediaProjection
import android.content.ComponentCallbacks
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import livekit.org.webrtc.*
import livekit.org.webrtc.PeerConnection.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

private class SdpResult : SdpObserver {
    val result = CompletableDeferred<SessionDescription?>()
    override fun onCreateSuccess(sdp: SessionDescription) { result.complete(sdp) }
    override fun onSetSuccess() { result.complete(null) }
    override fun onCreateFailure(error: String) { result.completeExceptionally(IllegalStateException("SDP")) }
    override fun onSetFailure(error: String) = onCreateFailure(error)
}

private suspend fun sdp(action: (SdpObserver) -> Unit) = withTimeout(10000) {
    val observer = SdpResult()
    action(observer)
    observer.result.await()
}

private class ObserverAdapter(val failed: () -> Unit) : PeerConnection.Observer {
    override fun onConnectionChange(state: PeerConnectionState) {
        if (state == PeerConnectionState.FAILED) failed()
    }
    override fun onDataChannel(channel: DataChannel) { transport = channel }
    @Volatile var transport: DataChannel? = null
    override fun onSignalingChange(state: SignalingState) {}
    override fun onIceConnectionChange(state: IceConnectionState) {}
    override fun onIceConnectionReceivingChange(receiving: Boolean) {}
    override fun onIceGatheringChange(state: IceGatheringState) {}
    override fun onIceCandidate(candidate: IceCandidate) {}
    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}
    override fun onAddStream(stream: MediaStream) {}
    override fun onRemoveStream(stream: MediaStream) {}
    override fun onRenegotiationNeeded() {}
}

private fun iceServer(value: JSONObject): IceServer {
    val urls = value.get("urls")
    val list = if (urls is JSONArray) List(urls.length()) { urls.getString(it) } else listOf(urls.toString())
    return IceServer.builder(list).setUsername(value.optString("username"))
        .setPassword(value.optString("credential")).createIceServer()
}

private data class Publication(val session: String, val name: String)

internal fun captureSize(width: Int, height: Int): Pair<Int, Int> {
    val scale = minOf(1.0, 1280.0 / maxOf(width, height))
    fun even(pixels: Int) = ((pixels * scale / 2).toInt() * 2).coerceAtLeast(2)
    return even(width) to even(height)
}

internal class CloudMedia(
    private val app: Application, private val api: Api, private val display: (Screen?) -> Unit,
    failed: () -> Unit, devices: CallAudio
) : Media {
    private val egl = EglBase.create()
    private val factory = PeerConnectionFactory.builder()
        .setAudioDeviceModule(devices.module)
        .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
        .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
        .createPeerConnectionFactory()
    private val observer = ObserverAdapter(failed)
    private lateinit var peer: PeerConnection
    private var source: AudioSource? = null
    private var mic: AudioTrack? = null
    private var screen: Screen? = null
    private val subscriptions = mutableMapOf<Publication, String>()
    private val service = CaptureBinding(app, ProjectionService::class.java)
    private var capturer: ScreenCapturerAndroid? = null
    private var texture: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var outgoing: VideoTrack? = null
    private var screenMid: String? = null

    override suspend fun connect() {
        api.request("session", json())
        val servers = api.request("ice-servers").getJSONArray("iceServers").objects().map(::iceServer)
        val config = RTCConfiguration(servers).apply {
            bundlePolicy = BundlePolicy.MAXBUNDLE
            sdpSemantics = SdpSemantics.UNIFIED_PLAN
        }
        peer = checkNotNull(factory.createPeerConnection(config, observer))
        peer.setAudioRecording(false)
        negotiate(api.request("media/prepare", json()))
        withTimeout(18000) {
            while (peer.connectionState() != PeerConnectionState.CONNECTED) delay(100)
        }
    }

    // Concord signals complete SDP over HTTP, without a trickle ICE endpoint.
    private suspend fun local(offer: Boolean): JSONObject {
        val desc = sdp {
            if (offer) peer.createOffer(it, MediaConstraints()) else peer.createAnswer(it, MediaConstraints())
        }
        sdp { peer.setLocalDescription(it, checkNotNull(desc)) }
        withTimeoutOrNull(4000) {
            while (peer.iceGatheringState() != IceGatheringState.COMPLETE) delay(50)
        }
        val gathered = peer.localDescription
        return json("type" to gathered.type.canonicalForm(), "sdp" to gathered.description)
    }

    private suspend fun negotiate(response: JSONObject) {
        val desc = response.getJSONObject("sessionDescription")
        val type = SessionDescription.Type.fromCanonicalForm(desc.getString("type"))
        sdp { peer.setRemoteDescription(it, SessionDescription(type, desc.getString("sdp"))) }
        if (type == SessionDescription.Type.OFFER) {
            api.request("renegotiate", json("sessionDescription" to local(false)))
        }
    }

    override suspend fun microphone(enabled: Boolean) {
        peer.setAudioRecording(enabled)
        if (mic == null && enabled) {
            val id = UUID.randomUUID().toString()
            val input = factory.createAudioSource(MediaConstraints())
            source = input
            val track = factory.createAudioTrack(id, input)
            mic = track
            publish(track, "microphone")
        }
        // Native WebRTC returns false for a no-op. New audio tracks start enabled.
        mic?.let {
            if (it.enabled() != enabled) it.setEnabled(enabled)
            check(it.enabled() == enabled)
        }
    }

    private suspend fun publish(track: MediaStreamTrack, source: String): String {
        val sender = peer.addTransceiver(track,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY))
        val offer = local(true)
        val mid = checkNotNull(sender.mid)
        val item = json("location" to "local", "mid" to mid, "trackName" to track.id(),
            "kind" to track.kind(), "source" to source)
        val response = api.request("tracks", json("sessionDescription" to offer, "tracks" to JSONArray().put(item)))
        negotiate(response)
        check(response.getJSONArray("tracks").objects().any {
            it.optString("trackName") == track.id() && !it.has("errorCode")
        })
        return mid
    }

    private var rotationListener: ComponentCallbacks? = null

    override suspend fun broadcast(permission: Intent, stopped: () -> Unit) {
        service.start(stopped)
        val main = Handler(Looper.getMainLooper())
        var current = captureSize(app.resources.displayMetrics.widthPixels, app.resources.displayMetrics.heightPixels)
        lateinit var capture: ScreenCapturerAndroid
        fun resize(width: Int, height: Int) {
            if (capturer !== capture || width <= 0 || height <= 0) return
            val next = captureSize(width, height)
            if (next == current) return
            capture.changeCaptureFormat(next.first, next.second, 24)
            current = next
        }
        capture = ScreenCapturerAndroid(permission, object : MediaProjection.Callback() {
            override fun onStop() = stopped()
            override fun onCapturedContentResize(width: Int, height: Int) {
                main.post { resize(width, height) }
            }
        })
        val helper = checkNotNull(SurfaceTextureHelper.create("ConcordCapture", egl.eglBaseContext))
        texture = helper
        val source = factory.createVideoSource(true)
        videoSource = source
        capture.initialize(helper, app, source.capturerObserver)
        capturer = capture
        capture.startCapture(current.first, current.second, 24)
        if (android.os.Build.VERSION.SDK_INT < 34) {
            rotationListener = object : ComponentCallbacks {
                override fun onConfigurationChanged(newConfig: Configuration) {
                    val metrics = app.resources.displayMetrics
                    resize(metrics.widthPixels, metrics.heightPixels)
                }
                override fun onLowMemory() {}
            }.also(app::registerComponentCallbacks)
        }
        val track = factory.createVideoTrack(UUID.randomUUID().toString(), source)
        outgoing = track
        screenMid = publish(track, "screen-video")
    }

    private fun releaseCapture() {
        rotationListener?.let(app::unregisterComponentCallbacks)
        rotationListener = null
        capturer?.let {
            it.stopCapture()
            it.dispose()
        }
        capturer = null
        service.stop()
        outgoing?.dispose()
        outgoing = null
        videoSource?.dispose()
        videoSource = null
        texture?.dispose()
        texture = null
    }

    override suspend fun stopBroadcast() {
        val mid = screenMid ?: return
        screenMid = null
        detachVideo()
        peer.transceivers.firstOrNull { it.mid == mid }?.stopStandard()
        releaseCapture()
        negotiate(api.request("tracks/close", json("mids" to JSONArray().put(mid),
            "sessionDescription" to local(true))))
        attachVideo()
    }

    // WebRTC disposes old receiver wrappers on every getTransceivers call.
    private fun detachVideo() {
        screen?.clear()
        screen = null
        display(null)
    }

    override suspend fun subscribe(tracks: List<JSONObject>) {
        val wanted = tracks.map { Publication(it.getString("sessionId"), it.getString("trackName")) }.toSet()
        if (subscriptions.keys == wanted) return
        detachVideo()
        val removed = subscriptions.filterKeys { it !in wanted }.values.toList()
        if (removed.isNotEmpty()) {
            peer.transceivers.filter { it.mid in removed }.forEach { it.stopStandard() }
            negotiate(api.request("tracks/close", json("mids" to JSONArray(removed), "sessionDescription" to local(true))))
            subscriptions.keys.retainAll(wanted)
        }
        for (batch in (wanted - subscriptions.keys).chunked(32)) {
            val requests = batch.map { json("location" to "remote", "sessionId" to it.session, "trackName" to it.name) }
            val response = api.request("tracks", json("tracks" to JSONArray(requests)))
            if (response.has("sessionDescription")) negotiate(response)
            else check(!response.optBoolean("requiresImmediateRenegotiation"))
            for (item in response.getJSONArray("tracks").objects()) {
                // A disconnected publisher can remain in presence during recovery.
                // Keep successful subscriptions when the SFU rejects a stale track.
                if (item.has("errorCode")) continue
                val key = Publication(item.getString("sessionId"), item.getString("trackName"))
                check(key in batch)
                subscriptions[key] = item.getString("mid")
            }
        }
        attachVideo()
    }

    private fun attachVideo() {
        val video = peer.transceivers.firstNotNullOfOrNull {
            if (it.mid in subscriptions.values) it.receiver.track() as? VideoTrack else null
        }
        if (video != null) {
            screen = Screen({ it.init(egl.eglBaseContext, null); video.addSink(it) }, { video.removeSink(it) })
            display(screen)
        }
    }

    override fun close() {
        detachVideo()
        releaseCapture()
        if (::peer.isInitialized) peer.dispose()
        observer.transport?.dispose()
        mic?.dispose()
        source?.dispose()
        factory.dispose()
        egl.release()
    }
}
