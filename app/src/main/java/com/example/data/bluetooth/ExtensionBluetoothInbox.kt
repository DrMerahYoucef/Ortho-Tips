package com.example.data.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.data.sms.BankSmsInbox
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Paired Bluetooth devices and connect/disconnect events waiting for extensions
 * holding the `bluetooth` permission (see docs/extensions/guide.md).
 *
 * Mirrors [BankSmsInbox]:
 * - [BluetoothEventReceiver] records ACL connect/disconnect events only while
 *   at least one installed extension holds `bluetooth`.
 * - Each extension can filter to specific MAC addresses ([setTrackedDevices]),
 *   e.g. only the user's car stereo rather than headphones.
 * - Extensions read unacknowledged events ([pending]) and advance their cursor
 *   with [ack].
 */
class ExtensionBluetoothInbox(context: Context) {

    private val app = context.applicationContext
    private val prefs get() = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val bluetoothManager: BluetoothManager? =
        app.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager

    /** Updates the installed extensions allowed to receive Bluetooth events. */
    fun setConsumers(bluetoothIds: Collection<String>, locationAndBluetoothIds: Collection<String> = emptySet()) {
        prefs.edit()
            .putStringSet(KEY_CONSUMERS, bluetoothIds.toSet())
            .putStringSet(KEY_LOCATION_CONSUMERS, locationAndBluetoothIds.toSet())
            .apply()
    }

    fun consumers(): Set<String> = prefs.getStringSet(KEY_CONSUMERS, emptySet()).orEmpty()

    fun locationConsumers(): Set<String> = prefs.getStringSet(KEY_LOCATION_CONSUMERS, emptySet()).orEmpty()

    fun bluetoothGranted(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || granted(Manifest.permission.BLUETOOTH_CONNECT)

    fun notificationsAllowed(): Boolean =
        NotificationManagerCompat.from(app).areNotificationsEnabled() &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || granted(Manifest.permission.POST_NOTIFICATIONS))

    fun isEnabled(): Boolean = runCatching { bluetoothManager?.adapter?.isEnabled == true }.getOrDefault(false)

    fun status(): JSONObject = JSONObject()
        .put("available", bluetoothManager?.adapter != null)
        .put("enabled", isEnabled())
        .put("granted", bluetoothGranted())
        .put("notifications", notificationsAllowed())

    /** Returns paired/bonded Bluetooth devices sorted by name. */
    @SuppressLint("MissingPermission")
    fun pairedDevices(): JSONArray {
        check(bluetoothGranted()) { "Bluetooth access not granted" }
        val adapter = bluetoothManager?.adapter ?: return JSONArray()
        val bonded = runCatching { adapter.bondedDevices.orEmpty() }.getOrDefault(emptySet())
        val items = bonded.map { device ->
            val name = runCatching { device.name }.getOrNull().orEmpty()
                .ifBlank { app.getString(R.string.bt_unknown_device) }
            val address = runCatching { device.address }.getOrNull().orEmpty()
            val majorClass = runCatching { device.bluetoothClass?.majorDeviceClass ?: -1 }.getOrDefault(-1)
            val deviceType = runCatching { device.type }.getOrDefault(0)
            JSONObject()
                .put("name", name)
                .put("address", normalizeAddress(address))
                .put("type", deviceType)
                .put("majorClass", majorClass)
                .put("bondState", device.bondState)
        }.sortedBy { it.optString("name").lowercase(Locale.ROOT) }

        return JSONArray().apply { items.forEach { put(it) } }
    }

    /** Optional per-extension device MAC filter; empty means receive all devices. */
    fun setTrackedDevices(extensionId: String, addresses: Collection<String>): JSONArray {
        val normalized = addresses.map(::normalizeAddress).filter { it.isNotBlank() }.toSet()
        prefs.edit().putStringSet(KEY_TRACKED + extensionId, normalized).apply()
        return JSONArray(normalized.sorted())
    }

    fun getTrackedDevices(extensionId: String): JSONArray {
        val list = prefs.getStringSet(KEY_TRACKED + extensionId, emptySet()).orEmpty().sorted()
        return JSONArray(list)
    }

    fun clearExtension(extensionId: String) {
        prefs.edit()
            .remove(KEY_TRACKED + extensionId)
            .remove(KEY_CURSOR + extensionId)
            .apply()
    }

    /** True when at least one installed consumer tracks [address] (or has no filter). */
    fun shouldNotifyForDevice(address: String): Boolean {
        val ids = consumers()
        if (ids.isEmpty()) return false
        return ids.any { id ->
            matchesTracked(address, prefs.getStringSet(KEY_TRACKED + id, emptySet()).orEmpty())
        }
    }

    @Synchronized
    fun recordEvent(
        event: String,
        name: String,
        address: String,
        timestamp: Long = System.currentTimeMillis(),
        location: JSONObject? = null
    ): JSONObject {
        val entries = entries()
        val seq = prefs.getLong(KEY_NEXT_SEQ, 1L)
        val entry = JSONObject()
            .put("seq", seq)
            .put("id", "bt:$seq")
            .put("event", event)
            .put("name", name.ifBlank { app.getString(R.string.bt_unknown_device) })
            .put("address", normalizeAddress(address))
            .put("timestamp", timestamp)
            .put("location", location ?: JSONObject.NULL)
        entries.put(entry)
        val kept = JSONArray()
        for (i in maxOf(0, entries.length() - MAX_ENTRIES) until entries.length()) {
            kept.put(entries.get(i))
        }
        prefs.edit()
            .putString(KEY_ENTRIES, kept.toString())
            .putLong(KEY_NEXT_SEQ, seq + 1L)
            .commit()
        arrivalsFlow.tryEmit(Unit)
        return entry
    }

