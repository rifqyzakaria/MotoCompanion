package com.motocompanion.util

import android.app.Notification
import android.service.notification.StatusBarNotification

/**
 * Memformat notifikasi navigasi Google Maps menjadi instruksi Turn-by-Turn yang ringkas
 * dan mudah dibaca di layar TFT dashboard motor.
 *
 * Contoh transformasi:
 * - "Belok kiri ke Jalan H. Nawi" -> "↰ ke Jln. H. Nawi"
 * - "Belok kanan menuju Jl. Sudirman" -> "↱ ke Jln. Sudirman"
 * - "Belok sedikit ke kiri ke Jalan Raya Bogor" -> "↖ ke Jln. Raya Bogor"
 * - "Putar balik ke Jalan Antasari" -> "↶ ke Jln. Antasari"
 * - "Turn left onto Jalan H. Nawi" -> "↰ ke Jln. H. Nawi"
 */
object NavigationDirectionFormatter {

    const val GOOGLE_MAPS_PKG = "com.google.android.apps.maps"

    data class CompactNavInstruction(
        val displayTitle: String,
        val displaySubtitle: String,
        val rawKey: String
    )

    private val distanceRegex = Regex(
        "\\b\\d+(?:[.,]\\d+)?\\s*(?:m|km|meter|ft|mi|yd)\\b",
        RegexOption.IGNORE_CASE
    )

    private val etaRegex = Regex(
        "\\b\\d+\\s*(?:mnt|menit|min|mins|jam|hr|hrs)\\b",
        RegexOption.IGNORE_CASE
    )

    private val roundaboutExitRegex = Regex(
        "(?:jalan\\s+keluar|keluar|exit)\\s*(?:ke[-\\s]*)?(\\d+)(?:st|nd|rd|th)?",
        RegexOption.IGNORE_CASE
    )

    private val streetPrefixRegex = Regex(
        "\\b(?:jalan|jln\\.?|jl\\.?)\\s+",
        RegexOption.IGNORE_CASE
    )

    private val alleyPrefixRegex = Regex(
        "\\b(?:gang|gg\\.?)\\s+",
        RegexOption.IGNORE_CASE
    )

    private val complexPrefixRegex = Regex(
        "\\b(?:kompleks|komplek|komp\\.?)\\s+",
        RegexOption.IGNORE_CASE
    )

    // Kata pengantar manuver yang sudah terwakili oleh simbol panah arah
    private val verboseManeuverPrefixes = listOf(
        // Bundaran (ID & EN)
        Regex("^di\\s+bundaran,?\\s*ambil\\s+(?:jalan\\s+)?keluar\\s*(?:ke[-\\s]*\\d+)?\\s*", RegexOption.IGNORE_CASE),
        Regex("^at\\s+(?:the\\s+)?roundabout,?\\s*take\\s+(?:the\\s+)?\\d+(?:st|nd|rd|th)?\\s+exit\\s*", RegexOption.IGNORE_CASE),
        Regex("^keluar\\s+bundaran\\s*", RegexOption.IGNORE_CASE),
        // Putar balik
        Regex("^putar\\s+balik\\s*", RegexOption.IGNORE_CASE),
        Regex("^make\\s+a\\s+u-?turn\\s*", RegexOption.IGNORE_CASE),
        Regex("^u-?turn\\s*", RegexOption.IGNORE_CASE),
        // Belok tajam / sedikit / tetap di jalur (ID)
        Regex("^belok\\s+(?:tajam|sedikit|agak)\\s+(?:ke\\s+)?(?:kiri|kanan)\\s*", RegexOption.IGNORE_CASE),
        Regex("^serong\\s+(?:ke\\s+)?(?:kiri|kanan)\\s*", RegexOption.IGNORE_CASE),
        Regex("^tetap\\s+di\\s+(?:jalur\\s+|lajur\\s+)?(?:kiri|kanan)\\s*(?:untuk\\s+(?:tetap\\s+di|menuju|masuk))?\\s*", RegexOption.IGNORE_CASE),
        Regex("^ambil\\s+(?:jalan\\s+keluar\\s+|jalur\\s+)?(?:kiri|kanan)\\s*", RegexOption.IGNORE_CASE),
        Regex("^belok\\s+(?:ke\\s+)?(?:kiri|kanan)\\s*", RegexOption.IGNORE_CASE),
        Regex("^terus\\s+lurus\\s*", RegexOption.IGNORE_CASE),
        Regex("^lurus\\s+terus\\s*", RegexOption.IGNORE_CASE),
        Regex("^lanjutkan\\s*", RegexOption.IGNORE_CASE),
        Regex("^ikuti\\s+jalan\\s*", RegexOption.IGNORE_CASE),
        Regex("^gabung\\s*", RegexOption.IGNORE_CASE),
        // Belok / keep / continue (EN)
        Regex("^(?:sharp|slight)\\s+(?:left|right)\\s*", RegexOption.IGNORE_CASE),
        Regex("^turn\\s+(?:sharp\\s+|slight\\s+)?(?:left|right)\\s*", RegexOption.IGNORE_CASE),
        Regex("^keep\\s+(?:left|right)\\s*(?:to\\s+(?:stay\\s+on|continue\\s+on|take))?\\s*", RegexOption.IGNORE_CASE),
        Regex("^take\\s+(?:the\\s+)?(?:left|right|exit)\\s*", RegexOption.IGNORE_CASE),
        Regex("^continue\\s+straight\\s*", RegexOption.IGNORE_CASE),
        Regex("^continue\\s*", RegexOption.IGNORE_CASE),
        Regex("^go\\s+straight\\s*", RegexOption.IGNORE_CASE),
        Regex("^head\\s+(?:north|south|east|west|northeast|northwest|southeast|southwest)\\s*", RegexOption.IGNORE_CASE),
        Regex("^merge\\s*", RegexOption.IGNORE_CASE)
    )

