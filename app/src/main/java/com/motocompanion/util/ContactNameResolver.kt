package com.motocompanion.util

import android.Manifest
import android.app.Notification
import android.app.Person
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.ContactsContract
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.content.ContextCompat
import com.motocompanion.R

/**
 * Resolver cerdas untuk memastikan panggilan masuk WhatsApp selalu terbaca sebagai
 * NAMA KONTAK (bukan nomor telepon mentah) saat terhubung ke dashboard motor.
 */
object ContactNameResolver {

    private const val TAG = "ContactNameResolver"

    // Karakter kontrol arah teks tak terlihat (LTR/RTL marks) yang sering disisipkan WhatsApp pada nomor telepon
    private val unicodeFormatMarks = Regex("[\\p{Cf}\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069]")

    // Menangkap nomor telepon yang tertanam di tengah kalimat (mis. "+62 812-3456-7890 (~Budi)")
    private val embeddedPhoneRegex = Regex("\\+?\\d[\\d\\s\\-().]{5,20}\\d")

    // Menangkap nama profil WhatsApp dalam tanda kurung (mis. "+62 812-3456-7890 (~Budi Santoso)")
    private val pushNameInParensRegex = Regex("\\(\\s*~\\s*([^()]{2,40})\\s*\\)")

    private val boilerplatePhrases = listOf(
        "panggilan suara whatsapp",
        "panggilan video whatsapp",
        "panggilan suara masuk",
        "panggilan video masuk",
        "panggilan grup masuk",
        "panggilan masuk",
        "panggilan suara",
        "panggilan video",
        "berdering",
        "ringing",
        "whatsapp voice call",
        "whatsapp video call",
        "incoming voice call",
        "incoming video call",
        "incoming group call",
        "incoming call",
        "voice call",
        "video call",
        "whatsapp business",
        "whatsapp"
    )

