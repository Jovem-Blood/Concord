package com.concord.android

import android.app.Application
import android.content.Intent
import android.content.ComponentCallbacks
import android.content.res.Configuration
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import io.livekit.android.room.track.LocalScreencastVideoTrack
import livekit.org.webrtc.ScreenCapturerAndroid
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
        clear()
        view = renderer
        attach(renderer)
    }
    fun clear(renderer: SurfaceViewRenderer? = view) {
        if (renderer !== view) return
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

internal class LiveMedia(
    private val app: Application, private val api: Api, private val scope: CoroutineScope,
    private val display: (Screen?) -> Unit, private val failed: () -> Unit, devices: CallAudio
) : Media {
    private val room = LiveKit.create(app, overrides = io.livekit.android.LiveKitOverrides(
        audioOptions = io.livekit.android.AudioOptions(
            audioHandler = io.livekit.android.audio.NoAudioHandler(),
            audioDeviceModule = devices.module
        )
    ))
    private var releaseResize: (() -> Unit)? = null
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
        // Keep publishing independent of renegotiation when a remote share starts or stops.
        room.connect(auth.getString("url"), auth.getString("token"),
            io.livekit.android.ConnectOptions(singlePeerConnection = false))
    }

    override suspend fun microphone(enabled: Boolean) {
        check(room.localParticipant.setMicrophoneEnabled(enabled))
    }

    override suspend fun broadcast(permission: Intent, stopped: () -> Unit) {
        val params = ScreenCaptureParams(permission, onStop = stopped)
        check(room.localParticipant.setScreenShareEnabled(true, params))
        val publication = room.localParticipant.getTrackPublication(Track.Source.SCREEN_SHARE)
        val track = publication?.track as? LocalScreencastVideoTrack ?: return
        val capture = track.capturer as? ScreenCapturerAndroid ?: return
        // LiveKit's orientation sensor can stay still when Android rotates the display
        // for a landscape-only app. Follow the projected content itself.
        val projection = capture.mediaProjection ?: return
        var active = true
        fun resize(width: Int, height: Int) {
            if (!active || width <= 0 || height <= 0) return
            capture.changeCaptureFormat(width, height, track.options.captureParams.maxFps)
        }
        if (Build.VERSION.SDK_INT >= 34) {
            val callback = object : MediaProjection.Callback() {
                override fun onCapturedContentResize(width: Int, height: Int) = resize(width, height)
                override fun onStop() { active = false }
            }
            projection.registerCallback(callback, Handler(Looper.getMainLooper()))
            releaseResize = {
                active = false
                projection.unregisterCallback(callback)
            }
        } else {
            val listener = object : ComponentCallbacks {
                override fun onConfigurationChanged(newConfig: Configuration) {
                    val metrics = app.resources.displayMetrics
                    resize(metrics.widthPixels, metrics.heightPixels)
                }
                override fun onLowMemory() {}
            }
            app.registerComponentCallbacks(listener)
            releaseResize = {
                active = false
                app.unregisterComponentCallbacks(listener)
            }
        }
    }

    override suspend fun stopBroadcast() {
        releaseResize?.invoke()
        releaseResize = null
        room.localParticipant.setScreenShareEnabled(false)
    }

    override fun close() {
        releaseResize?.invoke()
        releaseResize = null
        shares.values.forEach { it.clear() }
        room.disconnect()
        room.release()
    }
}
