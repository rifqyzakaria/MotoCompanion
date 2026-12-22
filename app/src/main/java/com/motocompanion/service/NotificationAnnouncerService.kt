package com.motocompanion.service

import android.app.Notification
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.motocompanion.App
import com.motocompanion.R
import com.motocompanion.tts.SlangNormalizer
import com.motocompanion.util.ContactNameResolver
import com.motocompanion.util.NavigationDirectionFormatter
import com.motocompanion.util.RoadSyncBridge
import java.util.concurrent.Executors

/**
 * Listener Notifikasi Ringan & Bebas Konflik dengan Honda RoadSync:
 * 1. Seluruh pemrosesan berjalan di background workerExecutor (tidak pernah memblokir Binder utama).
 * 2. Tidak pernah membatalkan/mengganggu notifikasi Google Maps sehingga navigasi bawaan Honda RoadSync tetap mulus,
 *    sekaligus meneruskan instruksi belokan ringkas ("↰ ke Jln. H. Nawi") ke dashboard TFT & HUD.
 * 3. Hanya aktif selama Bluetooth dashboard motor terhubung.
 * 4. Mendeteksi panggilan masuk WhatsApp (termasuk CallStyle Android 12–15) dan selalu menyelesaikan
 *    NAMA KONTAK tersimpan di buku telepon (tidak pernah membaca nomor HP mentah).
 */
class NotificationAnnouncerService : NotificationListenerService() {

    private val tag = "MotoNotificationService"
    private val workerExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    companion object {
        const val PREFS_NAME = "moto_companion_prefs"
        const val KEY_ANNOUNCE_CALLS = "announce_whatsapp_calls"
        const val KEY_ANNOUNCE_MESSAGES = "announce_whatsapp_messages"
        const val BROADCAST_NAV_UPDATE = "com.motocompanion.NAV_UPDATE"
        const val EXTRA_NAV_TITLE = "nav_title"
        const val EXTRA_NAV_SUBTITLE = "nav_subtitle"

        private const val WHATSAPP_PKG = "com.whatsapp"
        private const val WHATSAPP_BUSINESS_PKG = "com.whatsapp.w4b"

        @Volatile
        private var lastCallAnnouncementTime = 0L
        @Volatile
        private var lastCallerName = ""
        @Volatile
        private var activeCallNotificationKey: String? = null
        private const val CALL_REPEAT_INTERVAL_MS = 6000L
        private const val CALL_AUTO_CLEAR_TIMEOUT_MS = 35_000L

        @Volatile
        private var lastMessageKey = ""
        @Volatile
        private var lastMessageTime = 0L
        private const val MESSAGE_COOLDOWN_MS = 3000L

        @Volatile
        private var lastNavRawKey = ""
    }

    private val callAutoClearRunnable = Runnable {
        clearActiveCallAlert()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName ?: return

        // 1. Notifikasi dari Honda RoadSync: pelajari nama dashboard jika belum dikenal, lalu start H-Sync
        //    HANYA bila Bluetooth dashboard motor benar-benar terhubung.
        if (RoadSyncBridge.KNOWN_ROADSYNC_PACKAGES.contains(pkg)) {
            val disconnectedNotif = isRoadSyncDisconnectedNotification(sbn.notification)
            val appCtx = applicationContext
            workerExecutor.execute {
                if (disconnectedNotif) {
                    if (RoadSyncBridge.isRoadSyncActive && RoadSyncBridge.getConnectedDashboardName(appCtx) == null) {
                        mainHandler.post {
                            RoadSyncBridge.stopAllServices(appCtx, "Notifikasi RoadSync terputus")
                        }
                    }
                    return@execute
                }
                if (!RoadSyncBridge.isRoadSyncActive &&
                    !RoadSyncBridge.isInBluetoothDisconnectCooldown() &&
                    RoadSyncBridge.isAutoStartEnabled(appCtx)
                ) {
                    RoadSyncBridge.learnDashboardFromActiveConnections(appCtx)
                    if (RoadSyncBridge.getConnectedDashboardName(appCtx) != null) {
                        mainHandler.post {
                            RoadSyncBridge.startAllServices(appCtx, "Notifikasi RoadSync ($pkg)")
                        }
                    }
                }
            }
            return
        }

        // 2. Google Maps Turn-by-Turn (read-only, background thread, TIDAK pernah cancel notifikasi Maps)
        if (pkg == NavigationDirectionFormatter.GOOGLE_MAPS_PKG) {
            workerExecutor.execute {
                try {
                    processMapsNavigationAsync(sbn)
                } catch (e: Exception) {
                    Log.w(tag, "Gagal memformat navigasi Maps: ${e.message}")
                }
            }
            return
        }

        // 3. Abaikan semua aplikasi selain WhatsApp secara instan (< 0.05ms)
        if (pkg != WHATSAPP_PKG && pkg != WHATSAPP_BUSINESS_PKG) return

        // 4. Proses WhatsApp & resolusi Nama Kontak di thread latar belakang
        workerExecutor.execute {
            try {
                processWhatsAppNotificationAsync(sbn)
            } catch (e: Exception) {
                Log.e(tag, "Error memproses notifikasi WhatsApp: ${e.message}")
            }
        }
    }