    /**
     * Mengekstrak dan mencocokkan nama kontak asli penelepon WhatsApp dari StatusBarNotification & buku telepon HP.
     */
    fun resolveWhatsAppCallerName(context: Context, sbn: StatusBarNotification): String {
        val notification = sbn.notification ?: return context.getString(R.string.unknown_caller)
        val extras = notification.extras

        val rawCandidates = mutableListOf<String>()
        val phoneNumbersToLookup = linkedSetOf<String>()
        val contactUrisToLookup = mutableListOf<Uri>()
        val pushNameFallbacks = mutableListOf<String>()

        // 1. Ekstrak dari Notification.EXTRA_CALL_PERSON (Android 12+ CallStyle), EXTRA_MESSAGING_PERSON & EXTRA_PEOPLE_LIST
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && extras != null) {
            extractPersonParcelable(extras, "android.callPerson")?.let { person ->
                person.name?.toString()?.let { rawCandidates.add(it) }
                extractPersonUriInfo(person.uri, contactUrisToLookup, phoneNumbersToLookup)
                extractWhatsAppJidNumber(person.key)?.let { phoneNumbersToLookup.add(it) }
            }

            extractPersonParcelable(extras, Notification.EXTRA_MESSAGING_PERSON)?.let { person ->
                person.name?.toString()?.let { rawCandidates.add(it) }
                extractPersonUriInfo(person.uri, contactUrisToLookup, phoneNumbersToLookup)
                extractWhatsAppJidNumber(person.key)?.let { phoneNumbersToLookup.add(it) }
            }

            @Suppress("DEPRECATION")
            val peopleList: ArrayList<Person>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                extras.getParcelableArrayList(Notification.EXTRA_PEOPLE_LIST, Person::class.java)
            } else {
                extras.getParcelableArrayList(Notification.EXTRA_PEOPLE_LIST)
            }
            peopleList?.forEach { person ->
                person.name?.toString()?.let { rawCandidates.add(it) }
                extractPersonUriInfo(person.uri, contactUrisToLookup, phoneNumbersToLookup)
                extractWhatsAppJidNumber(person.key)?.let { phoneNumbersToLookup.add(it) }
            }
        }

        // 2. Ekstrak JID nomor telepon dari shortcutId, tag, atau key notifikasi WhatsApp ("6281234567890@s.whatsapp.net")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            extractWhatsAppJidNumber(notification.shortcutId)?.let { phoneNumbersToLookup.add(it) }
        }
        extractWhatsAppJidNumber(sbn.tag)?.let { phoneNumbersToLookup.add(it) }
        extractWhatsAppJidNumber(sbn.key)?.let { phoneNumbersToLookup.add(it) }

        // 3. Ekstrak teks dari seluruh field notifikasi + EXTRA_MESSAGES + tickerText
        if (extras != null) {
            extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()?.let { rawCandidates.add(it) }
            extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.let { rawCandidates.add(it) }
            extras.getCharSequence(Notification.EXTRA_TITLE_BIG)?.toString()?.let { rawCandidates.add(it) }
            extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.let { rawCandidates.add(it) }
            extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.let { rawCandidates.add(it) }
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.let { rawCandidates.add(it) }

            // MessagingStyle bundles (sering berisi sender_person / sender)
            @Suppress("DEPRECATION")
            val messages = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
            messages?.forEach { item ->
                val msgBundle = item as? Bundle ?: return@forEach
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    extractPersonParcelable(msgBundle, "sender_person")?.let { person ->
                        person.name?.toString()?.let { rawCandidates.add(it) }
                        extractPersonUriInfo(person.uri, contactUrisToLookup, phoneNumbersToLookup)
                        extractWhatsAppJidNumber(person.key)?.let { phoneNumbersToLookup.add(it) }
                    }
                }
                msgBundle.getCharSequence("sender")?.toString()?.let { rawCandidates.add(it) }
            }

            @Suppress("DEPRECATION")
            val legacyPeople = extras.getStringArray(Notification.EXTRA_PEOPLE)
            legacyPeople?.forEach { uriStr ->
                extractPersonUriInfo(uriStr, contactUrisToLookup, phoneNumbersToLookup)
            }
        }
        notification.tickerText?.toString()?.let { rawCandidates.add(it) }

        val cleanedTextNames = mutableListOf<String>()

        for (raw in rawCandidates) {
            val normalizedRaw = unicodeFormatMarks.replace(raw, "").trim()
            if (normalizedRaw.isBlank()) continue

            // Selalu ekstrak nomor telepon tertanam (termasuk saat bercampur kata atau push-name!)
            extractWhatsAppJidNumber(normalizedRaw)?.let { phoneNumbersToLookup.add(it) }
            embeddedPhoneRegex.findAll(normalizedRaw).forEach { match ->
                normalizeDigitsToLookup(match.value)?.let { phoneNumbersToLookup.add(it) }
            }

            // Simpan push-name dalam tanda kurung seperti "(~Budi)" sebagai cadangan jika nomor tidak ada di kontak
            pushNameInParensRegex.find(normalizedRaw)?.groupValues?.getOrNull(1)?.trim()?.let { push ->
                if (push.isNotBlank() && !containsPhoneNumber(push)) {
                    pushNameFallbacks.add(push)
                }
            }

            val cleaned = cleanCandidateText(normalizedRaw)
            if (cleaned.isBlank()) continue

            if (looksLikePhoneNumber(cleaned) || containsPhoneNumber(cleaned)) {
                normalizeDigitsToLookup(cleaned)?.let { phoneNumbersToLookup.add(it) }
            } else {
                cleanedTextNames.add(cleaned)
            }
        }

        // 4. PRIORITAS TERTINGGI: Cari nama asli yang tersimpan di buku kontak HP (ContactsContract)
        if (hasReadContactsPermission(context)) {
            for (contactUri in contactUrisToLookup) {
                val resolved = queryDisplayNameFromContactUri(context, contactUri)
                if (!resolved.isNullOrBlank() && !containsPhoneNumber(resolved)) {
                    Log.i(TAG, "Nama kontak ditemukan via Contact URI: $resolved")
                    return resolved
                }
            }

            for (phone in phoneNumbersToLookup) {
                val resolved = lookupContactNameByNumber(context, phone)
                if (!resolved.isNullOrBlank() && !containsPhoneNumber(resolved)) {
                    Log.i(TAG, "Nomor WA berhasil dicocokkan ke Nama Kontak HP: $resolved")
                    return resolved
                }
            }
        } else if (phoneNumbersToLookup.isNotEmpty()) {
            Log.w(TAG, "Izin READ_CONTACTS belum aktif; tidak dapat mencocokkan nomor WA ke buku kontak HP")
        }

        // 5. PRIORITAS KEDUA: Nama tampilan dari notifikasi WhatsApp yang bersih (BUKAN nomor telepon!)
        for (name in cleanedTextNames) {
            val withoutTilde = name.removePrefix("~").trim()
            if (withoutTilde.isNotBlank() && !containsPhoneNumber(withoutTilde)) {
                return withoutTilde
            }
        }

        // 6. PRIORITAS KETIGA: Push-name WhatsApp (mis. "(~Budi)") jika penelepon tidak tersimpan di kontak
        for (push in pushNameFallbacks) {
            if (push.isNotBlank() && !containsPhoneNumber(push)) {
                return push
            }
        }

        // 7. JANGAN PERNAH membaca deretan angka nomor telepon mentah di headunit/intercom
        return context.getString(R.string.unknown_caller)
    }

    private fun extractPersonParcelable(bundle: Bundle, key: String): Person? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        return try {
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                bundle.getParcelable(key, Person::class.java)
            } else {
                bundle.getParcelable(key)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun hasReadContactsPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun extractPersonUriInfo(
        uriString: String?,
        contactUris: MutableList<Uri>,
        phoneNumbers: MutableSet<String>
    ) {
        if (uriString.isNullOrBlank()) return
        try {
            when {
                uriString.startsWith("tel:", ignoreCase = true) -> {
                    val num = Uri.decode(uriString.substring(4))
                    normalizeDigitsToLookup(num)?.let { phoneNumbers.add(it) }
                }
                uriString.startsWith("content://com.android.contacts") -> {
                    contactUris.add(Uri.parse(uriString))
                }
                else -> {
                    extractWhatsAppJidNumber(uriString)?.let { phoneNumbers.add(it) }
                }
            }
        } catch (_: Exception) {}
    }

    private fun extractWhatsAppJidNumber(jidOrTag: String?): String? {
        if (jidOrTag.isNullOrBlank()) return null
        val jidMatch = Regex("(\\d{7,16})@(?:s\\.whatsapp\\.net|c\\.us|lid)").find(jidOrTag)
        if (jidMatch != null) {
            return "+${jidMatch.groupValues[1]}"
        }
        return null
    }

    private fun cleanCandidateText(raw: String): String {
        var text = unicodeFormatMarks.replace(raw, "").trim()
        for (phrase in boilerplatePhrases) {
            if (text.equals(phrase, ignoreCase = true)) {
                return ""
            }
        }
        for (phrase in boilerplatePhrases) {
            if (phrase != "whatsapp" && text.lowercase().contains(phrase)) {
                text = text.replace(Regex("(?i)${Regex.escape(phrase)}"), "").trim()
            }
        }
        text = text.trim(' ', '-', '•', '·', ':', '|', ',', '(', ')', '.')
        if (text.equals("whatsapp", ignoreCase = true) || text.equals("whatsapp business", ignoreCase = true)) {
            return ""
        }
        return text
    }

    fun looksLikePhoneNumber(text: String): Boolean {
        val stripped = unicodeFormatMarks.replace(text, "")
            .replace("@s.whatsapp.net", "", ignoreCase = true)
            .trim()
        if (stripped.isEmpty()) return false

        val letterCount = stripped.count { it.isLetter() }
        val digitCount = stripped.count { it.isDigit() }
        if (letterCount > 0) return false
        return digitCount >= 6
    }

    /**
     * Mengembalikan true jika teks mengandung rangkaian nomor telepon (mis. "+62 812-3456-7890 (Seluler)")
     * agar tidak pernah lolos sebagai nama kontak dan dibacakan digit per digit.
     */
    fun containsPhoneNumber(text: String): Boolean {
        val stripped = unicodeFormatMarks.replace(text, "").trim()
        if (stripped.isEmpty()) return false
        if (looksLikePhoneNumber(stripped)) return true
        return embeddedPhoneRegex.containsMatchIn(stripped) || stripped.count { it.isDigit() } >= 7
    }

    private fun normalizeDigitsToLookup(raw: String): String? {
        val cleaned = unicodeFormatMarks.replace(raw, "").trim()
        val hasPlus = cleaned.startsWith("+")
        val digits = cleaned.filter { it.isDigit() }
        if (digits.length < 6) return null
        return if (hasPlus) "+$digits" else digits
    }

    private fun queryDisplayNameFromContactUri(context: Context, uri: Uri): String? {
        try {
            context.contentResolver.query(
                uri,
                arrayOf(ContactsContract.Contacts.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(ContactsContract.Contacts.DISPLAY_NAME)
                    if (idx != -1) {
                        return cursor.getString(idx)?.trim()
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Gagal membaca Contact URI: ${e.message}")
        }
        return null
    }

    /**
     * Pencarian nama kontak 4-tahap yang tahan terhadap tanda hubung (-), spasi, dan kode negara (+62 / 08):
     * 1. PhoneLookup bawaan Android (varian +62, 62, 08)
     * 2. Phone.NORMALIZED_NUMBER (E.164 tanpa spasi/strip)
     * 3. Tabel WhatsApp ContactsProvider (JID @s.whatsapp.net -> DISPLAY_NAME)
     * 4. Pemindaian akhiran 8–9 digit dengan penghapusan karakter non-angka (100% akurat untuk format bebas)
     */
    fun lookupContactNameByNumber(context: Context, rawNumber: String): String? {
        val digitsOnly = rawNumber.filter { it.isDigit() }
        if (digitsOnly.length < 6) return null

        val variants = linkedSetOf<String>()
        variants.add(rawNumber)
        variants.add("+$digitsOnly")
        variants.add(digitsOnly)
        if (digitsOnly.startsWith("62") && digitsOnly.length > 5) {
            variants.add("0${digitsOnly.substring(2)}")
        } else if (digitsOnly.startsWith("0") && digitsOnly.length > 5) {
            variants.add("+62${digitsOnly.substring(1)}")
            variants.add("62${digitsOnly.substring(1)}")
        }

        // Tahap 1: PhoneLookup cepat bawaan Android
        for (variant in variants) {
            try {
                val lookupUri = Uri.withAppendedPath(
                    ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                    Uri.encode(variant)
                )
                context.contentResolver.query(
                    lookupUri,
                    arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIdx = cursor.getColumnIndex(ContactsContract.PhoneLookup.DISPLAY_NAME)
                        if (nameIdx != -1) {
                            val name = cursor.getString(nameIdx)?.trim()
                            if (!name.isNullOrBlank() && !containsPhoneNumber(name)) {
                                return name
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "PhoneLookup gagal untuk $variant: ${e.message}")
            }
        }

        val suffixLen = minOf(9, digitsOnly.length)
        val suffix = digitsOnly.takeLast(suffixLen)
        val shortSuffix = digitsOnly.takeLast(minOf(8, digitsOnly.length))

        // Tahap 2: Cocokkan pada Phone.NORMALIZED_NUMBER (menyimpan +628xxx tanpa strip/spasi)
        try {
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NORMALIZED_NUMBER
            )
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                "${ContactsContract.CommonDataKinds.Phone.NORMALIZED_NUMBER} LIKE ?",
                arrayOf("%$suffix"),
                null
            )?.use { cursor ->
                val nameCol = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                if (cursor.moveToFirst() && nameCol != -1) {
                    val name = cursor.getString(nameCol)?.trim()
                    if (!name.isNullOrBlank() && !containsPhoneNumber(name)) {
                        return name
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Normalized number lookup gagal: ${e.message}")
        }

        // Tahap 3: Cocokkan langsung di ContactsProvider Data milik WhatsApp (JID @s.whatsapp.net)
        try {
            val projection = arrayOf(
                ContactsContract.Data.DISPLAY_NAME,
                ContactsContract.Data.DATA1
            )
            context.contentResolver.query(
                ContactsContract.Data.CONTENT_URI,
                projection,
                "${ContactsContract.Data.MIMETYPE} IN (?, ?) AND ${ContactsContract.Data.DATA1} LIKE ?",
                arrayOf(
                    "vnd.android.cursor.item/vnd.com.whatsapp.profile",
                    "vnd.android.cursor.item/vnd.com.whatsapp.voip.call",
                    "%$shortSuffix%"
                ),
                null
            )?.use { cursor ->
                val nameCol = cursor.getColumnIndex(ContactsContract.Data.DISPLAY_NAME)
                val dataCol = cursor.getColumnIndex(ContactsContract.Data.DATA1)
                while (cursor.moveToNext()) {
                    val dataDigits = if (dataCol != -1) cursor.getString(dataCol)?.filter { it.isDigit() } ?: "" else ""
                    if (dataDigits.endsWith(shortSuffix)) {
                        val name = if (nameCol != -1) cursor.getString(nameCol)?.trim() else null
                        if (!name.isNullOrBlank() && !containsPhoneNumber(name)) {
                            return name
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "WhatsApp Data lookup gagal: ${e.message}")
        }

        // Tahap 4: Fallback digit-stripped pada seluruh kontak telepon (menangani format "0812-3456-7890" / "0812 3456 7890")
        try {
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                null
            )?.use { cursor ->
                val nameCol = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numCol = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                while (cursor.moveToNext()) {
                    val dbNum = if (numCol != -1) cursor.getString(numCol)?.filter { it.isDigit() } ?: "" else ""
                    if (dbNum.length >= shortSuffix.length &&
                        (dbNum.endsWith(suffix) || dbNum.endsWith(shortSuffix))
                    ) {
                        val name = if (nameCol != -1) cursor.getString(nameCol)?.trim() else null
                        if (!name.isNullOrBlank() && !containsPhoneNumber(name)) {
                            return name
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Fallback digit-stripped lookup gagal: ${e.message}")
        }

        return null
    }
}
