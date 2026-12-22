package com.motocompanion.util

import android.Manifest
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import com.motocompanion.service.GpsTrackingService
import com.motocompanion.service.MediaSessionService
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.roundToInt

object RoadSyncBridge {

    private const val TAG = "RoadSyncBridge"

    const val PKG_HONDA_ROADSYNC = "com.honda.ms.dm.sab"
    val KNOWN_ROADSYNC_PACKAGES = listOf(
        "com.honda.ms.dm.sab",
        "com.honda.ms.hsvcs",
        "com.honda.auto.hsvcs"
    )

    private const val PREFS_NAME = "moto_roadsync_prefs"
    const val KEY_AUTO_START_BT = "auto_start_on_bluetooth"
    const val KEY_COMPANION_ACTIVE = "companion_service_active"
    const val KEY_MUSIC_PLAYER_ENABLED = "key_music_player_bridge_enabled"
    const val KEY_AUTO_VOLUME_20 = "key_auto_music_volume_20_percent"
    const val KEY_GPS_REALTIME_ENABLED = "key_gps_realtime_maps_enabled"
    const val KEY_NAV_COMPACT = "key_nav_compact_tft"
    private const val KEY_LEARNED_DASHBOARDS = "key_learned_dashboard_names"

    private const val DASHBOARD_WATCHDOG_INTERVAL_MS = 15_000L
    private const val DASHBOARD_WATCHDOG_MAX_MISSES = 2

    @Volatile
    private var learnedDashboardNames: Set<String>? = null
    @Volatile
    private var watchdogMissCount = 0
    private var watchdogRunnable: Runnable? = null

    const val ACTION_ROADSYNC_STATE_CHANGED = "com.motocompanion.ROADSYNC_STATE_CHANGED"
    const val ACTION_CAR_CONNECTION_UPDATED = "androidx.car.app.connection.action.CAR_CONNECTION_UPDATED"

    private const val TARGET_HEADUNIT_VOLUME_RATIO = 0.20f

    @Volatile
    var isRoadSyncActive: Boolean = false

    private val activeConnectedTargetDevices = CopyOnWriteArraySet<String>()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var sessionConnectTimestampMs: Long = 0L

    @Volatile
    private var hasAppliedSessionVolume: Boolean = false

    @Volatile
    private var lastBluetoothDisconnectTimestampMs: Long = 0L

    private const val BT_DISCONNECT_COOLDOWN_MS = 10_000L

    fun isInBluetoothDisconnectCooldown(): Boolean {
        val elapsed = System.currentTimeMillis() - lastBluetoothDisconnectTimestampMs
        return elapsed in 0..BT_DISCONNECT_COOLDOWN_MS
    }

    /**
     * Memeriksa apakah aplikasi resmi Honda RoadSync memiliki izin "Akses Notifikasi" (Notification Access) di Android.
     * Izin ini WAJIB dimiliki oleh Honda RoadSync sendiri agar Headunit motor dapat menampilkan:
     * 1. Navigasi Turn-by-Turn dari Google Maps
     * 2. Pesan masuk dari WhatsApp (bukan hanya SMS & telepon seluler biasa)
     */
    fun isRoadSyncNotificationAccessGranted(context: Context): Boolean {
        return try {
            val enabledListeners = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ) ?: return false
            KNOWN_ROADSYNC_PACKAGES.any { pkg -> enabledListeners.contains(pkg) }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Memeriksa apakah ponsel sedang terhubung ke mobil / Android Auto (Head Unit Mobil).
     */
    fun isAndroidAutoConnected(context: Context): Boolean {
        try {
            val uri = Uri.parse("content://androidx.car.app.connection")
            context.contentResolver.query(uri, arrayOf("CarConnectionState"), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val colIndex = cursor.getColumnIndex("CarConnectionState")
                    if (colIndex != -1) {
                        val state = cursor.getInt(colIndex)
                        if (state == 1 || state == 2) {
                            Log.i(TAG, "🚗 Android Auto terdeteksi aktif (state=$state)")
                            return true
                        }
                    }
                }
            }
        } catch (_: Exception) {}

        try {
            val uiModeManager = context.getSystemService(Context.UI_MODE_SERVICE) as? android.app.UiModeManager
            if (uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_CAR) {
                Log.i(TAG, "🚗 Car Mode terdeteksi aktif via UiModeManager")
                return true
            }
        } catch (_: Exception) {}

        return false
    }