    /** Unacknowledged events for [extensionId], oldest first, filtered by its tracked devices. */
    fun pending(extensionId: String): JSONArray {
        val cursor = prefs.getLong(KEY_CURSOR + extensionId, 0L)
        val tracked = prefs.getStringSet(KEY_TRACKED + extensionId, emptySet()).orEmpty()
        val entries = entries()
        val out = JSONArray()
        for (i in 0 until entries.length()) {
            val e = entries.optJSONObject(i) ?: continue
            if (e.optLong("seq") > cursor && matchesTracked(e.optString("address"), tracked)) {
                out.put(e)
            }
        }
        return out
    }

    /** Recent events matching [extensionId]'s tracked devices, oldest first. */
    fun history(extensionId: String, limit: Int = DEFAULT_HISTORY_LIMIT): JSONArray {
        val clamped = limit.coerceIn(1, MAX_ENTRIES)
        val tracked = prefs.getStringSet(KEY_TRACKED + extensionId, emptySet()).orEmpty()
        val entries = entries()
        val matched = ArrayList<JSONObject>()
        for (i in entries.length() - 1 downTo 0) {
            val e = entries.optJSONObject(i) ?: continue
            if (matchesTracked(e.optString("address"), tracked)) {
                matched += e
                if (matched.size >= clamped) break
            }
        }
        return JSONArray().apply { matched.asReversed().forEach { put(it) } }
    }

    fun ack(extensionId: String, upTo: Long) {
        val current = prefs.getLong(KEY_CURSOR + extensionId, 0L)
        if (upTo > current) prefs.edit().putLong(KEY_CURSOR + extensionId, upTo).apply()
    }

    /** Shows a notification when a tracked device disconnects; tapping opens the extension. */
    fun notifyDisconnected(entry: JSONObject) {
        if (!notificationsAllowed()) return
        val address = entry.optString("address")
        val target = findTargetConsumer(address) ?: return
        val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, app.getString(R.string.bt_notif_channel), NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
        val deviceName = entry.optString("name").ifBlank { app.getString(R.string.bt_unknown_device) }
        val hasLocation = entry.has("location") && !entry.isNull("location")
        val title = app.getString(R.string.bt_notif_disconnected, deviceName)
        val text = app.getString(if (hasLocation) R.string.bt_notif_saved_location else R.string.bt_notif_open_extension)

        val open = Intent(app, MainActivity::class.java)
            .putExtra(BankSmsInbox.EXTRA_OPEN_EXTENSION, target)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val pending = PendingIntent.getActivity(
            app,
            NOTIFICATION_BASE + (entry.optLong("seq").toInt() and 0x0FFF),
            open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(app, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_car_location)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        runCatching {
            NotificationManagerCompat.from(app).notify(NOTIFICATION_BASE + entry.optLong("seq").toInt(), notification)
        }
    }

    private fun findTargetConsumer(address: String): String? {
        val ids = consumers().sorted()
        val explicitMatch = ids.firstOrNull { id ->
            val tracked = prefs.getStringSet(KEY_TRACKED + id, emptySet()).orEmpty()
            tracked.isNotEmpty() && matchesTracked(address, tracked)
        }
        if (explicitMatch != null) return explicitMatch
        return ids.firstOrNull { id ->
            prefs.getStringSet(KEY_TRACKED + id, emptySet()).orEmpty().isEmpty()
        }
    }

    private fun entries(): JSONArray =
        runCatching { JSONArray(prefs.getString(KEY_ENTRIES, "[]")) }.getOrDefault(JSONArray())

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(app, permission) == PackageManager.PERMISSION_GRANTED

    companion object {
        const val EVENT_CONNECTED = "connected"
        const val EVENT_DISCONNECTED = "disconnected"

        private const val PREFS = "extension_bluetooth_inbox"
        private const val KEY_ENTRIES = "entries"
        private const val KEY_NEXT_SEQ = "next_seq"
        private const val KEY_CONSUMERS = "consumers"
        private const val KEY_LOCATION_CONSUMERS = "location_consumers"
        private const val KEY_CURSOR = "cursor."
        private const val KEY_TRACKED = "tracked."
        private const val MAX_ENTRIES = 200
        private const val DEFAULT_HISTORY_LIMIT = 50
        private const val CHANNEL = "bluetooth_events"
        private const val NOTIFICATION_BASE = 75_000

        private val arrivalsFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 8)

        /** Emits whenever a Bluetooth event is recorded while the app is running. */
        val arrivals: SharedFlow<Unit> = arrivalsFlow.asSharedFlow()

        fun normalizeAddress(address: String?): String =
            address.orEmpty().trim().uppercase(Locale.ROOT)

        fun matchesTracked(address: String, trackedAddresses: Set<String>): Boolean {
            if (trackedAddresses.isEmpty()) return true
            val normalized = normalizeAddress(address)
            return trackedAddresses.any { normalizeAddress(it) == normalized }
        }
    }
}