    private fun processMapsNavigationAsync(sbn: StatusBarNotification) {
        if (!isDashboardConnected()) return
        if (!RoadSyncBridge.isNavCompactEnabled(this)) return

        val compact = NavigationDirectionFormatter.formatFromNotification(sbn) ?: return
        if (compact.rawKey == lastNavRawKey) return
        lastNavRawKey = compact.rawKey

        Log.i(tag, "Navigasi TFT ringkas: ${compact.displayTitle} (${compact.displaySubtitle})")
        MediaSessionService.setNavigationInstruction(compact)
        broadcastNavUpdate(compact.displayTitle, compact.displaySubtitle)
    }

    private fun clearMapsNavigation() {
        if (lastNavRawKey.isNotEmpty() || MediaSessionService.activeNavInstruction != null) {
            lastNavRawKey = ""
            MediaSessionService.setNavigationInstruction(null)
            broadcastNavUpdate("", "")
        }
    }

    private fun broadcastNavUpdate(title: String, subtitle: String) {
        try {
            val intent = Intent(BROADCAST_NAV_UPDATE).apply {
                setPackage(packageName)
                putExtra(EXTRA_NAV_TITLE, title)
                putExtra(EXTRA_NAV_SUBTITLE, subtitle)
            }
            sendBroadcast(intent)
        } catch (_: Exception) {}
    }

    private fun processWhatsAppNotificationAsync(sbn: StatusBarNotification) {
        if (!isDashboardConnected()) {
            return
        }

        val notification = sbn.notification ?: return
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val announceCalls = prefs.getBoolean(KEY_ANNOUNCE_CALLS, true)
        val announceMessagesPref = prefs.getBoolean(KEY_ANNOUNCE_MESSAGES, false)

        // Jika panggilan sudah diangkat / sedang berlangsung -> hentikan pengumuman dering segera
        if (isOngoingAnsweredCall(notification)) {
            clearActiveCallAlert()
            return
        }

        // Deteksi Panggilan Masuk WhatsApp yang sedang berdering
        if (isIncomingRingingWhatsAppCall(notification)) {
            if (announceCalls) {
                handleIncomingWhatsAppCall(sbn)
            }
            return
        }

        // Pesan Chat Teks WhatsApp
        val roadSyncHandlesMessages = RoadSyncBridge.isRoadSyncInstalled(this) &&
            RoadSyncBridge.isRoadSyncNotificationAccessGranted(this)
        val shouldReadMessage = announceMessagesPref || !roadSyncHandlesMessages

        if (shouldReadMessage && !isSummaryOrSystemWaNotification(notification)) {
            handleIncomingWhatsAppMessage(sbn)
        }
    }

