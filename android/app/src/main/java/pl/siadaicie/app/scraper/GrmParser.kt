package pl.siadaicie.app.scraper

import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import pl.siadaicie.app.domain.SeatFilterPrefs
import pl.siadaicie.app.domain.WagonCorridorInfo
import pl.siadaicie.app.domain.WagonLayout
import pl.siadaicie.app.domain.WagonSeatLayout
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

object EicAppVersion {
    const val DEFAULT = "1.6.31"
    private val SEMVER_REGEX = Regex("^(\\d+\\.\\d+\\.\\d+)(?:_[a-zA-Z0-9_-]+)?$")
    private val currentRef = java.util.concurrent.atomic.AtomicReference(DEFAULT)

    fun current(): String = currentRef.get()

    fun desktopWersja(): String = "${currentRef.get()}_desktop"

    fun updateFromObserved(raw: String?) {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return
        val m = SEMVER_REGEX.matchEntire(trimmed) ?: return
        val semver = m.groupValues[1]
        if (semver.isNotEmpty()) {
            currentRef.set(semver)
        }
    }

    internal fun resetForTest() {
        currentRef.set(DEFAULT)
    }
}

object GrmParser {
    const val TARGET_CLASS = 2

    const val TAG_BIKE = "BIKE"
    const val TAG_PREGNANT = "PREGNANT"
    const val TAG_CHILD = "CHILD"
    const val TAG_ELDERLY = "ELDERLY"
    const val TAG_PRM_ASSIST = "PRM_ASSIST"
    const val TAG_WHEELCHAIR = "WHEELCHAIR"
    const val TAG_QUIET = "QUIET"
    const val TAG_WINDOW = "WINDOW"
    const val TAG_AISLE = "AISLE"
    const val TAG_TABLE = "TABLE"

    private val RESTRICTED_TAGS = setOf(
        TAG_BIKE,
        TAG_PREGNANT,
        TAG_CHILD,
        TAG_ELDERLY,
        TAG_PRM_ASSIST,
        TAG_WHEELCHAIR
    )

    private val PRM_WHEELCHAIR_MARKERS = listOf(
        "na wózku",
        "na wozku",
        "wózku inwalidzkim",
        "wozku inwalidzkim",
        "opiekuna osoby na wózku",
        "opiekuna osoby na wozku",
        "wózek inwalidzki",
        "wozek inwalidzki"
    )

    private val SOLD_OUT_MARKERS = listOf(
        "brak_miejsc",
        "brak miejsc",
        "brak wolnych miejsc",
        "brak dostępnych wagonów",
        "wyprzedan",
        "wyczerpano pulę miejsc"
    )

    private val SEAT_ARIA_REGEX = Regex("miejsce\\s+(\\d+)", RegexOption.IGNORE_CASE)
    private val TIME_HH_MM_REGEX = Regex("^(\\d{1,2}):(\\d{2})$")
    private val DATE_YYYY_MM_DD_REGEX = Regex("^(\\d{4})-(\\d{2})-(\\d{2})$")
    private val GRM_TEMPLATE_REGEX = Regex("^(https?://[^/]+)/grm/(?:sklad/wbnet|wagon/svg/wbnet(?:_v2)?)/([^/]+)/([^/]+)/")
    private val IFRAME_DATETIME_REGEX = Regex("^(\\d{4})-(\\d{2})-(\\d{2})[T\\s+](\\d{2}):(\\d{2})")

    data class GrmUrlTemplate(
        val host: String,
        val category: String,
        val trainNo: String,
        val useV2: Boolean = false
    )

    data class GrmIframeParams(
        val apiHost: String,
        val category: String,
        val trainNo: String,
        val fromEpa: String,
        val toEpa: String,
        val depDt: String,
        val arrDt: String,
        val parlament: String = "false",
        val apiKey: String? = null
    )

    fun isPrmWheelchairLabel(ariaLabel: String?): Boolean {
        val low = (ariaLabel ?: "").lowercase()
        return PRM_WHEELCHAIR_MARKERS.any { it in low }
    }

    fun isRestrictedTag(tag: String): Boolean = tag in RESTRICTED_TAGS

    fun formatSeatTagPl(tag: String): String = when (tag) {
        TAG_BIKE -> "Rower"
        TAG_PREGNANT -> "Kobieta w ciąży"
        TAG_CHILD -> "Z dzieckiem"
        TAG_ELDERLY -> "Senior"
        TAG_PRM_ASSIST -> "Niepełnosprawność"
        TAG_WHEELCHAIR -> "Osoba na wózku"
        TAG_QUIET -> "Strefa ciszy"
        TAG_WINDOW -> "Okno"
        TAG_AISLE -> "Korytarz"
        TAG_TABLE -> "Stolik"
        else -> tag
    }

    /**
     * Tier hierarchy:
     * 0 = Normal / Quiet zone / comfort-only
     * 1 = Bike
     * 2 = Pregnant / Child / Elderly / PRM without wheelchair
     * 3 = Wheelchair
     */
    fun seatPriorityTier(tags: List<String>): Int = when {
        TAG_WHEELCHAIR in tags -> 3
        TAG_PREGNANT in tags || TAG_CHILD in tags || TAG_ELDERLY in tags || TAG_PRM_ASSIST in tags -> 2
        TAG_BIKE in tags -> 1
        else -> 0
    }

    fun seatTierPenalty(tags: List<String>): Double = when (seatPriorityTier(tags)) {
        1 -> 3.0
        2 -> 8.0
        3 -> 15.0
        else -> 0.0
    }

    fun isSeatAllowed(tags: List<String>, prefs: SeatFilterPrefs): Boolean {
        if (TAG_WHEELCHAIR in tags && !prefs.allowWheelchair) return false
        if (TAG_PREGNANT in tags && !prefs.allowPregnant) return false
        if (TAG_CHILD in tags && !prefs.allowChild) return false
        if (TAG_ELDERLY in tags && !prefs.allowElderly) return false
        if (TAG_PRM_ASSIST in tags && !prefs.allowPrmAssist) return false
        if (TAG_BIKE in tags && !prefs.allowBike) return false
        return true
    }

    fun isSoldOutReason(reason: String?): Boolean {
        val low = (reason ?: "").lowercase()
        return SOLD_OUT_MARKERS.any { it in low }
    }

    fun isSeatmapWagonsUnavailableError(reason: String?): Boolean {
        val low = (reason ?: "").lowercase()
        return "brak dostępnych wagonów" in low || "brak dostepnych wagonow" in low
    }

