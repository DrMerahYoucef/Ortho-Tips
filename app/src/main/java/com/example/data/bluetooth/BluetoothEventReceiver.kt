package com.example.data.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.IntentCompat
import com.example.data.location.ExtensionLocationService

/**
 * Receives system Bluetooth ACL connect/disconnect broadcasts and forwards them
 * to extensions holding the `bluetooth` permission.
 *
 * When a tracked device disconnects and a consumer also holds `location` (with
 * Android location permission granted), it attempts to attach the current GPS
 * coordinates (falling back to last-known location) inside [goAsync].
 */
class BluetoothEventReceiver : BroadcastReceiver() {

    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context, intent: Intent) {
        val event = when (intent.action) {
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> ExtensionBluetoothInbox.EVENT_DISCONNECTED
            BluetoothDevice.ACTION_ACL_CONNECTED -> ExtensionBluetoothInbox.EVENT_CONNECTED
            else -> return
        }

        val inbox = ExtensionBluetoothInbox(context)
        if (inbox.consumers().isEmpty()) return

        val device = IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            ?: return
        val address = runCatching { device.address }.getOrNull().orEmpty()
        val name = if (inbox.bluetoothGranted()) {
            runCatching { device.name }.getOrNull().orEmpty()
        } else {
            ""
        }
        val timestamp = System.currentTimeMillis()

        if (event == ExtensionBluetoothInbox.EVENT_CONNECTED) {
            inbox.recordEvent(event, name, address, timestamp, location = null)
            return
        }

        if (!inbox.shouldNotifyForDevice(address)) {
            inbox.recordEvent(event, name, address, timestamp, location = null)
            return
        }

        val locationService = ExtensionLocationService(context)
        val shouldCaptureLocation = inbox.locationConsumers().isNotEmpty() && locationService.hasAnyLocationPermission()
        if (!shouldCaptureLocation) {
            val entry = inbox.recordEvent(event, name, address, timestamp, location = null)
            inbox.notifyDisconnected(entry)
            return
        }

        val pendingResult = goAsync()
        Thread {
            try {
                val location = runCatching {
                    locationService.getCurrent(highAccuracy = true, timeoutMs = DISCONNECT_LOCATION_TIMEOUT_MS)
                }.getOrElse {
                    runCatching { locationService.getLastKnown() }.getOrNull()
                }
                val entry = inbox.recordEvent(event, name, address, timestamp, location = location)
                inbox.notifyDisconnected(entry)
            } finally {
                pendingResult.finish()
            }
        }.start()
    }

    private companion object {
        const val DISCONNECT_LOCATION_TIMEOUT_MS = 4_500L
    }
}