    private val destinationPrepositionRegex = Regex(
        "^(?:ke|menuju(?:\\s+ke)?|masuk(?:\\s+ke)?|di|onto|toward|towards|on|into|to)\\s+",
        RegexOption.IGNORE_CASE
    )

    private val preserveUpperAcronyms = setOf(
        "TB", "KH", "DR", "DI", "MT", "RS", "KM", "NO", "HR", "IR", "JL", "DKI", "MRT", "LRT", "KRL", "TOL"
    )

    /**
     * Memeriksa apakah notifikasi Google Maps merupakan notifikasi navigasi aktif (bukan promo/ulasan).
     */
    fun isActiveNavigationNotification(sbn: StatusBarNotification): Boolean {
        if (sbn.packageName != GOOGLE_MAPS_PKG) return false
        val notif = sbn.notification ?: return false
        val isOngoing = (notif.flags and Notification.FLAG_ONGOING_EVENT) != 0
        val isNavCategory = notif.category == Notification.CATEGORY_NAVIGATION
        if (!isOngoing && !isNavCategory) return false

        val extras = notif.extras ?: return false
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString() ?: ""
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString() ?: ""
        val combined = "$title $text $subText $bigText".trim()
        if (combined.isBlank()) return false

        val lower = combined.lowercase()
        if (lower.contains("mengunduh peta") ||
            lower.contains("downloading") ||
            lower.contains("ulasan") ||
            lower.contains("review") ||
            lower.contains("berbagi lokasi") ||
            lower.contains("location sharing")
        ) {
            return false
        }

        return isNavCategory ||
            distanceRegex.containsMatchIn(combined) ||
            etaRegex.containsMatchIn(combined) ||
            hasTurnKeyword(lower)
    }

    /**
     * Mengekstrak dan meringkas instruksi belokan Google Maps untuk layar TFT motor.
     */
    fun formatFromNotification(sbn: StatusBarNotification): CompactNavInstruction? {
        if (!isActiveNavigationNotification(sbn)) return null
        val extras = sbn.notification?.extras ?: return null

        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim().orEmpty()
        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()

        val candidates = listOf(bigText, text, title).filter { it.isNotBlank() }
        if (candidates.isEmpty()) return null

        // Cari bagian jarak (mis. "200 m", "1,2 km") dan ETA (mis. "12 mnt")
        val distanceToken = extractDistance(title)
            ?: extractDistance(text)
            ?: extractDistance(bigText)
            ?: ""

        val etaToken = listOf(subText, text, title)
            .firstOrNull { etaRegex.containsMatchIn(it) && !hasTurnKeyword(it.lowercase()) }
            ?.replace('\n', ' ')
            ?.trim()
            .orEmpty()

        // Pilih kalimat utama yang paling deskriptif untuk manuver & nama jalan
        val primaryInstruction = pickPrimaryInstruction(title, text, bigText)
        if (primaryInstruction.isBlank()) return null

        val compactTitle = formatInstructionLine(primaryInstruction)
        if (compactTitle.isBlank()) return null

        val subtitleParts = mutableListOf<String>()
        if (distanceToken.isNotBlank() && !compactTitle.contains(distanceToken, ignoreCase = true)) {
            subtitleParts.add(distanceToken)
        }
        if (etaToken.isNotBlank()) {
            subtitleParts.add(etaToken)
        }
        val compactSubtitle = if (subtitleParts.isNotEmpty()) {
            subtitleParts.joinToString(" · ")
        } else {
            "Google Maps"
        }

        val cleanTitle = compactTitle.take(44)
        val cleanSubtitle = compactSubtitle.take(44)
        return CompactNavInstruction(
            displayTitle = cleanTitle,
            displaySubtitle = cleanSubtitle,
            rawKey = "$cleanTitle|$distanceToken"
        )
    }