    /**
     * Classifies e-IC connection card text for a given ticketClass:
     * - "AVAILABLE": standing ticket without guaranteed seat is available
     * - "OVERBOOKED": chosen class is completely sold out / unavailable
     * - "SPECIAL_ONLY": general seats sold out, only special seats remain
     */
    fun classifyStandingStatusFromCardText(cardText: String?, ticketClass: Int = TARGET_CLASS): String? {
        val low = (cardText ?: "").replace(Regex("\\s+"), " ").trim().lowercase()
        if (low.isEmpty()) return null
        val classPrefix = "klasa $ticketClass:"
        val snippet = if (classPrefix in low) {
            low.substringAfter(classPrefix).take(260)
        } else {
            low
        }
        if ("bez gwarancji miejsca" in snippet || "bilet bez gwarancji" in snippet) {
            return "AVAILABLE"
        }
        if (
            "zostały wyprzedane" in snippet ||
            "zostaly wyprzedane" in snippet ||
            "wyprzedano miejsca" in snippet ||
            "brak wolnych miejsc" in snippet ||
            "klasa $ticketClass niedostępna" in low ||
            "klasa $ticketClass niedostepna" in low
        ) {
            return "OVERBOOKED"
        }
        if ("miejsca specjalne" in snippet) {
            return "SPECIAL_ONLY"
        }
        return null
    }

    /**
     * Checks whether the opposite ticket class (e.g. Class 1 when scanning Class 2)
     * appears to have purchasable tickets on the e-IC connection card.
     */
    fun isAlternateClassAvailableFromCardText(cardText: String?, ticketClass: Int = TARGET_CLASS): Boolean {
        val low = (cardText ?: "").replace(Regex("\\s+"), " ").trim().lowercase()
        if (low.isEmpty()) return false
        val otherClass = if (ticketClass == 2) 1 else 2
        val prefix = "klasa $otherClass:"
        if (prefix !in low) return false
        val after = low.substringAfter(prefix)
        val snippet = after.substringBefore("klasa $ticketClass:").take(160)
        val unavailable = listOf(
            "zostały wyprzedane",
            "zostaly wyprzedane",
            "wyprzedano",
            "brak miejsc",
            "brak wolnych miejsc",
            "niedostępna",
            "niedostepna",
            "zablokowana"
        ).any { it in snippet }
        if (unavailable) return false
        return ("zł" in snippet || "zl" in snippet || "pln" in snippet || "kup bilet" in snippet || "wybierz" in snippet)
    }

    fun collectFilteredSpecialLabels(
        map: pl.siadaicie.app.domain.FullTrainAvailabilityMap,
        seatFilters: SeatFilterPrefs
    ): List<String> {
        val found = LinkedHashSet<String>()
        for (seg in map.segments) {
            for ((wNo, seats) in seg.carriages) {
                for (sNo in seats) {
                    val tags = seg.seatTags["${wNo}_$sNo"].orEmpty()
                    if (!isSeatAllowed(tags, seatFilters)) {
                        for (t in tags) {
                            if (isRestrictedTag(t)) {
                                found.add(formatSeatTagPl(t))
                            }
                        }
                    }
                }
            }
        }
        return found.toList()
    }

    fun parseGrmWagonSvg(svgXml: String, ticketClass: Int = TARGET_CLASS): List<String> {
        return parseGrmWagonSvgWithMeta(svgXml, ticketClass, includeWheelchair = false).first
    }

    fun parseGrmWagonSvgWithMeta(
        svgXml: String,
        ticketClass: Int = TARGET_CLASS,
        includeWheelchair: Boolean = true
    ): Pair<List<String>, Map<String, List<String>>> {
        if (svgXml.isBlank()) return emptyList<String>() to emptyMap()

        val isClass1 = ticketClass == 1
        val seats = HashSet<String>()
        val seatTags = LinkedHashMap<String, LinkedHashSet<String>>()

        fun shouldSkipClass(ariaL: String, dClassL: String): Boolean {
            return if (isClass1) {
                "second class" in dClassL ||
                    (("klasa 2" in ariaL || "kl. 2" in ariaL) &&
                        "klasa 1" !in ariaL && "kl. 1" !in ariaL)
            } else {
                "first class" in dClassL ||
                    (("klasa 1" in ariaL || "kl. 1" in ariaL) &&
                        "klasa 2" !in ariaL && "kl. 2" !in ariaL)
            }
        }

        var cleaned = svgXml.trim()
        if ("<svg" in cleaned && !cleaned.startsWith("<svg") && !cleaned.startsWith("<?xml")) {
            val start = cleaned.indexOf("<svg")
            val end = cleaned.lastIndexOf("</svg>")
            if (start != -1 && end != -1 && end > start) {
                cleaned = cleaned.substring(start, end + "</svg>".length)
            }
        }

        val doc = Jsoup.parse(cleaned, "", Parser.xmlParser())
        for (g in doc.select("g")) {
            val aria = g.attr("aria-label")
            val dClass = g.attr("data-class")
            val ariaL = aria.lowercase()
            val dClassL = dClass.lowercase()

            if ("wolne" !in ariaL) continue
            if ("niedostepne" in ariaL || "niedostępne" in ariaL) continue
            if (shouldSkipClass(ariaL, dClassL)) continue

            val textParts = ArrayList<String>(4)
            textParts.add(ariaL)
            var iconCode = ""
            var carriageCode = ""
            for (el in g.allElements) {
                val tName = el.tagName()
                if (tName.endsWith("special", ignoreCase = true)) {
                    val pl = el.attr("pl").trim()
                    val en = el.attr("en").trim()
                    val txt = el.text().trim()
                    if (pl.isNotEmpty()) textParts.add(pl.lowercase())
                    if (en.isNotEmpty()) textParts.add(en.lowercase())
                    if (txt.isNotEmpty()) textParts.add(txt.lowercase())
                    if (iconCode.isEmpty()) iconCode = el.attr("iconcode").trim().uppercase()
                    if (carriageCode.isEmpty()) carriageCode = el.attr("carriagecode").trim()
                } else if (tName.equals("title", ignoreCase = true)) {
                    val txt = el.text().trim()
                    if (txt.isNotEmpty()) textParts.add(txt.lowercase())
                }
            }
            val combined = textParts.joinToString(" | ")
            val isWheelchair = isPrmWheelchairLabel(combined) || iconCode in setOf("6", "S6") || carriageCode == "6"
            if (isWheelchair && !includeWheelchair) continue

            var num = g.selectFirst("text")?.text()?.trim().orEmpty()
            if (num.isEmpty() || num.toIntOrNull() == null) {
                num = SEAT_ARIA_REGEX.find(aria)?.groupValues?.getOrNull(1).orEmpty()
            }
            if (num.toIntOrNull() != null) {
                seats.add(num)
                val tagSet = seatTags.getOrPut(num) { LinkedHashSet() }
                if (isWheelchair) {
                    tagSet.add(TAG_WHEELCHAIR)
                } else if ("niepełnosprawn" in combined || "niepelnosprawn" in combined || "ograniczon" in combined) {
                    tagSet.add(TAG_PRM_ASSIST)
                }
                if ("rower" in combined || iconCode == "S1" || carriageCode == "24") {
                    tagSet.add(TAG_BIKE)
                }
                if ("w ciąży" in combined || "w ciazy" in combined || "ciężarn" in combined || "ciezarn" in combined) {
                    tagSet.add(TAG_PREGNANT)
                }
                if ("z dzieckiem" in combined || "matk" in combined || "rodzin" in combined) {
                    tagSet.add(TAG_CHILD)
                }
                if ("starsz" in combined || "senior" in combined) {
                    tagSet.add(TAG_ELDERLY)
                }
                if ("strefa ciszy" in combined || "ciszy" in combined) {
                    tagSet.add(TAG_QUIET)
                }
                if ("okno" in combined) {
                    tagSet.add(TAG_WINDOW)
                }
                if ("korytarz" in combined) {
                    tagSet.add(TAG_AISLE)
                }
                if ("stolik" in combined) {
                    tagSet.add(TAG_TABLE)
                }
            }
        }

        val sortedSeats = seats.sortedBy { it.toIntOrNull() ?: Int.MAX_VALUE }
        val finalTags = LinkedHashMap<String, List<String>>()
        for (s in sortedSeats) {
            val tags = seatTags[s]?.toList().orEmpty()
            if (tags.isNotEmpty()) {
                finalTags[s] = tags
            }
        }
        return sortedSeats to finalTags
    }

