package tw.roadguard.aegis.service

import org.junit.Assert.*
import org.junit.Test

class BluetoothAutoStartTest {
    @Test
    fun shouldTriggerOnlyWhenEnabledAndAddressMatchesIgnoringCase() {
        assertFalse(BluetoothAutoStartReceiver.shouldTriggerForDevice(false, "AA:BB:CC:DD:EE:FF", "AA:BB:CC:DD:EE:FF"))
        assertFalse(BluetoothAutoStartReceiver.shouldTriggerForDevice(true, null, "AA:BB:CC:DD:EE:FF"))
        assertFalse(BluetoothAutoStartReceiver.shouldTriggerForDevice(true, "AA:BB:CC:DD:EE:FF", null))
        assertFalse(BluetoothAutoStartReceiver.shouldTriggerForDevice(true, "AA:BB:CC:DD:EE:FF", "11:22:33:44:55:66"))
        assertTrue(BluetoothAutoStartReceiver.shouldTriggerForDevice(true, "AA:BB:CC:DD:EE:FF", "aa:bb:cc:dd:ee:ff"))
    }
}