    /**
     * Meringkas satu kalimat instruksi arah menjadi format singkat TFT:
     * contoh: "Belok kiri ke jalan h. Nawi" -> "↰ ke Jln. H. Nawi"
     */
    fun formatInstructionLine(rawInstruction: String): String {
        val singleLine = rawInstruction
            .replace('\n', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
        if (singleLine.isBlank()) return ""

        val lower = singleLine.lowercase()
        val arrow = detectManeuverArrow(lower)
        val roundaboutExit = if (lower.contains("bundaran") || lower.contains("roundabout")) {
            roundaboutExitRegex.find(singleLine)?.groupValues?.getOrNull(1)
        } else null

        // Hapus jarak di awal jika sudah dipindah ke subtitle (mis. "200 m - Belok kiri...")
        var body = singleLine
            .replace(Regex("^(?:dalam\\s+|in\\s+)?\\d+(?:[.,]\\d+)?\\s*(?:m|km|meter|ft|mi|yd)\\s*[-·,:]?\\s*", RegexOption.IGNORE_CASE), "")
            .trim()

        // Hilangkan frasa manuver yang berlebihan karena sudah diwakili panah
        var strippedManeuver = false
        for (pattern in verboseManeuverPrefixes) {
            val replaced = pattern.replaceFirst(body, "").trim()
            if (replaced.length < body.length) {
                body = replaced
                strippedManeuver = true
                break
            }
        }

        // Tangani pola "menuju ke ..." / "onto ..." -> normalisasi menjadi "ke ..."
        val hasPreposition = destinationPrepositionRegex.containsMatchIn(body)
        if (hasPreposition) {
            val target = destinationPrepositionRegex.replaceFirst(body, "").trim()
            body = if (target.isNotBlank()) "ke $target" else body
        } else if (strippedManeuver && body.isNotBlank() && !isDestinationArrival(lower)) {
            body = "ke $body"
        }

        // Singkat nama jalan ("Jalan " / "Jl. " -> "Jln. ") dan rapikan kapitalisasi
        body = abbreviateAndFormatStreet(body)

        // Jika teks tersisa kosong (mis. hanya "Belok kiri"), tampilkan label arah ringkas
        if (body.isBlank()) {
            body = fallbackShortManeuverLabel(lower)
        }

        val prefix = if (!roundaboutExit.isNullOrBlank()) {
            "$arrow Kel. $roundaboutExit"
        } else {
            arrow
        }

        return "$prefix $body".replace(Regex("\\s+"), " ").trim()
    }

    private fun pickPrimaryInstruction(title: String, text: String, bigText: String): String {
        val ordered = listOf(bigText, text, title).filter { it.isNotBlank() }
        // Prioritaskan kandidat yang mengandung kata manuver atau nama jalan
        ordered.firstOrNull { candidate ->
            val l = candidate.lowercase()
            hasTurnKeyword(l) || streetPrefixRegex.containsMatchIn(candidate)
        }?.let { return it }

        // Hindari memilih string yang hanya berisi jarak ("200 m") atau hanya ETA ("12 mnt")
        ordered.firstOrNull { candidate ->
            !isOnlyDistanceOrEta(candidate)
        }?.let { return it }

        return ordered.firstOrNull().orEmpty()
    }

    private fun isOnlyDistanceOrEta(text: String): Boolean {
        val stripped = distanceRegex.replace(text, "")
            .replace(etaRegex, "")
            .replace(Regex("[·•,\\-\\s()\\d:]+"), "")
        return stripped.isBlank()
    }

    private fun extractDistance(text: String): String? {
        if (text.isBlank()) return null
        return distanceRegex.find(text)?.value?.trim()
    }

    private fun hasTurnKeyword(lower: String): Boolean {
        return lower.contains("belok") ||
            lower.contains("putar balik") ||
            lower.contains("bundaran") ||
            lower.contains("terus lurus") ||
            lower.contains("lurus") ||
            lower.contains("lanjutkan") ||
            lower.contains("tetap di") ||
            lower.contains("serong") ||
            lower.contains("menuju") ||
            lower.contains("tujuan") ||
            lower.contains("turn ") ||
            lower.contains("left") ||
            lower.contains("right") ||
            lower.contains("u-turn") ||
            lower.contains("roundabout") ||
            lower.contains("continue") ||
            lower.contains("straight") ||
            lower.contains("keep ") ||
            lower.contains("onto ") ||
            lower.contains("toward") ||
            lower.contains("arrive") ||
            lower.contains("destination")
    }

    private fun isDestinationArrival(lower: String): Boolean {
        return lower.contains("tiba") ||
            lower.contains("tujuan") ||
            lower.contains("sampai") ||
            lower.contains("arrive") ||
            lower.contains("destination")
    }

    private fun detectManeuverArrow(lower: String): String {
        return when {
            lower.contains("putar balik") || lower.contains("u-turn") || lower.contains("uturn") -> "↶"
            lower.contains("bundaran") || lower.contains("roundabout") -> "↻"
            lower.contains("belok tajam ke kiri") || lower.contains("sharp left") -> "↰"
            lower.contains("belok tajam ke kanan") || lower.contains("sharp right") -> "↱"
            lower.contains("sedikit ke kiri") || lower.contains("agak ke kiri") ||
                lower.contains("serong kiri") || lower.contains("jalur kiri") ||
                lower.contains("lajur kiri") || lower.contains("slight left") ||
                lower.contains("keep left") -> "↖"
            lower.contains("sedikit ke kanan") || lower.contains("agak ke kanan") ||
                lower.contains("serong kanan") || lower.contains("jalur kanan") ||
                lower.contains("lajur kanan") || lower.contains("slight right") ||
                lower.contains("keep right") -> "↗"
            lower.contains("kiri") || lower.contains("left") -> "↰"
            lower.contains("kanan") || lower.contains("right") -> "↱"
            isDestinationArrival(lower) -> "◎"
            else -> "↑"
        }
    }

    private fun fallbackShortManeuverLabel(lower: String): String {
        return when {
            lower.contains("putar balik") || lower.contains("u-turn") -> "Putar Balik"
            lower.contains("bundaran") || lower.contains("roundabout") -> "Bundaran"
            lower.contains("kiri") || lower.contains("left") -> "Kiri"
            lower.contains("kanan") || lower.contains("right") -> "Kanan"
            isDestinationArrival(lower) -> "Tujuan"
            else -> "Lurus"
        }
    }

    private fun abbreviateAndFormatStreet(raw: String): String {
        var text = raw.trim(' ', '-', '·', ',', ':')
        if (text.isBlank()) return ""

        text = streetPrefixRegex.replace(text, "Jln. ")
        text = alleyPrefixRegex.replace(text, "Gg. ")
        text = complexPrefixRegex.replace(text, "Komp. ")

        val words = text.split(Regex("\\s+"))
        val formatted = words.mapIndexed { idx, word ->
            when {
                word.equals("ke", ignoreCase = true) && idx == 0 -> "ke"
                word.equals("di", ignoreCase = true) -> "di"
                word.equals("dan", ignoreCase = true) -> "dan"
                word.equals("Jln.", ignoreCase = true) -> "Jln."
                word.equals("Gg.", ignoreCase = true) -> "Gg."
                word.equals("Komp.", ignoreCase = true) -> "Komp."
                preserveUpperAcronyms.contains(word.trimEnd('.').uppercase()) -> word.uppercase()
                // Inisial satu huruf seperti "h." -> "H."
                word.length == 2 && word[0].isLetter() && word[1] == '.' -> "${word[0].uppercaseChar()}."
                // Kapitalisasi kata jalan huruf kecil ("nawi" -> "Nawi") tanpa merusak kata yang sudah memiliki huruf kapital internal
                word.isNotEmpty() && word.all { !it.isUpperCase() } -> {
                    word.replaceFirstChar { it.uppercaseChar() }
                }
                else -> word
            }
        }

        return formatted.joinToString(" ")
            .replace(Regex("(?i)^ke\\s+ke\\s+"), "ke ")
            .trim()
    }
}
