package com.concord.android

import android.app.Application
import android.media.AudioManager
import io.livekit.android.LiveKit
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

class CloudMedia(
    app: Application, private val api: Api, private val display: (Screen?) -> Unit,
    failed: () -> Unit
) : Media {
    init { LiveKit.init(app) }
    private val audio = app.getSystemService(AudioManager::class.java)
    private val oldMode = audio.mode
    private val egl = EglBase.create()
    private val factory = PeerConnectionFactory.builder()
        .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
        .createPeerConnectionFactory()
    private val observer = ObserverAdapter(failed)
    private lateinit var peer: PeerConnection
    private var source: AudioSource? = null
    private var mic: AudioTrack? = null
    private var screen: Screen? = null
    private val subscriptions = mutableMapOf<Publication, String>()

    override suspend fun connect() {
        api.request("session", json())
        val servers = api.request("ice-servers").getJSONArray("iceServers").objects().map(::iceServer)
        val config = RTCConfiguration(servers).apply {
            bundlePolicy = BundlePolicy.MAXBUNDLE
            sdpSemantics = SdpSemantics.UNIFIED_PLAN
        }
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        peer = checkNotNull(factory.createPeerConnection(config, observer))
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
        if (mic == null && enabled) {
            val id = UUID.randomUUID().toString()
            val input = factory.createAudioSource(MediaConstraints())
            source = input
            val track = factory.createAudioTrack(id, input)
            mic = track
            val sender = peer.addTransceiver(track,
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY))
            val offer = local(true)
            val item = json("location" to "local", "mid" to checkNotNull(sender.mid),
                "trackName" to id, "kind" to "audio", "source" to "microphone")
            val response = api.request("tracks", json("sessionDescription" to offer, "tracks" to JSONArray().put(item)))
            negotiate(response)
            check(response.getJSONArray("tracks").objects().any { it.optString("trackName") == id && !it.has("errorCode") })
        }
        // Native WebRTC returns false for a no-op. New audio tracks start enabled.
        mic?.let {
            if (it.enabled() != enabled) it.setEnabled(enabled)
            check(it.enabled() == enabled)
        }
        peer.setAudioRecording(enabled)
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
        if (::peer.isInitialized) peer.dispose()
        observer.transport?.dispose()
        mic?.dispose()
        source?.dispose()
        factory.dispose()
        egl.release()
        audio.mode = oldMode
    }
}
