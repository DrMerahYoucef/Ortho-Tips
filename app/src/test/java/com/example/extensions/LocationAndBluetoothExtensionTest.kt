package com.example.extensions

import android.content.Context
import android.location.Location
import androidx.test.core.app.ApplicationProvider
import com.example.data.bluetooth.ExtensionBluetoothInbox
import com.example.data.extensions.ExtensionMetadata
import com.example.data.extensions.ExtensionPermission
import com.example.data.location.ExtensionLocationService
import com.example.ui.screens.extensions.ExtensionBridge
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class LocationAndBluetoothExtensionTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("extension_bluetooth_inbox", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun permissionsParseAndBridgeVersionIsUpdated() {
        val parsed = ExtensionPermission.parseList("location, bluetooth, internet, import_export")
        assertEquals(
            setOf(
                ExtensionPermission.LOCATION,
                ExtensionPermission.BLUETOOTH,
                ExtensionPermission.INTERNET,
                ExtensionPermission.IMPORT_EXPORT
            ),
            parsed
        )
        assertTrue(ExtensionPermission.LOCATION.implemented)
        assertTrue(ExtensionPermission.BLUETOOTH.implemented)
        assertEquals(7, ExtensionBridge.BRIDGE_VERSION)
    }

    @Test
    fun directionsUrlAndCoordinateValidationWork() {
        assertTrue(ExtensionLocationService.isValidCoordinate(36.7538, 3.0588))
        assertFalse(ExtensionLocationService.isValidCoordinate(91.0, 3.0))
        assertFalse(ExtensionLocationService.isValidCoordinate(36.0, Double.NaN))

        assertEquals(
            "https://www.google.com/maps/dir/?api=1&destination=36.753800,3.058800&travelmode=walking",
            ExtensionLocationService.buildDirectionsUrl(36.7538, 3.0588, "w")
        )
        assertEquals(
            "https://www.google.com/maps/dir/?api=1&destination=36.753800,3.058800&travelmode=driving",
            ExtensionLocationService.buildDirectionsUrl(36.7538, 3.0588, "driving")
        )

        val geo = ExtensionLocationService.buildGeoUri(36.7538, 3.0588, "Ma Voiture")
        assertEquals("geo", geo.scheme)
        assertTrue(geo.toString().contains("36.753800,3.058800"))
    }

    @Test
    fun locationSelectionPrefersNewerOrSignificantlyMoreAccurateFix() {
        val oldFix = Location("gps").apply {
            latitude = 36.75
            longitude = 3.05
            accuracy = 20f
            time = 100_000L
        }
        val newerFix = Location("network").apply {
            latitude = 36.76
            longitude = 3.06
            accuracy = 35f
            time = 400_000L
        }
        assertEquals(newerFix, ExtensionLocationService.pickBetterLocation(newerFix, oldFix))

        val sameTimeMoreAccurate = Location("gps").apply {
            latitude = 36.751
            longitude = 3.051
            accuracy = 5f
            time = 101_000L
        }
        assertEquals(sameTimeMoreAccurate, ExtensionLocationService.pickBetterLocation(sameTimeMoreAccurate, oldFix))
        assertNull(ExtensionLocationService.pickBetterLocation(null, null))
    }

    @Test
    fun bluetoothInboxFiltersTrackedDevicesAndAcknowledgesQueue() {
        val inbox = ExtensionBluetoothInbox(context)
        inbox.setConsumers(
            bluetoothIds = listOf("ma-voiture"),
            locationAndBluetoothIds = listOf("ma-voiture")
        )
        inbox.setTrackedDevices("ma-voiture", listOf("aa:bb:cc:dd:ee:01"))

        val location = JSONObject()
            .put("latitude", 36.7538)
            .put("longitude", 3.0588)
            .put("accuracy", 8.0)

        inbox.recordEvent(
            event = ExtensionBluetoothInbox.EVENT_DISCONNECTED,
            name = "Headphones",
            address = "11:22:33:44:55:66",
            timestamp = 1_000L,
            location = null
        )
        val carEvent = inbox.recordEvent(
            event = ExtensionBluetoothInbox.EVENT_DISCONNECTED,
            name = "Car Radio",
            address = "AA:BB:CC:DD:EE:01",
            timestamp = 2_000L,
            location = location
        )

        assertFalse(inbox.shouldNotifyForDevice("11:22:33:44:55:66"))
        assertTrue(
            "consumers=${inbox.consumers()} tracked=${inbox.getTrackedDevices("ma-voiture")}",
            inbox.shouldNotifyForDevice("aa:bb:cc:dd:ee:01")
        )

        val pending = inbox.pending("ma-voiture")
        assertEquals(1, pending.length())
        assertEquals("Car Radio", pending.getJSONObject(0).getString("name"))
        assertEquals(36.7538, pending.getJSONObject(0).getJSONObject("location").getDouble("latitude"), 1e-6)

        inbox.ack("ma-voiture", carEvent.getLong("seq"))
        assertEquals(0, inbox.pending("ma-voiture").length())
        assertEquals(1, inbox.history("ma-voiture", 10).length())

        inbox.clearExtension("ma-voiture")
        assertEquals(0, inbox.getTrackedDevices("ma-voiture").length())
    }

    @Test
    fun carExtensionHtmlManifestHasRequiredPermissions() {
        val file = File("../docs/extensions/ma-voiture.html")
        assertTrue("Expected ma-voiture.html at ${file.absolutePath}", file.isFile)
        val manifest = ExtensionMetadata.manifestFor(file.readText(), file.name)
        assertEquals("ma-voiture", manifest.id)
        assertEquals(
            setOf(
                ExtensionPermission.LOCATION,
                ExtensionPermission.BLUETOOTH,
                ExtensionPermission.INTERNET,
                ExtensionPermission.IMPORT_EXPORT
            ),
            manifest.permissions
        )
    }
}