    data class SkladCompositionMeta(
        val carriageOrder: List<Int> = emptyList(),
        val unavailableCarriages: List<Int> = emptyList(),
        val warsCarriageNo: Int? = null,
        val alternateClassAvailable: Boolean = false
    )

    private val WARS_TYPE_MARKERS = listOf("WR", "WARS", "GASTR", "RESTAUR", "BAR", "BISTRO")
    private val SERVICE_ONLY_MARKERS = listOf("WR", "WARS", "WL", "BC", "GASTR", "RESTAUR", "BAR", "BISTRO")

    fun extractSkladCompositionMeta(
        skladJson: JSONObject,
        ticketClass: Int = TARGET_CLASS
    ): SkladCompositionMeta {
        val unavailStrSet = LinkedHashSet<String>()
        val unavailInts = ArrayList<Int>()
        val unavailArr = skladJson.optJSONArray("wagonyNiedostepne")
        if (unavailArr != null) {
            for (i in 0 until unavailArr.length()) {
                val raw = unavailArr.opt(i)?.toString()?.trim().orEmpty()
                if (raw.isNotEmpty() && raw != "null" && unavailStrSet.add(raw)) {
                    raw.toIntOrNull()?.let { unavailInts.add(it) }
                }
            }
        }

        val orderedCarriages = LinkedHashSet<Int>()
        val serviceWagons = HashSet<String>()
        var warsCarriageNo: Int? = null

        val wagonyArr = skladJson.optJSONArray("wagony")
        if (wagonyArr != null) {
            for (i in 0 until wagonyArr.length()) {
                val item = wagonyArr.opt(i) ?: continue
                if (item is JSONObject) {
                    val wNoStr = (
                        item.opt("nr")
                            ?: item.opt("number")
                            ?: item.opt("numer")
                            ?: item.opt("nrWagonu")
                        )?.toString()?.trim().orEmpty()
                    val wInt = wNoStr.toIntOrNull()
                    if (wInt != null) orderedCarriages.add(wInt)

                    val typeText = listOf(
                        item.opt("typ"),
                        item.opt("type"),
                        item.opt("rodzaj"),
                        item.opt("opis"),
                        item.opt("kategoria"),
                        item.opt("uslugi")
                    ).mapNotNull { it?.toString() }.joinToString(" ").uppercase()

                    val isGastroFlag = item.optBoolean("czyGastronomiczny", false) ||
                        item.optBoolean("gastronomia", false) ||
                        item.optBoolean("wars", false)
                    val isWars = isGastroFlag || WARS_TYPE_MARKERS.any { it in typeText }
                    if (isWars && wInt != null && warsCarriageNo == null) {
                        warsCarriageNo = wInt
                    }
                    if (wNoStr.isNotEmpty() && (isWars || SERVICE_ONLY_MARKERS.any { it in typeText })) {
                        serviceWagons.add(wNoStr)
                    }
                } else {
                    item.toString().trim().toIntOrNull()?.let { orderedCarriages.add(it) }
                }
            }
        }

        // Inspect live e-IC `wagonyUdogodnienia` map ("312" = diningCar / WARS / Bistro)
        // Note: on ED250 Pendolino, wagon 3 has both "302" (Class 2) and "312" (Bistro),
        // so we detect warsCarriageNo WITHOUT excluding combo bistro+seat wagons from target class.
        val udogObj = skladJson.optJSONObject("wagonyUdogodnienia")
        if (udogObj != null && warsCarriageNo == null) {
            for (wInt in orderedCarriages) {
                val codesArr = udogObj.optJSONArray(wInt.toString()) ?: continue
                for (cIdx in 0 until codesArr.length()) {
                    if (codesArr.opt(cIdx)?.toString()?.trim() == "312") {
                        warsCarriageNo = wInt
                        break
                    }
                }
                if (warsCarriageNo != null) break
            }
            if (warsCarriageNo == null) {
                val uKeys = udogObj.keys()
                while (uKeys.hasNext()) {
                    val wk = uKeys.next().trim()
                    val codesArr = udogObj.optJSONArray(wk) ?: continue
                    var has312 = false
                    for (cIdx in 0 until codesArr.length()) {
                        if (codesArr.opt(cIdx)?.toString()?.trim() == "312") {
                            has312 = true
                            break
                        }
                    }
                    if (has312) {
                        wk.toIntOrNull()?.let { warsCarriageNo = it }
                        if (warsCarriageNo != null) break
                    }
                }
            }
        }

        for (key in listOf("klasa1", "klasa2", "wagonyNiedostepne")) {
            val arr = skladJson.optJSONArray(key) ?: continue
            for (i in 0 until arr.length()) {
                arr.opt(i)?.toString()?.trim()?.toIntOrNull()?.let { orderedCarriages.add(it) }
            }
        }
        val schematObj = skladJson.optJSONObject("wagonySchemat")
        if (schematObj != null) {
            val keys = schematObj.keys()
            val extra = ArrayList<Int>()
            while (keys.hasNext()) {
                keys.next().trim().toIntOrNull()?.let { extra.add(it) }
            }
            extra.sorted().forEach { orderedCarriages.add(it) }
        }

        val otherClassKey = if (ticketClass == 1) "klasa2" else "klasa1"
        val otherArr = skladJson.optJSONArray(otherClassKey)
        var altAvailable = false
        if (otherArr != null) {
            val hasSchemat = schematObj != null && schematObj.length() > 0
            for (i in 0 until otherArr.length()) {
                val wNo = otherArr.opt(i)?.toString()?.trim().orEmpty()
                if (wNo.isEmpty() || wNo == "null" || wNo in unavailStrSet || wNo in serviceWagons) continue
                if (hasSchemat && schematObj!!.optString(wNo, "").isBlank()) continue
                altAvailable = true
                break
            }
        }

        return SkladCompositionMeta(
            carriageOrder = orderedCarriages.toList(),
            unavailableCarriages = unavailInts,
            warsCarriageNo = warsCarriageNo,
            alternateClassAvailable = altAvailable
        )
    }

