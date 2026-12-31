package com.concord.android

import android.app.Application
import android.media.*
import android.media.AudioDeviceInfo.*
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.*
import livekit.org.webrtc.audio.JavaAudioDeviceModule

internal data class Device(val id: Int, val label: String)

private fun AudioDeviceInfo.label() = when (type) {
    TYPE_BUILTIN_MIC -> "Microfone do celular"
    TYPE_BUILTIN_SPEAKER -> "Alto-falante"
    TYPE_BUILTIN_EARPIECE -> "Auricular"
    TYPE_BLUETOOTH_SCO, TYPE_BLE_HEADSET, TYPE_HEARING_AID -> "Bluetooth · $productName"
    TYPE_WIRED_HEADSET, TYPE_WIRED_HEADPHONES -> "Fone com fio"
    else -> productName.toString()
}

// Newer device type constants are only compared to values reported by the OS.
@android.annotation.SuppressLint("InlinedApi")
internal fun preferredOutput(devices: List<Pair<Int, Int>>, selected: Int?): Int? {
    if (devices.any { it.first == selected }) return selected
    val priority = listOf(TYPE_BLE_HEADSET, TYPE_BLUETOOTH_SCO, TYPE_HEARING_AID,
        TYPE_WIRED_HEADSET, TYPE_WIRED_HEADPHONES, TYPE_USB_HEADSET, TYPE_USB_DEVICE)
    return priority.firstNotNullOfOrNull { type -> devices.firstOrNull { it.second == type }?.first }
}

@Suppress("DEPRECATION")
internal class CallAudio(app: Application) : AudioDeviceCallback() {
    private val manager = app.getSystemService(AudioManager::class.java)
    private val previousMode = manager.mode
    private val previousSpeaker = manager.isSpeakerphoneOn
    private val previousSco = manager.isBluetoothScoOn
    val module = JavaAudioDeviceModule.builder(app).createAudioDeviceModule()
    var inputs by mutableStateOf(emptyList<Device>())
        private set
    var outputs by mutableStateOf(emptyList<Device>())
        private set
    var input by mutableStateOf<Int?>(null)
        private set
    var output by mutableStateOf<Int?>(null)
        private set
    var warning by mutableStateOf("")
        private set
    private var active = true
    private var applied: Int? = null
    private var preferredMic: Int? = null

    init {
        manager.mode = AudioManager.MODE_IN_COMMUNICATION
        manager.registerAudioDeviceCallback(this, Handler(Looper.getMainLooper()))
        refresh()
    }

    override fun onAudioDevicesAdded(added: Array<AudioDeviceInfo>) = refresh()
    override fun onAudioDevicesRemoved(removed: Array<AudioDeviceInfo>) = refresh()

    fun selectInput(id: Int?) {
        input = id
        refresh()
    }

    fun selectOutput(id: Int?) {
        output = id
        refresh()
    }

    @android.annotation.SuppressLint("InlinedApi")
    fun refresh() {
        if (!active) return
        val sources = manager.getDevices(AudioManager.GET_DEVICES_INPUTS).filter {
            it.type in listOf(TYPE_BUILTIN_MIC, TYPE_WIRED_HEADSET, TYPE_USB_DEVICE,
                TYPE_USB_HEADSET, TYPE_BLUETOOTH_SCO, TYPE_BLE_HEADSET, TYPE_LINE_ANALOG)
        }
        val sinks = if (Build.VERSION.SDK_INT >= 31) manager.availableCommunicationDevices
            else manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter {
                it.type in listOf(TYPE_BUILTIN_SPEAKER, TYPE_BUILTIN_EARPIECE, TYPE_BLUETOOTH_SCO,
                    TYPE_WIRED_HEADSET, TYPE_WIRED_HEADPHONES, TYPE_USB_HEADSET)
            }
        inputs = sources.map { Device(it.id, it.label()) }
        outputs = sinks.map { Device(it.id, it.label()) }
        val source = sources.find { it.id == input }
        input = source?.id
        if (outputs.none { it.id == output }) output = null
        val id = preferredOutput(sinks.map { it.id to it.type }, output)
        val sink = sinks.find { it.id == id }
        // WebRTC's public setter dereferences null. Leave the initial route to Android,
        // then follow the selected headset when returning from a manual override.
        val mic = source ?: if (preferredMic != null) {
            sources.find { it.type == sink?.type } ?: sources.find { it.type == TYPE_BUILTIN_MIC }
        } else null
        if (mic != null && preferredMic != mic.id) {
            module.setPreferredInputDevice(mic)
            preferredMic = mic.id
        }
        if (id == applied && warning.isEmpty()) return
        val accepted = try {
            if (Build.VERSION.SDK_INT >= 31) {
                if (sink == null) { manager.clearCommunicationDevice(); true }
                else manager.setCommunicationDevice(sink)
            } else {
                val sco = sink?.type == TYPE_BLUETOOTH_SCO
                if (sco) manager.startBluetoothSco() else if (manager.isBluetoothScoOn) manager.stopBluetoothSco()
                manager.isBluetoothScoOn = sco
                manager.isSpeakerphoneOn = sink?.type == TYPE_BUILTIN_SPEAKER
                true
            }
        } catch (_: SecurityException) {
            false
        } catch (_: IllegalArgumentException) {
            // A headset can disconnect between enumeration and selection.
            false
        }
        warning = if (accepted) "" else "O Android recusou essa saída. Escolha outra."
        if (accepted) applied = id
    }

    fun close() {
        active = false
        manager.unregisterAudioDeviceCallback(this)
        if (Build.VERSION.SDK_INT >= 31) {
            if (applied != null) manager.clearCommunicationDevice()
        } else {
            if (!previousSco && manager.isBluetoothScoOn) manager.stopBluetoothSco()
            manager.isBluetoothScoOn = previousSco
            manager.isSpeakerphoneOn = previousSpeaker
        }
        manager.mode = previousMode
        module.release()
    }
}