    private fun isRoadSyncDisconnectedNotification(notification: Notification?): Boolean {
        val extras = notification?.extras ?: return false
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        val combined = "$title $text".lowercase()
        return combined.contains("terputus") ||
            combined.contains("disconnected") ||
            combined.contains("tidak terhubung") ||
            combined.contains("not connected") ||
            combined.contains("siap menghubungkan") ||
            combined.contains("waiting for connection")
    }

    /**
     * Syarat mutlak: H-Sync hanya memproses notifikasi ketika Bluetooth DASHBOARD motor terhubung
     * dan tidak sedang berada dalam mode mobil (Android Auto).
     */
    private fun isDashboardConnected(): Boolean {
        if (RoadSyncBridge.isAndroidAutoConnected(this)) return false
        if (RoadSyncBridge.getConnectedDashboardName(this) != null) return true
        return RoadSyncBridge.isRoadSyncActive
    }

    /**
     * Mendeteksi seluruh variasi Panggilan Masuk WhatsApp (Suara / Video / Grup / CallStyle Android 12–15).
     */
    private fun isIncomingRingingWhatsAppCall(notification: Notification): Boolean {
        val extras = notification.extras ?: return false
        val category = notification.category ?: ""

        // CallStyle: 1 = CALL_TYPE_INCOMING, 2 = CALL_TYPE_ONGOING, 3 = CALL_TYPE_SCREENING
        val callType = extras.getInt("android.callType", -1)
        if (callType == 2 || callType == 3) return false

        val usesChronometer = extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false)
        if (usesChronometer) return false

        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString() ?: ""
        val combined = "$title $text $subText".lowercase()

        // Abaikan panggilan tak terjawab, panggilan keluar, atau panggilan yang sudah berlangsung
        if (combined.contains("tak terjawab") ||
            combined.contains("missed") ||
            combined.contains("berlangsung") ||
            combined.contains("ongoing") ||
            combined.contains("panggilan keluar") ||
            combined.contains("outgoing")
        ) {
            return false
        }

        // Notifikasi CallStyle incoming atau CATEGORY_CALL yang sedang berdering
        if (callType == 1 || category == Notification.CATEGORY_CALL) {
            return true
        }

        val template = extras.getString(Notification.EXTRA_TEMPLATE) ?: ""
        if (template.contains("CallStyle", ignoreCase = true)) {
            return true
        }

        if ((notification.flags and Notification.FLAG_INSISTENT) != 0 && notification.fullScreenIntent != null) {
            return true
        }