    fun selectGrmTargetWagons(
        skladJson: JSONObject,
        ticketClass: Int = TARGET_CLASS
    ): Pair<List<Pair<String, String>>, Boolean> {
        val classKey = if (ticketClass == 1) "klasa1" else "klasa2"
        val hasKey = skladJson.has(classKey)

        val unavailable = HashSet<String>()
        val unavailArr = skladJson.optJSONArray("wagonyNiedostepne")
        if (unavailArr != null) {
            for (i in 0 until unavailArr.length()) {
                val item = unavailArr.opt(i)?.toString()?.trim().orEmpty()
                if (item.isNotEmpty() && item != "null") unavailable.add(item)
            }
        }

        val schematMap = HashMap<String, String>()
        val schematObj = skladJson.optJSONObject("wagonySchemat")
        if (schematObj != null) {
            val keys = schematObj.keys()
            while (keys.hasNext()) {
                val k = keys.next().trim()
                val v = schematObj.opt(k)?.toString()?.trim().orEmpty()
                if (k.isNotEmpty() && v.isNotEmpty() && v != "null") {
                    schematMap[k] = v
                }
            }
        }

        val serviceWagons = HashSet<String>()
        val wagonyArr = skladJson.optJSONArray("wagony")
        if (wagonyArr != null) {
            for (i in 0 until wagonyArr.length()) {
                val wObj = wagonyArr.optJSONObject(i) ?: continue
                val wNo = (wObj.opt("nr") ?: wObj.opt("number"))?.toString()?.trim().orEmpty()
                val wType = (wObj.opt("typ") ?: wObj.opt("type"))?.toString()?.uppercase().orEmpty()
                if (wNo.isNotEmpty() && listOf("WR", "WARS", "WL", "BC").any { it in wType }) {
                    serviceWagons.add(wNo)
                }
            }
        }

        val targets = ArrayList<Pair<String, String>>()
        val seen = HashSet<String>()
        val classArr = skladJson.optJSONArray(classKey)
        if (classArr != null) {
            for (i in 0 until classArr.length()) {
                val wNo = classArr.opt(i)?.toString()?.trim().orEmpty()
                if (wNo.isEmpty() || wNo == "null" || wNo in seen || wNo in unavailable || wNo in serviceWagons) {
                    continue
                }
                val schemaId = schematMap[wNo].orEmpty()
                if (schemaId.isEmpty()) continue
                seen.add(wNo)
                targets.add(wNo to schemaId)
            }
        }

        return targets to hasKey
    }

    fun shiftQueryTime(departureTime: String, offsetMinutes: Int = -10): String {
        val clean = departureTime.trim().ifEmpty { "12:00" }
        val m = TIME_HH_MM_REGEX.matchEntire(clean) ?: return clean
        val hh = m.groupValues[1].toIntOrNull() ?: return clean
        val mm = m.groupValues[2].toIntOrNull() ?: return clean
        val total = (hh * 60 + mm + offsetMinutes).coerceIn(0, 23 * 60 + 59)
        return "%02d:%02d".format(total / 60, total % 60)
    }

    fun normalizeIsoDate(dateStr: String): String {
        var clean = dateStr.trim()
        if ("." in clean) {
            val parts = clean.split(".")
            if (parts.size == 3 && parts[2].length == 4) {
                clean = "${parts[2]}-${parts[1]}-${parts[0]}"
            }
        }
        return clean
    }

    fun buildEicSearchUrl(
        fromEva: String,
        toEva: String,
        dateStr: String,
        departureTime: String,
        directOnly: Boolean = true,
        passengerCount: Int = 1
    ): String {
        val cleanDate = normalizeIsoDate(dateStr)
        val queryTime = shiftQueryTime(departureTime, offsetMinutes = -10)
        val polbez = if (directOnly) "1" else "0"
        val safePax = passengerCount.coerceIn(1, 6)
        val ticketCodes = List(safePax) { "1010" }.joinToString(";")
        return "https://ebilet.intercity.pl/wyszukiwanie?" +
            "dwyj=$cleanDate&swyj=${fromEva.trim()}&sprzy=${toEva.trim()}&" +
            "time=$queryTime&przy=0&sprzez=&ticket100=$ticketCodes&ticket50=&polbez=$polbez"
    }

    fun formatGrmDateTime(dateStr: String, hhMm: String): String? {
        val cleanDate = normalizeIsoDate(dateStr)
        val mDate = DATE_YYYY_MM_DD_REGEX.matchEntire(cleanDate) ?: return null
        val mTime = TIME_HH_MM_REGEX.matchEntire(hhMm.trim()) ?: return null
        val hh = mTime.groupValues[1].toIntOrNull() ?: return null
        val mm = mTime.groupValues[2].toIntOrNull() ?: return null
        if (hh !in 0..23 || mm !in 0..59) return null
        return "${mDate.groupValues[1]}${mDate.groupValues[2]}${mDate.groupValues[3]}%02d%02d".format(hh, mm)
    }

