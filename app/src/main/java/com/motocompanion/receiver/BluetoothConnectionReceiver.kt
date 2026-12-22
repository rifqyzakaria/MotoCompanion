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
import com.motocompanion.R
import com.motocompanion.util.RoadSyncBridge

/**
 * Mengikat siklus hidup H-Sync SEPENUHNYA pada koneksi Bluetooth dashboard motor.
 * - H-Sync HANYA menyala saat Bluetooth dashboard motor terhubung (bukan saat intercom/earbuds saja).
 * - Saat Bluetooth dashboard terputus atau Bluetooth HP dimatikan, pemutar & H-Sync langsung berhenti otomatis.
 */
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
                    showDisconnectToastDebounced(context, context.getString(R.string.toast_bt_off_disconnected))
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
        val isBikeDashboard = RoadSyncBridge.isDashboardDevice(context, deviceName)
        val isIntercom = RoadSyncBridge.isIntercomDeviceName(deviceName)

        when (action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                Log.i(tag, "Bluetooth ACL connected: $deviceName (isBikeDashboard=$isBikeDashboard, isIntercom=$isIntercom)")

                if (RoadSyncBridge.isAndroidAutoConnected(context)) {
                    Log.i(tag, "Android Auto aktif -> H-Sync tidak dijalankan.")
                    RoadSyncBridge.stopAllServices(context, "Android Auto aktif")
                    return
                }

                // ATURAN UTAMA: H-Sync HANYA menyala ketika Bluetooth DASHBOARD motor terhubung!
                if (isBikeDashboard) {
                    RoadSyncBridge.onBluetoothDeviceConnected(deviceName)
                    if (RoadSyncBridge.isAutoStartEnabled(context)) {
                        RoadSyncBridge.startAllServices(context, "Bluetooth Dashboard $deviceName")
                        Toast.makeText(
                            context,
                            context.getString(R.string.toast_dashboard_connected, deviceName),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                } else if (isIntercom && (RoadSyncBridge.isRoadSyncActive || RoadSyncBridge.getConnectedDashboardName(context) != null)) {
                    // Intercom tersambung saat dashboard motor sudah aktif -> terapkan volume aman 20%
                    RoadSyncBridge.applyHeadunitMusicVolume(context)
                }
            }

            BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
            BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> {
                val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED)
                if (state == BluetoothProfile.STATE_CONNECTED && !RoadSyncBridge.isAndroidAutoConnected(context)) {
                    if (isBikeDashboard) {
                        RoadSyncBridge.onBluetoothDeviceConnected(deviceName)
                        if (RoadSyncBridge.isAutoStartEnabled(context)) {
                            RoadSyncBridge.startAllServices(context, "Bluetooth Profile Dashboard $deviceName")
                        }
                        if (action == BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED) {
                            RoadSyncBridge.applyHeadunitMusicVolume(context)
                        }
                    } else if (isIntercom && action == BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED) {
                        // Hanya atur volume jika dashboard motor sedang aktif; JANGAN nyalakan H-Sync dari intercom saja
                        if (RoadSyncBridge.isRoadSyncActive || RoadSyncBridge.getConnectedDashboardName(context) != null) {
                            RoadSyncBridge.applyHeadunitMusicVolume(context)
                        }
                    }
                } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                    handleDeviceDisconnected(context, deviceName, isBikeDashboard, isIntercom, action)
                }
            }

            BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                handleDeviceDisconnected(context, deviceName, isBikeDashboard, isIntercom, action)
            }
        }
    }

    private fun handleDeviceDisconnected(
        context: Context,
        deviceName: String,
        isBikeDashboard: Boolean,
        isIntercom: Boolean,
        sourceAction: String
    ) {
        Log.i(tag, "Bluetooth disconnected ($sourceAction): $deviceName (isBikeDashboard=$isBikeDashboard, isIntercom=$isIntercom)")

        if (isBikeDashboard) {
            RoadSyncBridge.onBluetoothDeviceDisconnected(deviceName)
            RoadSyncBridge.disconnectPlayerOnBluetoothLost(context, "Dashboard motor $deviceName terputus ($sourceAction)")
            showDisconnectToastDebounced(
                context,
                context.getString(R.string.toast_dashboard_disconnected, deviceName)
            )
            return
        }

        // Pengaman tambahan: jika perangkat non-intercom terputus saat H-Sync aktif, verifikasi ulang link dashboard
        if (!isIntercom && (RoadSyncBridge.isRoadSyncActive || RoadSyncBridge.isCompanionActive(context))) {
            RoadSyncBridge.onBluetoothDeviceDisconnected(deviceName)
            if (RoadSyncBridge.probeDashboardLink(context) == false) {
                RoadSyncBridge.clearConnectedTargetDevices()
                RoadSyncBridge.disconnectPlayerOnBluetoothLost(context, "Link dashboard hilang setelah $deviceName terputus")
                showDisconnectToastDebounced(
                    context,
                    context.getString(R.string.toast_dashboard_disconnected, deviceName.ifBlank { "Dashboard" })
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
