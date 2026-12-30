package com.concord.android

import android.app.Application
import android.content.Intent
import io.livekit.android.room.track.screencapture.ScreenCaptureParams
import io.livekit.android.LiveKit
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.room.track.Track
import io.livekit.android.room.track.VideoTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import livekit.org.webrtc.SurfaceViewRenderer
import org.json.JSONObject

// Detach before releasing the peer, including when Compose is still displaying the view.
class Screen(
    private val attach: (SurfaceViewRenderer) -> Unit,
    private val detach: (SurfaceViewRenderer) -> Unit
) {
    private var view: SurfaceViewRenderer? = null
    fun show(renderer: SurfaceViewRenderer) {
        view = renderer
        attach(renderer)
    }
    fun clear() {
        view?.let(detach)
        view = null
    }
}

interface Media {
    suspend fun connect()
    suspend fun subscribe(tracks: List<JSONObject>) {}
    suspend fun microphone(enabled: Boolean)
    suspend fun broadcast(permission: Intent, stopped: () -> Unit)
    suspend fun stopBroadcast()
    fun close()
}

class LiveMedia(
    app: Application, private val api: Api, private val scope: CoroutineScope,
    private val display: (Screen?) -> Unit, private val failed: () -> Unit
) : Media {
    private val room = LiveKit.create(app)
    private val shares = linkedMapOf<VideoTrack, Screen>()

    override suspend fun connect() {
        val auth = api.request("livekit/token", json())
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            room.events.collect { event ->
                when (event) {
                    is RoomEvent.TrackSubscribed -> {
                        val video = event.track as? VideoTrack
                        if (video != null && event.publication.source == Track.Source.SCREEN_SHARE) {
                            shares[video] = Screen({
                                room.initVideoRenderer(it)
                                video.addRenderer(it)
                            }, { video.removeRenderer(it) })
                            display(shares.values.first())
                        }
                    }
                    is RoomEvent.TrackUnsubscribed -> {
                        val video = event.track as? VideoTrack
                        if (video != null) {
                            shares.remove(video)?.clear()
                            display(shares.values.firstOrNull())
                        }
                    }
                    is RoomEvent.Disconnected -> failed()
                    else -> Unit
                }
            }
        }
        room.connect(auth.getString("url"), auth.getString("token"))
    }

    override suspend fun microphone(enabled: Boolean) {
        check(room.localParticipant.setMicrophoneEnabled(enabled))
    }

    override suspend fun broadcast(permission: Intent, stopped: () -> Unit) {
        val params = ScreenCaptureParams(permission, onStop = stopped)
        check(room.localParticipant.setScreenShareEnabled(true, params))
    }

    override suspend fun stopBroadcast() {
        room.localParticipant.setScreenShareEnabled(false)
    }

    override fun close() {
        shares.values.forEach { it.clear() }
        room.disconnect()
        room.release()
    }
}