    fun isMusicPlayerEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_MUSIC_PLAYER_ENABLED, true)
    }

    fun setMusicPlayerEnabled(context: Context, enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_MUSIC_PLAYER_ENABLED, enabled).apply()

        val pm = context.packageManager
        val state = if (enabled) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }

        val components = listOf(
            ComponentName(context, MediaSessionService::class.java),
            ComponentName(context, "com.spotify.music.libs.mediabrowserservice.SpotifyMediaBrowserService"),
            ComponentName(context, "com.spotify.mediabrowserservice.SpotifyMediaBrowserService"),
            ComponentName(context, "com.spotify.mediabrowserservice.mediabrowserservice.SpotifyMediaBrowserService")
        )

        for (comp in components) {
            try {
                pm.setComponentEnabledSetting(comp, state, PackageManager.DONT_KILL_APP)
            } catch (e: Exception) {
                Log.w(TAG, "Gagal mengubah status komponen ${comp.className}: ${e.message}")
            }
        }

        if (!enabled) {
            try {
                val stopIntent = Intent(context, MediaSessionService::class.java).apply {
                    action = MediaSessionService.ACTION_STOP_SERVICE
                }
                context.startService(stopIntent)
                MediaSessionService.sharedMediaSession?.isActive = false
            } catch (_: Exception) {}
        } else {
            if (isCompanionActive(context) || isRoadSyncActive || getConnectedDashboardName(context) != null) {
                startMediaService(context)
            }
        }
    }

    fun isAutoVolume20Enabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_AUTO_VOLUME_20, true)
    }

    fun setAutoVolume20Enabled(context: Context, enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_AUTO_VOLUME_20, enabled).apply()
        if (enabled && (isRoadSyncActive || getConnectedDashboardName(context) != null)) {
            hasAppliedSessionVolume = false
            applyHeadunitMusicVolume(context, forceApply = true)
        }
    }

    fun isGpsRealtimeEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_GPS_REALTIME_ENABLED, true)
    }

    fun setGpsRealtimeEnabled(context: Context, enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_GPS_REALTIME_ENABLED, enabled).apply()
        if (enabled && (isRoadSyncActive || isCompanionActive(context) || getConnectedDashboardName(context) != null)) {
            startGpsService(context)
        } else if (!enabled) {
            try {
                context.stopService(Intent(context, GpsTrackingService::class.java))
            } catch (_: Exception) {}
        }
    }

    fun isNavCompactEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_NAV_COMPACT, true)
    }

    fun setNavCompactEnabled(context: Context, enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_NAV_COMPACT, enabled).apply()
        if (!enabled) {
            MediaSessionService.setNavigationInstruction(null)
        }
    }

    fun applyHeadunitMusicVolume(context: Context, forceApply: Boolean = false) {
        if (!isAutoVolume20Enabled(context)) return

        val now = System.currentTimeMillis()
        val isWithinInitialConnectWindow = (now - sessionConnectTimestampMs) <= 15_000L

        if (!forceApply && hasAppliedSessionVolume && !isWithinInitialConnectWindow) {
            return
        }

        val appCtx = context.applicationContext
        setMusicStreamTo20Percent(appCtx)

        if (!hasAppliedSessionVolume || forceApply) {
            hasAppliedSessionVolume = true
            sessionConnectTimestampMs = now
            mainHandler.postDelayed({
                if (isRoadSyncActive || isCompanionActive(appCtx)) {
                    setMusicStreamTo20Percent(appCtx)
                }
            }, 1200L)
            mainHandler.postDelayed({
                if (isRoadSyncActive || isCompanionActive(appCtx)) {
                    setMusicStreamTo20Percent(appCtx)
                }
            }, 2600L)
        }
    }

    private fun setMusicStreamTo20Percent(context: Context) {
        try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (maxVol <= 0) return

            val targetVol = (maxVol * TARGET_HEADUNIT_VOLUME_RATIO).roundToInt().coerceIn(1, maxVol)
            val currentVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)

            if (currentVol != targetVol) {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
                Log.i(TAG, "🔉 Volume musik disesuaikan ke 20% ($targetVol / $maxVol) untuk Headunit motor")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Gagal mengatur volume musik ke 20%: ${e.message}")
        }
    }

    /** Pemanggil wajib sudah memverifikasi bahwa perangkat adalah dashboard motor atau intercom. */
    fun onBluetoothDeviceConnected(deviceName: String) {
        if (deviceName.isNotBlank()) {
            activeConnectedTargetDevices.add(deviceName)
        }
    }

    fun onBluetoothDeviceDisconnected(deviceName: String) {
        if (deviceName.isNotBlank()) {
            activeConnectedTargetDevices.remove(deviceName)
        }
    }

    fun clearConnectedTargetDevices() {
        activeConnectedTargetDevices.clear()
    }

    fun isBikeDashboardDeviceName(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        val lower = name.lowercase()
        return lower.contains("honda") || lower.contains("roadsync") ||
                lower.contains("hsvcs") || lower.contains("btu") ||
                lower.contains("pcx") || lower.contains("adv") ||
                lower.contains("forza") || lower.contains("hornet") ||
                lower.contains("transalp") || lower.contains("cb") ||
                lower.contains("cbr") || lower.contains("rebel") ||
                lower.contains("vario") || lower.contains("stylo") ||
                lower.contains("hawk") || lower.contains("africa") ||
                lower.contains("meter") || lower.contains("tft") ||
                lower.contains("moto") || lower.contains("scooter")
    }

    fun isIntercomDeviceName(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        val lower = name.lowercase()
        return lower.contains("intercom") || lower.contains("sena") ||
                lower.contains("cardo") || lower.contains("ejeas") ||
                lower.contains("freedconn") || lower.contains("maxto") ||
                lower.contains("retouch") || lower.contains("parani") ||
                lower.contains("helmet") || lower.contains("headset")
    }

    fun isTargetDeviceName(name: String?): Boolean {
        return isBikeDashboardDeviceName(name) || isIntercomDeviceName(name)
    }

    private fun learnedNames(context: Context): Set<String> {
        learnedDashboardNames?.let { return it }
        val stored = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getStringSet(KEY_LEARNED_DASHBOARDS, emptySet())?.toSet() ?: emptySet()
        learnedDashboardNames = stored
        return stored
    }

    /**
     * Dashboard / TFT motor: cocok pola nama Honda ATAU pernah dipelajari otomatis saat sesi RoadSync aktif.
     * Intercom helm TIDAK pernah dianggap dashboard.
     */
    fun isDashboardDevice(context: Context, name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        if (isIntercomDeviceName(name)) return false
        return isBikeDashboardDeviceName(name) || learnedNames(context).any { it.equals(name, ignoreCase = true) }
    }

    private fun safeName(device: BluetoothDevice): String {
        return try { device.name ?: "" } catch (_: SecurityException) { "" }
    }

    private fun isNonDashboardHardware(device: BluetoothDevice, name: String): Boolean {
        val lower = name.lowercase()
        if (listOf("watch", "band", "buds", "airpods", "tws", "earphone", "speaker", "keyboard", "mouse", "car")
                .any { lower.contains(it) }
        ) return true
        return try {
            when (device.bluetoothClass?.majorDeviceClass) {
                BluetoothClass.Device.Major.WEARABLE,
                BluetoothClass.Device.Major.PHONE,
                BluetoothClass.Device.Major.COMPUTER,
                BluetoothClass.Device.Major.HEALTH,
                BluetoothClass.Device.Major.PERIPHERAL,
                BluetoothClass.Device.Major.IMAGING -> true
                else -> false
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Dipanggil ketika Honda RoadSync melaporkan sesi terhubung. Jika nama dashboard motor tidak dikenali
     * oleh pola bawaan, perangkat Bluetooth non-intercom yang SATU-SATUNYA aktif saat itu dipelajari
     * sebagai dashboard agar sesi berikutnya langsung dikenali.
     */
    fun learnDashboardFromActiveConnections(context: Context): String? {
        if (getConnectedDashboardName(context) != null) return null
        return try {
            val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return null
            val adapter = bm.adapter ?: return null
            if (!adapter.isEnabled) return null
            val bonded = try { adapter.bondedDevices } catch (_: SecurityException) { null } ?: return null
            val candidates = bonded.filter { device ->
                val name = safeName(device)
                name.isNotBlank() &&
                        !isIntercomDeviceName(name) &&
                        !isNonDashboardHardware(device, name) &&
                        queryIsConnected(device) == true
            }
            if (candidates.size != 1) return null
            val name = safeName(candidates[0])
            val updated = learnedNames(context) + name
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putStringSet(KEY_LEARNED_DASHBOARDS, updated).apply()
            learnedDashboardNames = updated
            activeConnectedTargetDevices.add(name)
            Log.i(TAG, "Dashboard motor dipelajari dari sesi RoadSync: $name")
            name
        } catch (e: Exception) {
            Log.w(TAG, "Gagal mempelajari dashboard: ${e.message}")
            null
        }
    }

    fun isAutoStartEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_AUTO_START_BT, true)
    }

    fun setAutoStartEnabled(context: Context, enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_AUTO_START_BT, enabled).apply()
    }

    fun isCompanionActive(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_COMPANION_ACTIVE, false)
    }

    fun setCompanionActive(context: Context, active: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_COMPANION_ACTIVE, active).apply()
    }

    /**
     * Mengaktifkan ekosistem H-Sync secara IDEMPOTENT (hanya sekali per sesi, tidak mengulang restart
     * service ketika RoadSync memperbarui status bar agar navigasi Maps & BLE RoadSync tetap mulus).
     */
    fun startAllServices(context: Context, triggerSource: String = "") {
        if (isAndroidAutoConnected(context)) {
            Log.w(TAG, "🛑 Android Auto / Mobil terdeteksi ($triggerSource). H-Sync tidak dijalankan.")
            if (isRoadSyncActive || isCompanionActive(context)) {
                stopAllServices(context, "Android Auto Terhubung")
            }
            return
        }

        // ATURAN UTAMA: H-Sync hanya berjalan selama Bluetooth dashboard motor terhubung.
        val dashboardName = getConnectedDashboardName(context)
        if (dashboardName == null) {
            Log.w(TAG, "Dashboard motor tidak terhubung ($triggerSource). H-Sync tidak dijalankan.")
            if (isRoadSyncActive || isCompanionActive(context)) {
                stopAllServices(context, "Dashboard motor tidak terhubung")
            }
            return
        }

        val wasAlreadyActive = isRoadSyncActive
        isRoadSyncActive = true
        setCompanionActive(context, true)

        // Jika sesi sudah berjalan aktif, cukup pastikan GPS berjalan bila belum hidup lalu keluar tanpa mengganggu RoadSync!
        if (wasAlreadyActive) {
            if (isGpsRealtimeEnabled(context) && !GpsTrackingService.isServiceRunning) {
                startGpsService(context)
            }
            if (watchdogRunnable == null) {
                startDashboardWatchdog(context)
            }
            return
        }

        startDashboardWatchdog(context)

        Log.i(TAG, "🟢 Memulai sesi baru H-Sync (Trigger: $triggerSource)")
        sessionConnectTimestampMs = System.currentTimeMillis()
        hasAppliedSessionVolume = false
        applyHeadunitMusicVolume(context)

        if (isGpsRealtimeEnabled(context) && !GpsTrackingService.isServiceRunning) {
            startGpsService(context)
        }

        if (isMusicPlayerEnabled(context)) {
            startMediaService(context)
        }

        val broadcast = Intent(ACTION_ROADSYNC_STATE_CHANGED).setPackage(context.packageName)
        context.sendBroadcast(broadcast)
    }

    fun startGpsService(context: Context, boostNavigation: Boolean = false, allowManualHud: Boolean = false) {
        if (GpsTrackingService.isServiceRunning) return

        val hasFine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) {
            return
        }

        val gpsIntent = Intent(context, GpsTrackingService::class.java).apply {
            putExtra(GpsTrackingService.EXTRA_ALLOW_HUD, allowManualHud)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(context, gpsIntent)
            } else {
                context.startService(gpsIntent)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Tidak dapat memulai GpsTrackingService dari latar belakang: ${e.message}")
        }
    }

    fun startMediaService(context: Context) {
        val mediaServiceIntent = Intent(context, MediaSessionService::class.java).apply {
            action = MediaSessionService.ACTION_START_FOREGROUND
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(context, mediaServiceIntent)
            } else {
                context.startService(mediaServiceIntent)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Gagal memulai MediaSessionService: ${e.message}")
        }
    }

    /**
     * Memutus pemutar musik (internal & eksternal) secara instan dan mematikan seluruh layanan H-Sync
     * ketika koneksi Bluetooth dari dashboard motor ke HP terputus.
     */
    fun disconnectPlayerOnBluetoothLost(context: Context, triggerSource: String = "") {
        lastBluetoothDisconnectTimestampMs = System.currentTimeMillis()
        Log.i(TAG, "🔌 Memutus pemutar musik karena Bluetooth terputus ($triggerSource)")

        // 1. Jeda pemutar eksternal (BitChord, Spotify, YouTube Music, dll.) yang sedang aktif
        try {
            MediaControlDispatcher.pauseActiveExternalPlayer(context.applicationContext)
        } catch (e: Exception) {
            Log.w(TAG, "Gagal menjeda pemutar eksternal saat BT terputus: ${e.message}")
        }

        // 2. Hentikan pemutar internal & nonaktifkan MediaSession secara langsung (aman meski di background)
        MediaSessionService.forceStopInternalPlayback(context.applicationContext)

        // 3. Hentikan seluruh layanan H-Sync (MediaSessionService & GpsTrackingService)
        stopAllServices(context, triggerSource)
    }

    /**
     * Watchdog ringan (tiap 15 detik, main thread, tanpa I/O berat) yang memastikan H-Sync ikut berhenti
     * bila broadcast ACL_DISCONNECTED terlewat (mis. aplikasi sempat dibekukan sistem).
     * Hanya mematikan setelah 2x pemeriksaan berturut-turut memastikan dashboard benar-benar terputus.
     */
    private fun startDashboardWatchdog(context: Context) {
        val appCtx = context.applicationContext
        stopDashboardWatchdog()
        watchdogMissCount = 0
        val runnable = object : Runnable {
            override fun run() {
                if (!isRoadSyncActive) {
                    watchdogRunnable = null
                    return
                }
                val linked = probeDashboardLink(appCtx)
                watchdogMissCount = if (linked == false) watchdogMissCount + 1 else 0
                if (watchdogMissCount >= DASHBOARD_WATCHDOG_MAX_MISSES) {
                    watchdogRunnable = null
                    clearConnectedTargetDevices()
                    disconnectPlayerOnBluetoothLost(appCtx, "Watchdog: dashboard motor tidak lagi terhubung")
                    return
                }
                mainHandler.postDelayed(this, DASHBOARD_WATCHDOG_INTERVAL_MS)
            }
        }
        watchdogRunnable = runnable
        mainHandler.postDelayed(runnable, DASHBOARD_WATCHDOG_INTERVAL_MS)
    }

    private fun stopDashboardWatchdog() {
        watchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        watchdogRunnable = null
        watchdogMissCount = 0
    }

    /**
     * Pemeriksaan segar status link dashboard.
     * @return true = terhubung, false = pasti terputus, null = tidak dapat dipastikan (jangan matikan).
     */
    fun probeDashboardLink(context: Context): Boolean? {
        return try {
            val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return null
            val adapter = bm.adapter ?: return null
            if (!adapter.isEnabled) return false
            val bonded = try { adapter.bondedDevices } catch (_: SecurityException) { null } ?: return null
            val dashboards = bonded.filter { isDashboardDevice(context, safeName(it)) }
            var determinate = dashboards.isNotEmpty()
            for (device in dashboards) {
                when (queryIsConnected(device)) {
                    true -> return true
                    null -> determinate = false
                    false -> {}
                }
            }
            val gatt = try { bm.getConnectedDevices(BluetoothProfile.GATT) } catch (_: Exception) { emptyList() }
            if (gatt.any { isDashboardDevice(context, safeName(it)) }) return true
            if (determinate) false else null
        } catch (_: Exception) {
            null
        }
    }

    fun stopAllServices(context: Context, triggerSource: String = "") {
        Log.i(TAG, "🔴 Mematikan H-Sync secara otomatis (Trigger: $triggerSource)")
        stopDashboardWatchdog()
        MediaSessionService.setNavigationInstruction(null)
        isRoadSyncActive = false
        hasAppliedSessionVolume = false
        sessionConnectTimestampMs = 0L
        setCompanionActive(context, false)
        MediaSessionService.setIncomingWhatsAppCaller(null)
        MediaSessionService.forceStopInternalPlayback(context.applicationContext)

        val mediaServiceIntent = Intent(context, MediaSessionService::class.java).apply {
            action = MediaSessionService.ACTION_STOP_SERVICE
        }
        try {
            context.startService(mediaServiceIntent)
        } catch (_: Exception) {
            try {
                context.stopService(Intent(context, MediaSessionService::class.java))
            } catch (_: Exception) {}
        }

        try {
            context.stopService(Intent(context, GpsTrackingService::class.java))
        } catch (_: Exception) {}

        val broadcast = Intent(ACTION_ROADSYNC_STATE_CHANGED).setPackage(context.packageName)
        context.sendBroadcast(broadcast)
    }

    fun isRoadSyncInstalled(context: Context): Boolean {
        val pm = context.packageManager
        for (pkg in KNOWN_ROADSYNC_PACKAGES) {
            try {
                pm.getPackageInfo(pkg, 0)
                return true
            } catch (_: PackageManager.NameNotFoundException) {}
        }
        return false
    }

    fun getInstalledRoadSyncPackage(context: Context): String? {
        val pm = context.packageManager
        for (pkg in KNOWN_ROADSYNC_PACKAGES) {
            try {
                pm.getPackageInfo(pkg, 0)
                return pkg
            } catch (_: PackageManager.NameNotFoundException) {}
        }
        return null
    }

    fun launchRoadSync(context: Context): Boolean {
        val pkg = getInstalledRoadSyncPackage(context) ?: PKG_HONDA_ROADSYNC
        val launchIntent = context.packageManager.getLaunchIntentForPackage(pkg)
        return if (launchIntent != null) {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(launchIntent)
            true
        } else {
            false
        }
    }

    /**
     * Memeriksa apakah ada koneksi audio Bluetooth (A2DP / Headset HFP) aktif (mis. intercom helm atau Headunit motor).
     */
    fun isBluetoothAudioRouteConnected(context: Context): Boolean {
        return try {
            val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return false
            val adapter = bm.adapter ?: return false
            if (!adapter.isEnabled) return false
            val a2dp = adapter.getProfileConnectionState(BluetoothProfile.A2DP) == BluetoothProfile.STATE_CONNECTED
            val hfp = adapter.getProfileConnectionState(BluetoothProfile.HEADSET) == BluetoothProfile.STATE_CONNECTED
            a2dp || hfp
        } catch (_: SecurityException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    /** Dashboard motor ATAU intercom helm (dipakai untuk volume & audio). */
    fun getConnectedDeviceName(context: Context, excludeDeviceName: String? = null): String? {
        return findConnectedDevice(context, excludeDeviceName) { name ->
            isDashboardDevice(context, name) || isIntercomDeviceName(name)
        }
    }

    /** Khusus dashboard / TFT motor. Inilah satu-satunya syarat H-Sync boleh berjalan. */
    fun getConnectedDashboardName(context: Context, excludeDeviceName: String? = null): String? {
        return findConnectedDevice(context, excludeDeviceName) { name -> isDashboardDevice(context, name) }
    }

    private fun findConnectedDevice(
        context: Context,
        excludeDeviceName: String?,
        predicate: (String) -> Boolean
    ): String? {
        val excluded = excludeDeviceName?.trim()
        val cached = activeConnectedTargetDevices.firstOrNull { name ->
            predicate(name) && (excluded.isNullOrBlank() || !name.equals(excluded, ignoreCase = true))
        }
        if (cached != null) {
            return cached
        }

        try {
            val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return null
            val adapter = bm.adapter ?: return null
            if (!adapter.isEnabled) return null

            val bondedDevices: Set<BluetoothDevice>? = try {
                adapter.bondedDevices
            } catch (_: SecurityException) {
                null
            }

            // 1. Prioritaskan perangkat target yang terverifikasi aktif via refleksi ACL isConnected()
            bondedDevices?.forEach { device ->
                val name = try { device.name ?: "" } catch (_: SecurityException) { "" }
                if (excluded != null && name.equals(excluded, ignoreCase = true)) return@forEach
                if (predicate(name) && isBluetoothDeviceActuallyConnected(device)) {
                    activeConnectedTargetDevices.add(name)
                    return name
                }
            }

            // 2. Periksa koneksi GATT/BLE aktif (khusus dashboard Honda RoadSync BTU via BLE)
            val gattConnected = try {
                bm.getConnectedDevices(BluetoothProfile.GATT)
            } catch (_: SecurityException) {
                emptyList()
            } catch (_: Exception) {
                emptyList()
            }
            for (device in gattConnected) {
                val name = try { device.name ?: "" } catch (_: SecurityException) { "" }
                if (excluded != null && name.equals(excluded, ignoreCase = true)) continue
                if (predicate(name)) {
                    activeConnectedTargetDevices.add(name)
                    return name
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error checking connected bluetooth: ${e.message}")
        }
        return null
    }

    private fun isBluetoothDeviceActuallyConnected(device: BluetoothDevice): Boolean {
        return queryIsConnected(device) == true
    }

    /** @return status link ACL, atau null bila API tidak dapat dipanggil di perangkat ini. */
    private fun queryIsConnected(device: BluetoothDevice): Boolean? {
        return try {
            val method = BluetoothDevice::class.java.getMethod("isConnected")
            method.invoke(device) as? Boolean
        } catch (_: Exception) {
            null
        }
    }
}