    fun parseGrmUrlTemplate(skladUrl: String?, svgUrl: String? = null): GrmUrlTemplate? {
        for (candidate in listOfNotNull(skladUrl, svgUrl)) {
            val trimmed = candidate.trim()
            if (trimmed.isEmpty()) continue
            val m = GRM_TEMPLATE_REGEX.find(trimmed)
            if (m != null) {
                val low = trimmed.lowercase()
                val isV2 = "/wbnet_v2/" in low || low.endsWith("/false") || low.endsWith("/true")
                return GrmUrlTemplate(
                    host = m.groupValues[1],
                    category = m.groupValues[2],
                    trainNo = m.groupValues[3],
                    useV2 = isV2
                )
            }
        }
        return null
    }

    fun parseGrmIframeUrl(iframeUrl: String?): GrmIframeParams? {
        val raw = iframeUrl?.trim().orEmpty()
        if (raw.isEmpty() || "grm" !in raw.lowercase()) return null
        val qIdx = raw.indexOf('?')
        if (qIdx < 0 || qIdx >= raw.length - 1) return null
        val query = raw.substring(qIdx + 1).substringBefore('#')
        val params = HashMap<String, String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val rawKey = if (eq >= 0) pair.substring(0, eq) else pair
            val rawVal = if (eq >= 0) pair.substring(eq + 1) else ""
            val key = try {
                java.net.URLDecoder.decode(rawKey, "UTF-8")
            } catch (_: Exception) {
                rawKey
            }
            val value = try {
                java.net.URLDecoder.decode(rawVal, "UTF-8")
            } catch (_: Exception) {
                rawVal
            }
            if (key.isNotEmpty() && !params.containsKey(key)) {
                params[key] = value.trim()
            }
        }

        fun pick(name: String): String =
            params[name].orEmpty().ifBlank { params["trains[0].$name"].orEmpty() }.trim()

        val category = pick("category")
        val trainNo = pick("number").ifBlank { pick("trainNumber") }
        val fromEpa = pick("fromStationCode")
        val toEpa = pick("toStationCode")
        val depRaw = pick("firstStationDateTime")
        val arrRaw = pick("lastStationDateTime")
        if (category.isEmpty() || trainNo.isEmpty() || fromEpa.isEmpty() || toEpa.isEmpty()) {
            return null
        }

        fun compactDt(value: String): String? {
            val m = IFRAME_DATETIME_REGEX.find(value.trim()) ?: return null
            return m.groupValues[1] + m.groupValues[2] + m.groupValues[3] + m.groupValues[4] + m.groupValues[5]
        }

        val depDt = compactDt(depRaw) ?: return null
        val arrDt = compactDt(arrRaw) ?: return null
        val parlRaw = pick("parlament").lowercase()
        val parlament = if (parlRaw == "true" || parlRaw == "false") parlRaw else "false"
        val apiKey = pick("apiKey").ifBlank { null }

