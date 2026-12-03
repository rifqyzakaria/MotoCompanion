package com.motocompanion.receiver

import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import android.widget.Toast
import com.motocompanion.util.RoadSyncBridge

class BluetoothConnectionReceiver : BroadcastReceiver() {

    private val tag = "MotoBtReceiver"

    companion object {
        @Volatile
        private var lastDisconnectToastMs: Long = 0L
        private const val TOAST_DEBOUNCE_MS = 2500L
    }

    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null || intent == null) return

        val action = intent.action

        // Tangani saat Bluetooth HP dimatikan sepenuhnya
        if (action == BluetoothAdapter.ACTION_STATE_CHANGED) {
            val adapterState = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            if (adapterState == BluetoothAdapter.STATE_OFF || adapterState == BluetoothAdapter.STATE_TURNING_OFF) {
                Log.i(tag, "Bluetooth HP dimatikan (state=$adapterState) -> Memutus pemutar & menghentikan H-Sync")
                RoadSyncBridge.clearConnectedTargetDevices()
                val wasActive = RoadSyncBridge.isRoadSyncActive || RoadSyncBridge.isCompanionActive(context)
                RoadSyncBridge.disconnectPlayerOnBluetoothLost(context, "Bluetooth HP dimatikan")
                if (wasActive) {
                    showDisconnectToastDebounced(context, "🏍️ Bluetooth dimatikan. Pemutar musik & H-Sync terputus otomatis.")
                }
            }
            return
        }

        @Suppress("DEPRECATION")
        val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }

        val deviceName = try { device?.name ?: "" } catch (_: SecurityException) { "" }
        val isBikeDashboard = RoadSyncBridge.isBikeDashboardDeviceName(deviceName)
        val isTargetDevice = RoadSyncBridge.isTargetDeviceName(deviceName)

        when (action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                Log.i(tag, "Bluetooth ACL connected: $deviceName (isTarget=$isTargetDevice, isBike=$isBikeDashboard)")

                if (RoadSyncBridge.isAndroidAutoConnected(context)) {
                    Log.i(tag, "🚗 Android Auto / Mobil aktif. H-Sync tidak dijalankan.")
                    RoadSyncBridge.stopAllServices(context, "Android Auto aktif")
                    return
                }

                if (isTargetDevice) {
                    RoadSyncBridge.onBluetoothDeviceConnected(deviceName)
                    if (RoadSyncBridge.isAutoStartEnabled(context)) {
                        RoadSyncBridge.startAllServices(context, "Bluetooth Headunit $deviceName")

                        Toast.makeText(
                            context,
                            "🏍️ Terhubung ke $deviceName! Volume 20% & GPS Realtime aktif.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }

            BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
            BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> {
                val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED)
                if (state == BluetoothProfile.STATE_CONNECTED && isTargetDevice && !RoadSyncBridge.isAndroidAutoConnected(context)) {
                    if (action == BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED) {
                        Log.i(tag, "Bluetooth A2DP audio route aktif untuk $deviceName -> Menerapkan volume 20%")
                        RoadSyncBridge.onBluetoothDeviceConnected(deviceName)
                        RoadSyncBridge.applyHeadunitMusicVolume(context)
                    }
                } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                    handleDeviceDisconnected(context, deviceName, isBikeDashboard, isTargetDevice, action)
                }
            }

            BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                handleDeviceDisconnected(context, deviceName, isBikeDashboard, isTargetDevice, action)
            }
        }
    }

    private fun handleDeviceDisconnected(
        context: Context,
        deviceName: String,
        isBikeDashboard: Boolean,
        isTargetDevice: Boolean,
        sourceAction: String
    ) {
        Log.i(tag, "Bluetooth disconnected ($sourceAction): $deviceName (isBike=$isBikeDashboard, isTarget=$isTargetDevice)")

        if (isBikeDashboard) {
            // Dashboard motor terputus dari HP -> LANGSUNG putus/jeda pemutar & matikan H-Sync
            // meskipun intercom helm masih menyala di telinga pengendara.
            RoadSyncBridge.onBluetoothDeviceDisconnected(deviceName)
            RoadSyncBridge.disconnectPlayerOnBluetoothLost(context, "Dashboard motor $deviceName terputus ($sourceAction)")
            showDisconnectToastDebounced(
                context,
                "🏍️ Terputus dari $deviceName. Pemutar musik & H-Sync dinonaktifkan otomatis."
            )
            return
        }

        if (isTargetDevice) {
            RoadSyncBridge.onBluetoothDeviceDisconnected(deviceName)
            // Jika tidak ada perangkat motor/helm target lain yang masih terhubung, putus pemutar & matikan H-Sync
            if (RoadSyncBridge.getConnectedDeviceName(context, excludeDeviceName = deviceName) == null) {
                RoadSyncBridge.disconnectPlayerOnBluetoothLost(context, "Bluetooth $deviceName terputus ($sourceAction)")
                showDisconnectToastDebounced(
                    context,
                    "🏍️ Terputus dari $deviceName. Pemutar musik & H-Sync dinonaktifkan otomatis."
                )
            }
        }
    }

    private fun showDisconnectToastDebounced(context: Context, message: String) {
        val now = System.currentTimeMillis()
        if (now - lastDisconnectToastMs >= TOAST_DEBOUNCE_MS) {
            lastDisconnectToastMs = now
            try {
                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {}
        }
    }
}