        return combined.contains("panggilan suara") ||
            combined.contains("panggilan video") ||
            combined.contains("panggilan grup") ||
            combined.contains("panggilan masuk") ||
            combined.contains("incoming voice call") ||
            combined.contains("incoming video call") ||
            combined.contains("incoming group call") ||
            combined.contains("incoming call") ||
            combined.contains("whatsapp voice call") ||
            combined.contains("whatsapp video call")
    }

    private fun isOngoingAnsweredCall(notification: Notification): Boolean {
        val extras = notification.extras ?: return false
        val callType = extras.getInt("android.callType", -1)
        val usesChronometer = extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false)
        return (notification.category == Notification.CATEGORY_CALL || callType == 2) &&
            (callType == 2 || usesChronometer)
    }

    private fun isSummaryOrSystemWaNotification(notification: Notification): Boolean {
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return true
        if (notification.category == Notification.CATEGORY_CALL ||
            notification.category == Notification.CATEGORY_SERVICE ||
            notification.category == Notification.CATEGORY_PROGRESS
        ) {
            return true
        }
        val extras = notification.extras ?: return true
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim() ?: ""
        if (text.isBlank()) return true
        val lower = text.lowercase()
        return lower.contains("memeriksa pesan baru") ||
            lower.contains("checking for new messages") ||
            lower.contains("pencadangan") ||
            lower.contains("backup") ||
            lower.contains("whatsapp web") ||
            Regex("^\\d+\\s+(pesan|messages).*").matches(lower)
    }

    private fun handleIncomingWhatsAppCall(sbn: StatusBarNotification) {
        val now = System.currentTimeMillis()
        val callerName = ContactNameResolver.resolveWhatsAppCallerName(this, sbn)
        activeCallNotificationKey = sbn.key

        // Dorong NAMA KONTAK penelepon ke dashboard TFT seketika
        MediaSessionService.setIncomingWhatsAppCaller(callerName)

        mainHandler.removeCallbacks(callAutoClearRunnable)
        mainHandler.postDelayed(callAutoClearRunnable, CALL_AUTO_CLEAR_TIMEOUT_MS)

        if (callerName == lastCallerName && (now - lastCallAnnouncementTime) < CALL_REPEAT_INTERVAL_MS) {
            return
        }

        lastCallerName = callerName
        lastCallAnnouncementTime = now

        val speech = getString(R.string.tts_incoming_call, callerName)
        Log.i(tag, "Mengumumkan nama kontak panggilan WA: $speech")

        mainHandler.post {
            App.instance.ttsManager.speak(speech, isPriority = true)
        }
    }

    private fun handleIncomingWhatsAppMessage(sbn: StatusBarNotification) {
        val extras = sbn.notification?.extras ?: return
        val rawMessage = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim() ?: return
        if (rawMessage.isBlank()) return

        val senderName = ContactNameResolver.resolveWhatsAppCallerName(this, sbn)
        val dedupKey = "$senderName|$rawMessage"
        val now = System.currentTimeMillis()

        if (dedupKey == lastMessageKey && (now - lastMessageTime) < MESSAGE_COOLDOWN_MS) {
            return
        }

        lastMessageKey = dedupKey
        lastMessageTime = now

        val cleanBody = SlangNormalizer.normalize(rawMessage)
        if (cleanBody.isBlank()) return

        val speech = getString(R.string.tts_incoming_message, senderName, cleanBody)
        Log.i(tag, "Membacakan pesan WA dari kontak: $speech")

        mainHandler.post {
            App.instance.ttsManager.speak(speech, isPriority = false)
        }
    }

    private fun clearActiveCallAlert() {
        mainHandler.removeCallbacks(callAutoClearRunnable)
        activeCallNotificationKey = null
        if (lastCallerName.isNotEmpty() || MediaSessionService.activeIncomingCallerName != null) {
            lastCallerName = ""
            MediaSessionService.setIncomingWhatsAppCaller(null)
            mainHandler.post {
                App.instance.ttsManager.stop()
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return

        if (RoadSyncBridge.KNOWN_ROADSYNC_PACKAGES.contains(pkg)) {
            workerExecutor.execute {
                val stillPresent = try {
                    activeNotifications?.any { RoadSyncBridge.KNOWN_ROADSYNC_PACKAGES.contains(it.packageName) } ?: false
                } catch (_: Exception) {
                    false
                }
                if (!stillPresent && RoadSyncBridge.getConnectedDashboardName(this) == null) {
                    mainHandler.post {
                        RoadSyncBridge.stopAllServices(applicationContext, "Notifikasi RoadSync ditutup")
                    }
                }
            }
            return
        }

        if (pkg == NavigationDirectionFormatter.GOOGLE_MAPS_PKG) {
            workerExecutor.execute {
                val stillNavigating = try {
                    activeNotifications?.any { NavigationDirectionFormatter.isActiveNavigationNotification(it) } ?: false
                } catch (_: Exception) {
                    false
                }
                if (!stillNavigating) {
                    clearMapsNavigation()
                }
            }
            return
        }

        if (pkg == WHATSAPP_PKG || pkg == WHATSAPP_BUSINESS_PKG) {
            val category = sbn.notification?.category ?: ""
            val matchesTrackedCall = activeCallNotificationKey != null && activeCallNotificationKey == sbn.key
            if (matchesTrackedCall || category == Notification.CATEGORY_CALL || sbn.notification?.fullScreenIntent != null) {
                clearActiveCallAlert()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacks(callAutoClearRunnable)
        workerExecutor.shutdownNow()
    }
}