        return GrmIframeParams(
            apiHost = "https://api-gateway.intercity.pl",
            category = category,
            trainNo = trainNo,
            fromEpa = fromEpa,
            toEpa = toEpa,
            depDt = depDt,
            arrDt = arrDt,
            parlament = parlament,
            apiKey = apiKey
        )
    }

    fun buildGrmSkladUrl(
        template: GrmUrlTemplate,
        fromEpa: String,
        toEpa: String,
        depDt: String,
        arrDt: String
    ): String {
        return if (template.useV2) {
            "${template.host}/grm/sklad/wbnet/${template.category}/${template.trainNo}/" +
                "$depDt/${fromEpa.trim()}/$arrDt/${toEpa.trim()}/false"
        } else {
            "${template.host}/grm/sklad/wbnet/${template.category}/${template.trainNo}/" +
                "$arrDt/${fromEpa.trim()}/$depDt/${toEpa.trim()}"
        }
    }

    fun buildGrmSvgUrl(
        template: GrmUrlTemplate,
        wagonNo: String,
        schemaId: String,
        fromEpa: String,
        toEpa: String,
        depDt: String,
        arrDt: String
    ): String {
        return if (template.useV2) {
            "${template.host}/grm/wagon/svg/wbnet_v2/${template.category}/${template.trainNo}/" +
                "${wagonNo.trim()}/${schemaId.trim()}/$depDt/$arrDt/${fromEpa.trim()}/${toEpa.trim()}/false"
        } else {
            "${template.host}/grm/wagon/svg/wbnet/${template.category}/${template.trainNo}/" +
                "${wagonNo.trim()}/${schemaId.trim()}/$depDt/$arrDt/${fromEpa.trim()}/${toEpa.trim()}"
        }
    }

    private val TRANSFORM_TRANSLATE_REGEX = Regex("translate\\(\\s*(-?\\d+(?:\\.\\d+)?)(?:[\\s,]+(-?\\d+(?:\\.\\d+)?))?\\s*\\)", RegexOption.IGNORE_CASE)
    private val TRANSFORM_MATRIX_REGEX = Regex(
        "matrix\\(\\s*(-?\\d+(?:\\.\\d+)?)[\\s,]+(-?\\d+(?:\\.\\d+)?)[\\s,]+(-?\\d+(?:\\.\\d+)?)[\\s,]+(-?\\d+(?:\\.\\d+)?)[\\s,]+(-?\\d+(?:\\.\\d+)?)[\\s,]+(-?\\d+(?:\\.\\d+)?)\\s*\\)",
        RegexOption.IGNORE_CASE
    )
    private val PATH_MOVE_REGEX = Regex("[Mm]\\s*(-?\\d+(?:\\.\\d+)?)[\\s,]+(-?\\d+(?:\\.\\d+)?)")

    private fun parseDoubleAttr(raw: String?): Double? {
        val cleaned = raw?.trim()?.replace("px", "")?.replace(",", ".") ?: return null
        if (cleaned.isEmpty()) return null
        return cleaned.toDoubleOrNull()
    }

    private fun parseTransformOffset(transform: String?): Pair<Double, Double> {
        if (transform.isNullOrBlank()) return 0.0 to 0.0
        var tx = 0.0
        var ty = 0.0
        for (m in TRANSFORM_TRANSLATE_REGEX.findAll(transform)) {
            tx += m.groupValues[1].toDoubleOrNull() ?: 0.0
            ty += m.groupValues.getOrNull(2)?.toDoubleOrNull() ?: 0.0
        }
        for (m in TRANSFORM_MATRIX_REGEX.findAll(transform)) {
            tx += m.groupValues[5].toDoubleOrNull() ?: 0.0
            ty += m.groupValues[6].toDoubleOrNull() ?: 0.0
        }
        return tx to ty
    }

    private fun extractCumulativeTransform(el: Element): Pair<Double, Double> {
        var tx = 0.0
        var ty = 0.0
        var cur: Element? = el
        while (cur != null) {
            val (dx, dy) = parseTransformOffset(cur.attr("transform"))
            tx += dx
            ty += dy
            cur = cur.parent()
        }
        return tx to ty
    }

    /**
     * UIC 580 standard PKP compartment seating fallback when SVG coordinates are absent:
     * 6-seat compartment: window (5, 6), middle (3, 4), aisle (1, 2).
     * 8-seat compartment: window (5, 6), inner-window (7, 8), inner-aisle (3, 4), aisle (1, 2).
     */
    fun pkpCompartmentNeighbors(seatNo: String, compartmentSeats: List<String>): List<String> {
        val n = seatNo.toIntOrNull() ?: return emptyList()
        val compSet = compartmentSeats.toSet()
        val unit = n % 10
        val base = (n / 10) * 10
        val hasEightSeat = "${base + 7}" in compSet || "${base + 8}" in compSet
        val pairMap = if (hasEightSeat) {
            mapOf(
                5 to listOf(7),
                6 to listOf(8),
                7 to listOf(5, 3),
                8 to listOf(6, 4),
                3 to listOf(7, 1),
                4 to listOf(8, 2),
                1 to listOf(3),
                2 to listOf(4)
            )
        } else {
            mapOf(
                5 to listOf(3),
                6 to listOf(4),
                3 to listOf(5, 1),
                4 to listOf(6, 2),
                1 to listOf(3),
                2 to listOf(4),
                7 to listOf(5, 3),
                8 to listOf(6, 4)
            )
        }
        val candidates = pairMap[unit].orEmpty()
            .map { (base + it).toString() }
            .filter { it in compSet && it != seatNo }
        if (candidates.isNotEmpty()) return candidates.take(2)
        return compartmentSeats
            .filter { it != seatNo && it.toIntOrNull() != null }
            .sortedBy { abs((it.toIntOrNull() ?: 999) - n) }
            .take(1)
    }

    fun parseGrmWagonLayout(
        svgXml: String,
        ticketClass: Int = TARGET_CLASS,
        carriageNo: Int = 0
    ): WagonLayout? {
        if (svgXml.isBlank()) return null
        val isClass1 = ticketClass == 1

        fun shouldSkipClass(ariaL: String, dClassL: String): Boolean {
            return if (isClass1) {
                "second class" in dClassL ||
                    (("klasa 2" in ariaL || "kl. 2" in ariaL) && "klasa 1" !in ariaL && "kl. 1" !in ariaL)
            } else {
                "first class" in dClassL ||
                    (("klasa 1" in ariaL || "kl. 1" in ariaL) && "klasa 2" !in ariaL && "kl. 2" !in ariaL)
            }
        }

        var cleaned = svgXml.trim()
        if ("<svg" in cleaned && !cleaned.startsWith("<svg") && !cleaned.startsWith("<?xml")) {
            val start = cleaned.indexOf("<svg")
            val end = cleaned.lastIndexOf("</svg>")
            if (start != -1 && end != -1 && end > start) {
                cleaned = cleaned.substring(start, end + "</svg>".length)
            }
        }

        val doc = Jsoup.parse(cleaned, "", Parser.xmlParser())
        val svgEl = doc.selectFirst("svg")
        var vbMinY = 0.0
        var vbH = 0.0
        val vbStr = svgEl?.attr("viewBox")?.ifBlank { svgEl.attr("viewbox") }.orEmpty()
        if (vbStr.isNotBlank()) {
            val parts = vbStr.trim().split(Regex("[\\s,]+")).mapNotNull { it.toDoubleOrNull() }
            if (parts.size == 4) {
                vbMinY = parts[1]
                vbH = parts[3]
            }
        } else if (svgEl != null) {
            vbH = parseDoubleAttr(svgEl.attr("height")) ?: 0.0
        }

        data class RawSeat(
            val seatNo: String,
            var x: Double,
            var y: Double,
            val compartment: Int?,
            val tags: LinkedHashSet<String>
        )

        val seatsByNo = LinkedHashMap<String, RawSeat>()
        for (g in doc.select("g")) {
            val aria = g.attr("aria-label")
            val dClass = g.attr("data-class")
            if (aria.isBlank() && dClass.isBlank()) continue
            val ariaL = aria.lowercase()
            val dClassL = dClass.lowercase()
            if (shouldSkipClass(ariaL, dClassL)) continue
            val looksLikeSeat = dClassL.isNotBlank() ||
                listOf("miejsce", "wolne", "zajęte", "zajete", "niedostępne", "niedostepne", "seat").any { it in ariaL }
            if (!looksLikeSeat) continue

            var num = g.selectFirst("text")?.text()?.trim().orEmpty()
            if (num.isEmpty() || num.toIntOrNull() == null) {
                num = SEAT_ARIA_REGEX.find(aria)?.groupValues?.getOrNull(1).orEmpty()
            }
            val numInt = num.toIntOrNull() ?: continue

            val textParts = ArrayList<String>(4)
            textParts.add(ariaL)
            var iconCode = ""
            var carriageCode = ""
            for (el in g.allElements) {
                val tName = el.tagName()
                if (tName.endsWith("special", ignoreCase = true)) {
                    el.attr("pl").trim().takeIf { it.isNotEmpty() }?.let { textParts.add(it.lowercase()) }
                    el.attr("en").trim().takeIf { it.isNotEmpty() }?.let { textParts.add(it.lowercase()) }
                    el.text().trim().takeIf { it.isNotEmpty() }?.let { textParts.add(it.lowercase()) }
                    if (iconCode.isEmpty()) iconCode = el.attr("iconcode").trim().uppercase()
                    if (carriageCode.isEmpty()) carriageCode = el.attr("carriagecode").trim()
                } else if (tName.equals("title", ignoreCase = true)) {
                    el.text().trim().takeIf { it.isNotEmpty() }?.let { textParts.add(it.lowercase()) }
                }
            }
            val combined = textParts.joinToString(" | ")
            val tags = LinkedHashSet<String>()
            val isWheelchair = isPrmWheelchairLabel(combined) || iconCode in setOf("6", "S6") || carriageCode == "6"
            if (isWheelchair) tags.add(TAG_WHEELCHAIR)
            else if ("niepełnosprawn" in combined || "niepelnosprawn" in combined || "ograniczon" in combined) tags.add(TAG_PRM_ASSIST)
            if ("rower" in combined || iconCode == "S1" || carriageCode == "24") tags.add(TAG_BIKE)
            if ("w ciąży" in combined || "w ciazy" in combined || "ciężarn" in combined || "ciezarn" in combined) tags.add(TAG_PREGNANT)
            if ("z dzieckiem" in combined || "matk" in combined || "rodzin" in combined) tags.add(TAG_CHILD)
            if ("starsz" in combined || "senior" in combined) tags.add(TAG_ELDERLY)
            if ("strefa ciszy" in combined || "ciszy" in combined) tags.add(TAG_QUIET)
            if ("okno" in combined) tags.add(TAG_WINDOW)
            if ("korytarz" in combined) tags.add(TAG_AISLE)
            if ("stolik" in combined) tags.add(TAG_TABLE)

            val (accTx, accTy) = extractCumulativeTransform(g)
            val rect = g.selectFirst("rect") ?: g.selectFirst("image")
            val circle = g.selectFirst("circle")
            val textEl = g.selectFirst("text")
            val pathEl = g.selectFirst("path")

            var sx = 0.0
            var sy = 0.0
            var foundXy = false
            if (rect != null) {
                val rx = parseDoubleAttr(rect.attr("x"))
                val ry = parseDoubleAttr(rect.attr("y"))
                if (rx != null && ry != null) {
                    val rw = parseDoubleAttr(rect.attr("width")) ?: 0.0
                    val rh = parseDoubleAttr(rect.attr("height")) ?: 0.0
                    val (ctx, cty) = parseTransformOffset(rect.attr("transform"))
                    sx = accTx + ctx + rx + rw / 2.0
                    sy = accTy + cty + ry + rh / 2.0
                    foundXy = true
                }
            }
            if (!foundXy && circle != null) {
                val cx = parseDoubleAttr(circle.attr("cx"))
                val cy = parseDoubleAttr(circle.attr("cy"))
                if (cx != null && cy != null) {
                    sx = accTx + cx
                    sy = accTy + cy
                    foundXy = true
                }
            }
            if (!foundXy && textEl != null) {
                val tx = parseDoubleAttr(textEl.attr("x"))
                val ty = parseDoubleAttr(textEl.attr("y"))
                if (tx != null && ty != null) {
                    val (ctx, cty) = parseTransformOffset(textEl.attr("transform"))
                    sx = accTx + ctx + tx
                    sy = accTy + cty + ty
                    foundXy = true
                }
            }
            if (!foundXy && pathEl != null) {
                val m = PATH_MOVE_REGEX.find(pathEl.attr("d"))
                if (m != null) {
                    sx = accTx + (m.groupValues[1].toDoubleOrNull() ?: 0.0)
                    sy = accTy + (m.groupValues[2].toDoubleOrNull() ?: 0.0)
                    foundXy = true
                }
            }
            if (!foundXy && (accTx != 0.0 || accTy != 0.0)) {
                sx = accTx
                sy = accTy
            }

            val comp = if (numInt >= 10) numInt / 10 else 1
            val existing = seatsByNo[num]
            if (existing == null) {
                seatsByNo[num] = RawSeat(num, sx, sy, comp, tags)
            } else {
                existing.tags.addAll(tags)
                if (existing.x == 0.0 && existing.y == 0.0 && (sx != 0.0 || sy != 0.0)) {
                    existing.x = sx
                    existing.y = sy
                }
            }
        }

        if (seatsByNo.isEmpty()) return null
        val sortedRaw = seatsByNo.values.sortedBy { it.seatNo.toIntOrNull() ?: Int.MAX_VALUE }

        // Compute median nearest-neighbor distance dMin
        val nnDists = ArrayList<Double>(sortedRaw.size)
        for (i in sortedRaw.indices) {
            var best = Double.POSITIVE_INFINITY
            for (j in sortedRaw.indices) {
                if (i == j) continue
                val d = hypot(sortedRaw[i].x - sortedRaw[j].x, sortedRaw[i].y - sortedRaw[j].y)
                if (d > 5.0 && d < best) best = d
            }
            if (best.isFinite()) nnDists.add(best)
        }
        nnDists.sort()
        val dMin = if (nnDists.isNotEmpty()) nnDists[nnDists.size / 2] else 32.0
        val rowTol = max(10.0, dMin * 0.42)

        val ys = sortedRaw.map { it.y }.sorted()
        val yClusters = ArrayList<MutableList<Double>>()
        for (yVal in ys) {
            if (yClusters.isEmpty()) {
                yClusters.add(mutableListOf(yVal))
            } else {
                val last = yClusters.last()
                val avg = last.average()
                if (abs(yVal - avg) > rowTol) yClusters.add(mutableListOf(yVal)) else last.add(yVal)
            }
        }
        val yLevels = yClusters.map { it.average() }
        val gaps = (0 until (yLevels.size - 1)).map { yLevels[it + 1] - yLevels[it] }

        var middleIdx: Int? = null
        if (gaps.size >= 2) {
            val minGap = gaps.filter { it > 0.5 }.minOrNull() ?: 1.0
            val maxGap = gaps.maxOrNull() ?: 0.0
            val idx = gaps.indexOf(maxGap)
            if (maxGap >= minGap * 1.32) middleIdx = idx
        }
        val topHasWin = yLevels.isNotEmpty() && sortedRaw.any { abs(it.y - yLevels.first()) <= rowTol && TAG_WINDOW in it.tags }
        val botHasWin = yLevels.size >= 3 && sortedRaw.any { abs(it.y - yLevels.last()) <= rowTol && TAG_WINDOW in it.tags }
        val units90 = sortedRaw.count { (it.seatNo.toIntOrNull() ?: 0) % 10 in setOf(0, 9) }
        val hasTable = sortedRaw.any { TAG_TABLE in it.tags }
        val isOpen = middleIdx != null || (topHasWin && botHasWin) || units90 >= 2 || hasTable

        val layoutType = if (isOpen) "open" else "compartment"
        val corridor = if (isOpen) {
            val splitI = middleIdx ?: ((yLevels.size - 1) / 2).coerceAtLeast(0)
            WagonCorridorInfo(
                position = "middle",
                y1 = yLevels.getOrNull(splitI),
                y2 = yLevels.getOrNull(splitI + 1)
            )
        } else {
            val spaceTop = if (vbH > 0.0) (ys.first() - vbMinY) else 0.0
            val spaceBot = if (vbH > 0.0) ((vbMinY + vbH) - ys.last()) else 1.0
            WagonCorridorInfo(position = if (spaceTop > spaceBot * 1.25) "top" else "bottom")
        }

        val coordsValid = sortedRaw.size >= 2 && (abs(sortedRaw.maxOf { it.x } - sortedRaw.minOf { it.x }) > 1.0 || abs(ys.last() - ys.first()) > 1.0)
        val byComp = sortedRaw.groupBy { it.compartment }.mapValues { entry -> entry.value.map { it.seatNo } }
        val maxAdjDist = dMin * 1.55

        val finalSeats = sortedRaw.mapIndexed { i, a ->
            val nbrs = if (!coordsValid) {
                pkpCompartmentNeighbors(a.seatNo, byComp[a.compartment].orEmpty())
            } else {
                val cands = ArrayList<Pair<Double, String>>()
                for (j in sortedRaw.indices) {
                    if (i == j) continue
                    val b = sortedRaw[j]
                    val dx = abs(a.x - b.x)
                    val dy = abs(a.y - b.y)
                    val dist = hypot(dx, dy)
                    if (dist <= 1e-3 || dist > maxAdjDist) continue
                    if (layoutType == "compartment" && a.compartment != null && a.compartment != b.compartment) continue
                    if (dx <= dMin * 0.55 && dy <= maxAdjDist) {
                        cands.add(dist to b.seatNo)
                    }
                }
                cands.sortedWith(compareBy<Pair<Double, String>> { it.first }.thenBy { it.second.toIntOrNull() ?: 999 })
                    .take(2)
                    .map { it.second }
            }
            WagonSeatLayout(
                seatNo = a.seatNo,
                x = a.x,
                y = a.y,
                compartment = a.compartment,
                tags = a.tags.toList(),
                neighbors = nbrs
            )
        }

        return WagonLayout(
            carriageNo = carriageNo,
            source = "grm_svg",
            layoutType = layoutType,
            corridor = corridor,
            seats = finalSeats
        )
    }

    fun synthesizeFallbackWagonLayout(
        carriageNo: Int,
        seatNumbers: List<String>,
        seatTagsByNo: Map<String, List<String>> = emptyMap()
    ): WagonLayout {
        val numericSeats = seatNumbers.mapNotNull { it.toIntOrNull()?.toString() }.distinct()
            .sortedBy { it.toIntOrNull() ?: Int.MAX_VALUE }
        val compMap = LinkedHashMap<Int, MutableList<String>>()
        for (s in numericSeats) {
            val n = s.toIntOrNull() ?: continue
            val comp = if (n >= 10) n / 10 else 1
            compMap.getOrPut(comp) { ArrayList() }.add(s)
        }
        val compIds = compMap.keys.sorted()
        val seatsOut = ArrayList<WagonSeatLayout>()
        val compW = 112.0
        val compGap = 14.0
        val padX = 28.0
        val padY = 26.0
        val rowH = 36.0

        compIds.forEachIndexed { idx, compId ->
            val group = compMap[compId].orEmpty()
            val units = group.mapNotNull { it.toIntOrNull()?.rem(10) }.toSet()
            val isEightSeat = 7 in units || 8 in units
            val slots = if (isEightSeat) {
                listOf(5, 6, 7, 8, 3, 4, 1, 2)
            } else {
                listOf(5, 6, 3, 4, 1, 2)
            }
            val base = if (compId >= 1 && group.any { (it.toIntOrNull() ?: 0) >= 10 }) compId * 10 else 0
            val compAll = if (base > 0) {
                (slots.map { (base + it).toString() } + group).distinct()
            } else {
                group
            }
            val ox = padX + idx * (compW + compGap)
            // UIC 580: window (5, 6) at top, middle (3, 4; plus 7, 8 in 8-seat), corridor/aisle (1, 2) at bottom
            val slotPos = if (isEightSeat) {
                mapOf(
                    5 to (ox + 28.0 to padY),
                    6 to (ox + 84.0 to padY),
                    7 to (ox + 28.0 to padY + rowH),
                    8 to (ox + 84.0 to padY + rowH),
                    3 to (ox + 28.0 to padY + 2 * rowH),
                    4 to (ox + 84.0 to padY + 2 * rowH),
                    1 to (ox + 28.0 to padY + 3 * rowH),
                    2 to (ox + 84.0 to padY + 3 * rowH)
                )
            } else {
                mapOf(
                    5 to (ox + 28.0 to padY),
                    6 to (ox + 84.0 to padY),
                    3 to (ox + 28.0 to padY + rowH),
                    4 to (ox + 84.0 to padY + rowH),
                    1 to (ox + 28.0 to padY + 2 * rowH),
                    2 to (ox + 84.0 to padY + 2 * rowH)
                )
            }
            compAll.forEachIndexed { sIdx, sNo ->
                val u = (sNo.toIntOrNull() ?: 0) % 10
                val (sx, sy) = slotPos[u] ?: ((ox + if (sIdx % 2 == 0) 28.0 else 84.0) to (padY + (sIdx / 2) * rowH))
                val tags = seatTagsByNo[sNo].orEmpty().toMutableList()
                if (u in setOf(5, 6) && TAG_WINDOW !in tags) tags.add(TAG_WINDOW)
                else if (u in setOf(1, 2) && TAG_AISLE !in tags) tags.add(TAG_AISLE)
                seatsOut.add(
                    WagonSeatLayout(
                        seatNo = sNo,
                        x = sx,
                        y = sy,
                        compartment = compId,
                        tags = tags,
                        neighbors = pkpCompartmentNeighbors(sNo, compAll)
                    )
                )
            }
        }

        return WagonLayout(
            carriageNo = carriageNo,
            source = "synthesized",
            layoutType = "compartment",
            corridor = WagonCorridorInfo(position = "bottom"),
            seats = seatsOut
        )
    }

    fun computeArrivalDayOffset(
        arrivalTime: String,
        departureTime: String,
        depDayOffset: Int
    ): Int {
        val mArr = TIME_HH_MM_REGEX.matchEntire(arrivalTime.trim()) ?: return depDayOffset.coerceAtLeast(0)
        val mDep = TIME_HH_MM_REGEX.matchEntire(departureTime.trim()) ?: return depDayOffset.coerceAtLeast(0)
        val arrMin = (mArr.groupValues[1].toIntOrNull() ?: 0) * 60 + (mArr.groupValues[2].toIntOrNull() ?: 0)
        val depMin = (mDep.groupValues[1].toIntOrNull() ?: 0) * 60 + (mDep.groupValues[2].toIntOrNull() ?: 0)
        return if (arrMin > depMin + 300) {
            (depDayOffset - 1).coerceAtLeast(0)
        } else {
            depDayOffset.coerceAtLeast(0)
        }
    }
}
