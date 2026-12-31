package com.concord.android

import android.media.AudioDeviceInfo.*
import org.junit.Assert.*
import org.junit.Test

class CallMediaTest {
    @Test fun rotatesWithoutStretchingOrUpscaling() {
        assertEquals(576 to 1280, captureSize(1080, 2400))
        assertEquals(1280 to 576, captureSize(2400, 1080))
        assertEquals(640 to 358, captureSize(641, 359))
        assertEquals(2 to 1280, captureSize(1, 4096))
    }

    @Test fun automaticPrefersHeadsetsAndRespectsManualOverride() {
        val phone = listOf(1 to TYPE_BUILTIN_SPEAKER, 2 to TYPE_BUILTIN_EARPIECE)
        val wired = phone + (3 to TYPE_WIRED_HEADSET)
        val bluetooth = wired + (4 to TYPE_BLUETOOTH_SCO)
        assertEquals(4, preferredOutput(bluetooth, null))
        assertEquals(1, preferredOutput(bluetooth, 1))
        assertEquals(3, preferredOutput(wired, 4))
        assertNull(preferredOutput(phone, 4))
        assertEquals(5, preferredOutput(bluetooth + (5 to TYPE_BLE_HEADSET), null))
    }
}
