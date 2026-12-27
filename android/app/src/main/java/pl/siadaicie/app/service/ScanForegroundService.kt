package pl.siadaicie.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.siadaicie.app.MainActivity
import pl.siadaicie.app.data.ScanHistoryItem
import pl.siadaicie.app.data.ScanHistoryStore
import pl.siadaicie.app.data.StationsRepository
import pl.siadaicie.app.domain.FullTrainAvailabilityMap
import pl.siadaicie.app.domain.SeatFilterPrefs
import pl.siadaicie.app.optimizer.GroupMode
import pl.siadaicie.app.optimizer.OptimizationProfile
import pl.siadaicie.app.optimizer.OptimizationStrategy
import pl.siadaicie.app.optimizer.OptimizerConfig
import pl.siadaicie.app.optimizer.SeatOptimizer
import pl.siadaicie.app.scraper.EbiletWebViewScanner
import pl.siadaicie.app.scraper.GrmParser
import pl.siadaicie.app.scraper.ScheduleClient

data class ScanProgressState(
    val isRunning: Boolean = false,
    val progress: Int = 0,
    val statusMessage: String = "",
    val logs: List<String> = emptyList(),
    val availabilityMap: FullTrainAvailabilityMap? = null,
    val strategies: List<OptimizationStrategy> = emptyList(),
    val error: String? = null,
    val ticketClass: Int = 2,
    val trainNumber: String = "",
    val fromStation: String = "",
    val toStation: String = "",
    val travelDate: String = "",
    val fastPathUsed: Boolean = false,
    val noSeatmapMode: Boolean = false,
    val fullRouteStandingStatus: String? = null,
    val alternateClassAvailable: Boolean = false,
    val bikeSuggestion: String? = null,
    val fullRouteBookingUrl: String? = null,
    val loadedFromHistoryAtMs: Long? = null,
    val distinctProfiles: List<OptimizationProfile> = emptyList(),
    val debugWebView: android.webkit.WebView? = null,
    val excludedCarriages: Set<Int> = emptySet(),
    val excludedSeats: Set<String> = emptySet(),
    val unavailableCarriages: List<Int> = emptyList(),
    val warsCarriageNo: Int? = null,
    val failedSegmentCount: Int = 0,
    val partialWagonWarnings: List<String> = emptyList(),
    val isRetryingFailedSegments: Boolean = false
)

class ScanForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var scanJob: Job? = null
    private var tripTickerJob: Job? = null
    private val userCancelled = AtomicBoolean(false)

    companion object {
        const val CHANNEL_ID = "siadaicie_scan_channel"
        const val CHANNEL_ID_DONE = "siadaicie_scan_done_v2"
        const val NOTIFICATION_ID = 1001
        private const val NOTIFICATION_ID_DONE = 2002
        const val ACTION_START = "pl.siadaicie.app.action.START_SCAN"
        const val ACTION_CANCEL = "pl.siadaicie.app.action.CANCEL_SCAN"
        const val ACTION_RETRY_FAILED = "pl.siadaicie.app.action.RETRY_FAILED"
        const val ACTION_TRIP_START = "pl.siadaicie.app.action.TRIP_START"
        const val ACTION_TRIP_SHIFT_DELAY = "pl.siadaicie.app.action.TRIP_SHIFT_DELAY"
        const val ACTION_TRIP_SET_DELAY = "pl.siadaicie.app.action.TRIP_SET_DELAY"
        const val ACTION_TRIP_STOP = "pl.siadaicie.app.action.TRIP_STOP"

        const val EXTRA_OPEN_RESULT = "open_result"
        const val EXTRA_DELAY_DELTA_MIN = "delay_delta_min"
        const val EXTRA_DELAY_TOTAL_MIN = "delay_total_min"

        const val EXTRA_FROM = "from_station"
        const val EXTRA_TO = "to_station"
        const val EXTRA_DATE = "travel_date"
        const val EXTRA_TRAIN = "train_number"
        const val EXTRA_DEP_TIME = "dep_time"
        const val EXTRA_CLASS = "ticket_class"
        const val EXTRA_PROFILE = "profile"
        const val EXTRA_FORCE_FULL = "force_full"
        const val EXTRA_ALLOW_BIKE = "allow_bike"
        const val EXTRA_ALLOW_PREGNANT = "allow_pregnant"
        const val EXTRA_ALLOW_CHILD = "allow_child"
        const val EXTRA_ALLOW_ELDERLY = "allow_elderly"
        const val EXTRA_ALLOW_PRM_ASSIST = "allow_prm_assist"
        const val EXTRA_ALLOW_WHEELCHAIR = "allow_wheelchair"

        private val _state = MutableStateFlow(ScanProgressState())
        val state: StateFlow<ScanProgressState> = _state.asStateFlow()
        val tripAssistantState: StateFlow<TripAssistantState> = TripAssistant.state

        @Volatile
        private var currentProfile: OptimizationProfile = OptimizationProfile.BALANCED
        @Volatile
        private var currentSeatFilters: SeatFilterPrefs = SeatFilterPrefs()
        @Volatile
        private var currentPassengerCount: Int = 1
        @Volatile
        private var currentGroupMode: GroupMode = GroupMode.TOGETHER
        @Volatile
        private var currentExcludedCarriages: Set<Int> = emptySet()
        @Volatile
        private var currentExcludedSeats: Set<String> = emptySet()
        private val appInForeground = AtomicBoolean(true)

        fun setAppInForeground(inFg: Boolean) {
            appInForeground.set(inFg)
        }

        fun startScan(
            context: Context,
            fromStation: String,
            toStation: String,
            travelDate: String,
            trainNumber: String,
            depTime: String,
            ticketClass: Int,
            profile: OptimizationProfile,
            forceFull: Boolean,
            seatFilters: SeatFilterPrefs = SeatFilterPrefs(),
            passengerCount: Int = 1,
            groupMode: GroupMode = GroupMode.TOGETHER
        ) {
            currentProfile = profile
            currentSeatFilters = seatFilters
            currentPassengerCount = passengerCount.coerceIn(1, 8)
            currentGroupMode = groupMode
            currentExcludedCarriages = emptySet()
            currentExcludedSeats = emptySet()
            val intent = Intent(context, ScanForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_FROM, fromStation)
                putExtra(EXTRA_TO, toStation)
                putExtra(EXTRA_DATE, travelDate)
                putExtra(EXTRA_TRAIN, trainNumber)
                putExtra(EXTRA_DEP_TIME, depTime)
                putExtra(EXTRA_CLASS, ticketClass)
                putExtra(EXTRA_PROFILE, profile.name)
                putExtra(EXTRA_FORCE_FULL, forceFull)
                putExtra(EXTRA_ALLOW_BIKE, seatFilters.allowBike)
                putExtra(EXTRA_ALLOW_PREGNANT, seatFilters.allowPregnant)
                putExtra(EXTRA_ALLOW_CHILD, seatFilters.allowChild)
                putExtra(EXTRA_ALLOW_ELDERLY, seatFilters.allowElderly)
                putExtra(EXTRA_ALLOW_PRM_ASSIST, seatFilters.allowPrmAssist)
                putExtra(EXTRA_ALLOW_WHEELCHAIR, seatFilters.allowWheelchair)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun cancelScan(context: Context) {
            val intent = Intent(context, ScanForegroundService::class.java).apply {
                action = ACTION_CANCEL
            }
            context.startService(intent)
        }

        fun retryFailedSegmentsOnly(context: Context) {
            val current = _state.value
            val map = current.availabilityMap ?: return
            if (current.isRunning) return
            if (map.segments.none { it.status == "SCRAPE_ERROR" }) return
            val intent = Intent(context, ScanForegroundService::class.java).apply {
                action = ACTION_RETRY_FAILED
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun updateExclusions(
            excludedCarriages: Set<Int>,
            excludedSeats: Set<String>
        ) {
            recomputeStrategies(
                profile = currentProfile,
                seatFilters = currentSeatFilters,
                passengerCount = currentPassengerCount,
                groupMode = currentGroupMode,
                excludedCarriages = excludedCarriages,
                excludedSeats = excludedSeats
            )
        }

        fun excludeCarriage(carriageNo: Int) {
            if (carriageNo <= 0) return
            updateExclusions(
                excludedCarriages = currentExcludedCarriages + carriageNo,
                excludedSeats = currentExcludedSeats
            )
        }

        fun excludeSeat(carriageNo: Int, seatNo: String) {
            val cleanSeat = seatNo.trim()
            if (carriageNo <= 0 || cleanSeat.isEmpty()) return
            updateExclusions(
                excludedCarriages = currentExcludedCarriages,
                excludedSeats = currentExcludedSeats + "${carriageNo}_$cleanSeat"
            )
        }

        fun clearExclusions() {
            updateExclusions(emptySet(), emptySet())
        }

        fun recomputeProfile(profile: OptimizationProfile) {
            recomputeStrategies(
                profile = profile,
                seatFilters = currentSeatFilters,
                passengerCount = currentPassengerCount,
                groupMode = currentGroupMode,
                excludedCarriages = currentExcludedCarriages,
                excludedSeats = currentExcludedSeats
            )
        }

        fun recomputeStrategies(
            profile: OptimizationProfile,
            seatFilters: SeatFilterPrefs,
            passengerCount: Int = currentPassengerCount,
            groupMode: GroupMode = currentGroupMode,
            excludedCarriages: Set<Int> = currentExcludedCarriages,
            excludedSeats: Set<String> = currentExcludedSeats
        ) {
            currentProfile = profile
            currentSeatFilters = seatFilters
            currentPassengerCount = passengerCount.coerceIn(1, 8)
            currentGroupMode = groupMode
            currentExcludedCarriages = excludedCarriages
            currentExcludedSeats = excludedSeats
            val current = _state.value
            val map = current.availabilityMap ?: return
            val strategies = computeStrategiesForMap(
                map = map,
                profile = profile,
                seatFilters = seatFilters,
                passengerCount = currentPassengerCount,
                groupMode = currentGroupMode,
                excludedCarriages = excludedCarriages,
                excludedSeats = excludedSeats
            )
            val distinctProfiles = computeDistinctProfilesForMap(
                map = map,
                seatFilters = seatFilters,
                passengerCount = currentPassengerCount,
                groupMode = currentGroupMode,
                excludedCarriages = excludedCarriages,
                excludedSeats = excludedSeats,
                activeProfile = profile,
                activeStrategies = strategies
            )
            val failedCount = map.segments.count { it.status == "SCRAPE_ERROR" }
            val allFailed = map.segments.isNotEmpty() && failedCount == map.segments.size
            val emptyMsg = if (strategies.isEmpty()) {
                buildFilteredEmptyMessage(map, current.ticketClass, seatFilters, excludedCarriages, excludedSeats)
            } else {
                current.statusMessage
            }
            _state.value = current.copy(
                strategies = strategies,
                statusMessage = emptyMsg,
                noSeatmapMode = map.noSeatmapMode,
                fullRouteStandingStatus = map.fullRouteStandingStatus,
                alternateClassAvailable = map.alternateClassAvailable,
                bikeSuggestion = SeatOptimizer.computeBikeSuggestion(
                    map = map,
                    profile = profile,
                    seatFilters = seatFilters,
                    currentStrategies = strategies,
                    passengerCount = currentPassengerCount,
                    groupMode = currentGroupMode,
                    excludedCarriages = excludedCarriages,
                    excludedSeats = excludedSeats
                ),
                fullRouteBookingUrl = current.fullRouteBookingUrl ?: buildFullRouteBookingUrl(map, currentPassengerCount),
                distinctProfiles = distinctProfiles,
                excludedCarriages = excludedCarriages,
                excludedSeats = excludedSeats,
                unavailableCarriages = map.unavailableCarriages,
                warsCarriageNo = map.warsCarriageNo,
                failedSegmentCount = failedCount,
                partialWagonWarnings = collectPartialWagonWarnings(map),
                error = if (allFailed) current.error else null
            )
        }

        fun loadFromHistory(
            item: ScanHistoryItem,
            profile: OptimizationProfile,
            seatFilters: SeatFilterPrefs = currentSeatFilters,
            passengerCount: Int = currentPassengerCount,
            groupMode: GroupMode = currentGroupMode
        ) {
            currentProfile = profile
            currentSeatFilters = seatFilters
            currentPassengerCount = passengerCount.coerceIn(1, 8)
            currentGroupMode = groupMode
            currentExcludedCarriages = emptySet()
            currentExcludedSeats = emptySet()
            val strategies = computeStrategiesForMap(
                map = item.availabilityMap,
                profile = profile,
                seatFilters = seatFilters,
                passengerCount = currentPassengerCount,
                groupMode = currentGroupMode,
                excludedCarriages = emptySet(),
                excludedSeats = emptySet()
            )
            val distinctProfiles = computeDistinctProfilesForMap(
                map = item.availabilityMap,
                seatFilters = seatFilters,
                passengerCount = currentPassengerCount,
                groupMode = currentGroupMode,
                excludedCarriages = emptySet(),
                excludedSeats = emptySet(),
                activeProfile = profile,
                activeStrategies = strategies
            )
            val failedCount = item.availabilityMap.segments.count { it.status == "SCRAPE_ERROR" }
            val statusMsg = if (strategies.isEmpty()) {
                buildFilteredEmptyMessage(item.availabilityMap, item.ticketClass, seatFilters, emptySet(), emptySet())
            } else {
                "Wczytano z historii analiz"
            }
            _state.value = ScanProgressState(
                isRunning = false,
                progress = 100,
                statusMessage = statusMsg,
                logs = emptyList(),
                availabilityMap = item.availabilityMap,
                strategies = strategies,
                error = null,
                ticketClass = item.ticketClass,
                trainNumber = item.trainNumber,
                fromStation = item.fromStation,
                toStation = item.toStation,
                travelDate = item.travelDate,
                fastPathUsed = item.availabilityMap.fastPathUsed,
                noSeatmapMode = item.availabilityMap.noSeatmapMode,
                fullRouteStandingStatus = item.availabilityMap.fullRouteStandingStatus,
                alternateClassAvailable = item.availabilityMap.alternateClassAvailable,
                bikeSuggestion = SeatOptimizer.computeBikeSuggestion(
                    map = item.availabilityMap,
                    profile = profile,
                    seatFilters = seatFilters,
                    currentStrategies = strategies,
                    passengerCount = currentPassengerCount,
                    groupMode = currentGroupMode
                ),
                fullRouteBookingUrl = buildFullRouteBookingUrl(item.availabilityMap, currentPassengerCount),
                loadedFromHistoryAtMs = item.savedAtEpochMs,
                distinctProfiles = distinctProfiles,
                excludedCarriages = emptySet(),
                excludedSeats = emptySet(),
                unavailableCarriages = item.availabilityMap.unavailableCarriages,
                warsCarriageNo = item.availabilityMap.warsCarriageNo,
                failedSegmentCount = failedCount,
                partialWagonWarnings = collectPartialWagonWarnings(item.availabilityMap)
            )
        }

        private fun collectPartialWagonWarnings(map: FullTrainAvailabilityMap): List<String> =
            map.segments.mapNotNull { seg ->
                seg.partialWagonWarning?.takeIf { it.isNotBlank() }?.let { warn ->
                    "${seg.fromStation} -> ${seg.toStation}: $warn"
                }
            }

        private fun buildFullRouteBookingUrl(map: FullTrainAvailabilityMap, passengerCount: Int = 1): String? {
            val first = map.segments.firstOrNull() ?: return null
            val last = map.segments.lastOrNull() ?: return null
            if (first.fromEva.isBlank() || last.toEva.isBlank()) return null
            val depT = first.departureTime.takeIf { it.isNotBlank() } ?: "08:00"
            val segDate = first.segmentDate.ifBlank { map.travelDate }.takeIf { it.isNotBlank() } ?: return null
            return GrmParser.buildEicSearchUrl(
                fromEva = first.fromEva,
                toEva = last.toEva,
                dateStr = segDate,
                departureTime = depT,
                directOnly = true,
                passengerCount = passengerCount
            )
        }

        private fun buildFilteredEmptyMessage(
            map: FullTrainAvailabilityMap,
            ticketClass: Int,
            seatFilters: SeatFilterPrefs,
            excludedCarriages: Set<Int> = emptySet(),
            excludedSeats: Set<String> = emptySet()
        ): String {
            val isEip = Regex("^EIP\\b", RegexOption.IGNORE_CASE).containsMatchIn(map.trainNumber.trim())
            val anyRawSeats = map.segments.any { seg -> seg.carriages.values.any { it.isNotEmpty() } }
            val anyNonExcludedSeats = map.segments.any { seg ->
                seg.carriages.any { (wNo, seats) ->
                    val wInt = wNo.toIntOrNull()
                    wInt !in excludedCarriages && seats.any { sNo -> "${wNo}_$sNo" !in excludedSeats }
                }
            }
            val anyAllowedSeats = map.segments.any { seg ->
                seg.carriages.any { (wNo, seats) ->
                    val wInt = wNo.toIntOrNull()
                    wInt !in excludedCarriages && seats.any { sNo ->
                        "${wNo}_$sNo" !in excludedSeats &&
                            GrmParser.isSeatAllowed(seg.seatTags["${wNo}_$sNo"].orEmpty(), seatFilters)
                    }
                }
            }
            val specialNames = GrmParser.collectFilteredSpecialLabels(map, seatFilters)
            val specialSuffix = if (specialNames.isNotEmpty()) " (${specialNames.joinToString(", ")})" else ""
            val altClassSuffix = if (ticketClass == 2 && map.alternateClassAvailable) {
                " Dostępne są bilety w Klasie 1."
            } else ""
            return when {
                anyRawSeats && !anyNonExcludedSeats && (excludedCarriages.isNotEmpty() || excludedSeats.isNotEmpty()) ->
                    "Wszystkie wolne miejsca zostały wykluczone ręcznie — usuń wykluczenie wagonu lub fotela, aby przywrócić plan.$altClassSuffix"
                anyNonExcludedSeats && !anyAllowedSeats ->
                    "Wolne miejsca w Klasie $ticketClass są dostępne tylko w wyłączonych kategoriach specjalnych$specialSuffix — włącz odpowiedni filtr powyżej.$altClassSuffix"
                isEip ->
                    "Pociąg EIP (Pendolino) w Klasie $ticketClass wymaga obowiązkowej rezerwacji miejsca i nie sprzedaje biletów bez gwarancji miejsca.$altClassSuffix Sprawdź inną klasę, filtry lub inny pociąg."
                anyRawSeats ->
                    "Brak opłacalnych wariantów siedzących spełniających wybrane filtry w Klasie $ticketClass.$altClassSuffix"
                ticketClass == 2 && map.alternateClassAvailable ->
                    "Brak wolnych biletów w Klasie 2 — dostępne są wyłącznie bilety w Klasie 1."
                else -> "Brak wolnych miejsc siedzących w Klasie $ticketClass dla pociągu ${map.trainNumber}."
            }
        }

        private fun computeStrategiesForMap(
            map: FullTrainAvailabilityMap,
            profile: OptimizationProfile,
            seatFilters: SeatFilterPrefs = currentSeatFilters,
            passengerCount: Int = currentPassengerCount,
            groupMode: GroupMode = currentGroupMode,
            excludedCarriages: Set<Int> = currentExcludedCarriages,
            excludedSeats: Set<String> = currentExcludedSeats,
            topK: Int = 3
        ): List<OptimizationStrategy> {
            val matrix = SeatOptimizer.availabilityMapToMatrix(map)
            if (matrix.availabilityMatrix.isEmpty()) return emptyList()
            val evas = HashMap<String, String>()
            val depTimes = ArrayList<String>(map.segments.size)
            val arrTimes = ArrayList<String>(map.segments.size)
            val segDates = ArrayList<String>(map.segments.size)
            val segPrices = ArrayList<Double?>(map.segments.size)
            for (seg in map.segments) {
                if (seg.fromEva.isNotBlank()) evas[seg.fromStation] = seg.fromEva
                if (seg.toEva.isNotBlank()) evas[seg.toStation] = seg.toEva
                depTimes.add(seg.departureTime)
                arrTimes.add(seg.arrivalTime)
                segDates.add(seg.segmentDate.ifBlank { map.travelDate })
                segPrices.add(seg.pricePln)
            }
            return SeatOptimizer.solveGroupStrategies(
                availabilityMatrix = matrix.availabilityMatrix,
                seatsMeta = matrix.seatsMeta,
                stationNames = matrix.stationNames,
                segmentDurations = matrix.segmentDurations,
                config = OptimizerConfig(
                    profile = profile,
                    seatFilters = seatFilters,
                    warsCarriageNo = map.warsCarriageNo,
                    disconnectedCarriages = map.disconnectedCarriages,
                    excludedCarriages = excludedCarriages,
                    excludedSeats = excludedSeats
                ),
                topK = topK,
                stationEvas = evas,
                departureTimes = depTimes,
                segmentDates = segDates,
                defaultTravelDate = map.travelDate,
                segmentStandingStatuses = map.segments.map { it.standingStatus },
                wagonLayouts = map.wagonLayouts,
                carriageOrder = map.carriageOrder,
                passengerCount = passengerCount,
                groupMode = groupMode,
                arrivalTimes = arrTimes,
                segmentPrices = segPrices
            )
        }

        internal fun computeDistinctProfilesForMap(
            map: FullTrainAvailabilityMap,
            seatFilters: SeatFilterPrefs = currentSeatFilters,
            passengerCount: Int = currentPassengerCount,
            groupMode: GroupMode = currentGroupMode,
            excludedCarriages: Set<Int> = currentExcludedCarriages,
            excludedSeats: Set<String> = currentExcludedSeats,
            activeProfile: OptimizationProfile? = null,
            activeStrategies: List<OptimizationStrategy> = emptyList()
        ): List<OptimizationProfile> {
            if (map.noSeatmapMode || map.segments.isEmpty()) return emptyList()
            val candidates = if (map.fastPathUsed) {
                listOf(OptimizationProfile.BALANCED, OptimizationProfile.MAX_PRIVACY)
            } else {
                OptimizationProfile.entries
            }
            val seen = HashSet<String>()
            val kept = ArrayList<OptimizationProfile>(candidates.size)
            for (prof in candidates) {
                val top = if (prof == activeProfile && activeStrategies.isNotEmpty()) {
                    activeStrategies.first()
                } else {
                    computeStrategiesForMap(
                        map = map,
                        profile = prof,
                        seatFilters = seatFilters,
                        passengerCount = passengerCount,
                        groupMode = groupMode,
                        excludedCarriages = excludedCarriages,
                        excludedSeats = excludedSeats,
                        topK = 1
                    ).firstOrNull() ?: continue
                }
                val sig = top.steps.joinToString("|") { st ->
                    "${st.seatUid}:${st.fromStationIdx}-${st.toStationIdx}:${st.isStanding}:${st.groupSeatUids.joinToString(",")}"
                }
                if (sig.isNotEmpty() && seen.add(sig)) {
                    kept.add(prof)
                }
            }
            return if (kept.size <= 1) emptyList() else kept
        }
        internal fun isAnotherScanStillActive(activeJob: Job?, finishingJob: Job? = null): Boolean =
            activeJob != null && activeJob !== finishingJob && activeJob.isActive
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        TripAssistant.ensureChannels(this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTimeout(startId: Int, fgsType: Int) {
        userCancelled.set(false)
        scanJob?.cancel()
        tripTickerJob?.cancel()
        val cur = _state.value
        if (cur.isRunning) {
            val timeoutMsg = "Przekroczono limit czasu pracy usługi w tle (Android 15+)."
            _state.value = cur.copy(
                isRunning = false,
                isRetryingFailedSegments = false,
                error = timeoutMsg,
                statusMessage = timeoutMsg,
                debugWebView = null
            )
        }
        TripAssistant.clearInternal()
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(TripAssistant.NOTIFICATION_ID_TRIP)
        } catch (_: Exception) {
        }
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf(startId)
    }

    private fun startForegroundCompat(notificationId: Int, notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(notificationId, notification)
        }
    }

    private fun stopServiceIfIdle(finishingScanJob: Job? = null) {
        if (isAnotherScanStillActive(scanJob, finishingScanJob)) return
        if (finishingScanJob != null && scanJob === finishingScanJob) {
            scanJob = null
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (TripAssistant.isActive()) {
            val notif = TripAssistant.buildOngoingNotification(this, TripAssistant.state.value)
            startForegroundCompat(TripAssistant.NOTIFICATION_ID_TRIP, notif)
            nm.cancel(NOTIFICATION_ID)
        } else {
            nm.cancel(NOTIFICATION_ID)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun startTripTicker() {
        tripTickerJob?.cancel()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val initialEval = TripAssistant.refreshTickInternal()
        if (initialEval == null || initialEval.tripCompleted) {
            TripAssistant.clearInternal()
            nm.cancel(TripAssistant.NOTIFICATION_ID_TRIP)
            stopServiceIfIdle()
            return
        }
        val initialNotif = TripAssistant.buildOngoingNotification(this, initialEval.state)
        if (scanJob?.isActive == true) {
            nm.notify(TripAssistant.NOTIFICATION_ID_TRIP, initialNotif)
        } else {
            startForegroundCompat(TripAssistant.NOTIFICATION_ID_TRIP, initialNotif)
        }
        if (initialEval.newlyTriggeredAlert) {
            TripAssistant.postSwapAlertNotification(this, initialEval.state)
        }

        tripTickerJob = serviceScope.launch {
            while (isActive && TripAssistant.isActive()) {
                delay(30_000L)
                val eval = TripAssistant.refreshTickInternal()
                if (eval == null || eval.tripCompleted) {
                    TripAssistant.clearInternal()
                    nm.cancel(TripAssistant.NOTIFICATION_ID_TRIP)
                    withContext(NonCancellable + Dispatchers.Main.immediate) {
                        stopServiceIfIdle()
                    }
                    break
                }
                val notif = TripAssistant.buildOngoingNotification(this@ScanForegroundService, eval.state)
                nm.notify(TripAssistant.NOTIFICATION_ID_TRIP, notif)
                if (eval.newlyTriggeredAlert) {
                    TripAssistant.postSwapAlertNotification(this@ScanForegroundService, eval.state)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                userCancelled.set(true)
                val cancelledJob = scanJob
                scanJob = null
                cancelledJob?.cancel()
                _state.value = _state.value.copy(
                    isRunning = false,
                    isRetryingFailedSegments = false,
                    statusMessage = "Skanowanie anulowane przez użytkownika.",
                    debugWebView = null
                )
                stopServiceIfIdle()
            }
            ACTION_TRIP_START -> {
                startTripTicker()
            }
            ACTION_TRIP_SHIFT_DELAY -> {
                val delta = intent.getIntExtra(EXTRA_DELAY_DELTA_MIN, 0)
                if (delta != 0) {
                    TripAssistant.applyDelayDeltaInternal(delta)
                }
                startTripTicker()
            }
            ACTION_TRIP_SET_DELAY -> {
                if (intent.hasExtra(EXTRA_DELAY_TOTAL_MIN)) {
                    val total = intent.getIntExtra(EXTRA_DELAY_TOTAL_MIN, 0)
                    TripAssistant.applyDelayAbsoluteInternal(total)
                }
                startTripTicker()
            }
            ACTION_TRIP_STOP -> {
                tripTickerJob?.cancel()
                TripAssistant.clearInternal()
                try {
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.cancel(TripAssistant.NOTIFICATION_ID_TRIP)
                    nm.cancel(TripAssistant.NOTIFICATION_ID_TRIP_ALERT)
                } catch (_: Exception) {
                }
                stopServiceIfIdle()
            }
            ACTION_RETRY_FAILED -> {
                userCancelled.set(false)
                val cur = _state.value
                val map = cur.availabilityMap
                if (map == null || map.segments.none { it.status == "SCRAPE_ERROR" }) {
                    stopServiceIfIdle()
                    return START_NOT_STICKY
                }
                val notif = buildNotification(cur.trainNumber, 5, "Ponawianie błędnych odcinków...")
                startForegroundCompat(NOTIFICATION_ID, notif)
                if (TripAssistant.isActive()) {
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.notify(
                        TripAssistant.NOTIFICATION_ID_TRIP,
                        TripAssistant.buildOngoingNotification(this, TripAssistant.state.value)
                    )
                }
                runRetryFailedSegments(cur, map)
            }
            ACTION_START -> {
                userCancelled.set(false)
                val fromSt = intent.getStringExtra(EXTRA_FROM) ?: return START_NOT_STICKY
                val toSt = intent.getStringExtra(EXTRA_TO) ?: return START_NOT_STICKY
                val date = intent.getStringExtra(EXTRA_DATE) ?: return START_NOT_STICKY
                val train = intent.getStringExtra(EXTRA_TRAIN) ?: return START_NOT_STICKY
                val depTime = intent.getStringExtra(EXTRA_DEP_TIME) ?: "12:00"
                val ticketClass = intent.getIntExtra(EXTRA_CLASS, 2)
                val profile = SeatOptimizer.parseProfile(intent.getStringExtra(EXTRA_PROFILE))
                val forceFull = intent.getBooleanExtra(EXTRA_FORCE_FULL, false)
                val seatFilters = SeatFilterPrefs(
                    allowBike = intent.getBooleanExtra(EXTRA_ALLOW_BIKE, false),
                    allowPregnant = intent.getBooleanExtra(EXTRA_ALLOW_PREGNANT, false),
                    allowChild = intent.getBooleanExtra(EXTRA_ALLOW_CHILD, false),
                    allowElderly = intent.getBooleanExtra(EXTRA_ALLOW_ELDERLY, false),
                    allowPrmAssist = intent.getBooleanExtra(EXTRA_ALLOW_PRM_ASSIST, false),
                    allowWheelchair = intent.getBooleanExtra(EXTRA_ALLOW_WHEELCHAIR, false)
                )
                currentProfile = profile
                currentSeatFilters = seatFilters

                val notif = buildNotification(train, 0, "Uruchamianie skanera...")
                startForegroundCompat(NOTIFICATION_ID, notif)
                if (TripAssistant.isActive()) {
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.notify(
                        TripAssistant.NOTIFICATION_ID_TRIP,
                        TripAssistant.buildOngoingNotification(this, TripAssistant.state.value)
                    )
                }

                runScan(fromSt, toSt, date, train, depTime, ticketClass, profile, forceFull, seatFilters)
            }
        }
        return START_NOT_STICKY
    }

    private fun finalizeScanMap(
        nm: NotificationManager,
        map: FullTrainAvailabilityMap,
        fromStation: String,
        toStation: String,
        travelDate: String,
        trainNumber: String,
        ticketClass: Int,
        profile: OptimizationProfile,
        seatFilters: SeatFilterPrefs
    ) {
        val fullUrl = buildFullRouteBookingUrl(map, currentPassengerCount)
        val isEipTrain = Regex("^EIP\\b", RegexOption.IGNORE_CASE).containsMatchIn(trainNumber.trim())
        val scrapeErrorSegs = map.segments.filter { it.status == "SCRAPE_ERROR" }
        val allSegmentsFailed = map.segments.isNotEmpty() && scrapeErrorSegs.size == map.segments.size
        val partialWarns = collectPartialWagonWarnings(map)
        val matrix = SeatOptimizer.availabilityMapToMatrix(map)

        if (matrix.availabilityMatrix.isEmpty()) {
            val statusText = if (allSegmentsFailed) {
                val sampleReason = scrapeErrorSegs
                    .mapNotNull { it.errorReason?.trim()?.removePrefix("SCRAPE_ERROR:")?.trim() }
                    .firstOrNull { it.isNotBlank() }
                    ?: "Nie udało się odczytać schematu miejsc z systemu e-IC."
                "Błąd pobierania schematu (${scrapeErrorSegs.size}/${map.segments.size} odcinków): $sampleReason"
            } else if (isEipTrain) {
                val altNote = if (ticketClass == 2 && map.alternateClassAvailable) " Dostępne są bilety w Klasie 1." else ""
                "Pociąg EIP (Pendolino) w Klasie $ticketClass wymaga obowiązkowej rezerwacji miejsca i nie sprzedaje biletów bez gwarancji miejsca.$altNote Sprawdź inną klasę lub inny pociąg."
            } else if (ticketClass == 2 && map.alternateClassAvailable) {
                "Brak wolnych biletów w Klasie 2 dla pociągu $trainNumber — dostępne są wyłącznie bilety w Klasie 1."
            } else if (scrapeErrorSegs.isNotEmpty()) {
                val sampleReason = scrapeErrorSegs
                    .mapNotNull { it.errorReason?.trim()?.removePrefix("SCRAPE_ERROR:")?.trim() }
                    .firstOrNull { it.isNotBlank() }
                    ?: "Część odcinków nie została odczytana."
                "Brak wolnych miejsc na odczytanych odcinkach (błąd odczytu ${scrapeErrorSegs.size}/${map.segments.size}: $sampleReason)."
            } else {
                "Brak wolnych miejsc w Klasie $ticketClass dla pociągu $trainNumber."
            }
            // Keep availabilityMap ALWAYS so Grid and "Ponów tylko błędne odcinki" work!
            // Set error != null ONLY on 100% network/scrape failure; valid zero-variant sets error = null (unlocks empty_fallback!).
            _state.value = _state.value.copy(
                isRunning = false,
                isRetryingFailedSegments = false,
                progress = 100,
                statusMessage = statusText,
                availabilityMap = map,
                strategies = emptyList(),
                fastPathUsed = map.fastPathUsed,
                noSeatmapMode = map.noSeatmapMode,
                fullRouteStandingStatus = map.fullRouteStandingStatus,
                alternateClassAvailable = map.alternateClassAvailable,
                bikeSuggestion = SeatOptimizer.computeBikeSuggestion(
                    map = map,
                    profile = profile,
                    seatFilters = seatFilters,
                    currentStrategies = emptyList(),
                    passengerCount = currentPassengerCount,
                    groupMode = currentGroupMode,
                    excludedCarriages = currentExcludedCarriages,
                    excludedSeats = currentExcludedSeats
                ),
                fullRouteBookingUrl = fullUrl,
                distinctProfiles = emptyList(),
                excludedCarriages = currentExcludedCarriages,
                excludedSeats = currentExcludedSeats,
                unavailableCarriages = map.unavailableCarriages,
                warsCarriageNo = map.warsCarriageNo,
                failedSegmentCount = scrapeErrorSegs.size,
                partialWagonWarnings = partialWarns,
                error = if (allSegmentsFailed) statusText else null,
                debugWebView = null
            )
            notifyScanCompleted(nm, trainNumber, statusText)
            return
        }

        val strategies = computeStrategiesForMap(
            map = map,
            profile = profile,
            seatFilters = seatFilters,
            passengerCount = currentPassengerCount,
            groupMode = currentGroupMode,
            excludedCarriages = currentExcludedCarriages,
            excludedSeats = currentExcludedSeats
        )
        if (strategies.isEmpty()) {
            val details = buildFilteredEmptyMessage(
                map = map,
                ticketClass = ticketClass,
                seatFilters = seatFilters,
                excludedCarriages = currentExcludedCarriages,
                excludedSeats = currentExcludedSeats
            )
            _state.value = _state.value.copy(
                isRunning = false,
                isRetryingFailedSegments = false,
                progress = 100,
                statusMessage = details,
                availabilityMap = map,
                strategies = emptyList(),
                fastPathUsed = map.fastPathUsed,
                noSeatmapMode = map.noSeatmapMode,
                fullRouteStandingStatus = map.fullRouteStandingStatus,
                alternateClassAvailable = map.alternateClassAvailable,
                bikeSuggestion = SeatOptimizer.computeBikeSuggestion(
                    map = map,
                    profile = profile,
                    seatFilters = seatFilters,
                    currentStrategies = emptyList(),
                    passengerCount = currentPassengerCount,
                    groupMode = currentGroupMode,
                    excludedCarriages = currentExcludedCarriages,
                    excludedSeats = currentExcludedSeats
                ),
                fullRouteBookingUrl = fullUrl,
                distinctProfiles = emptyList(),
                excludedCarriages = currentExcludedCarriages,
                excludedSeats = currentExcludedSeats,
                unavailableCarriages = map.unavailableCarriages,
                warsCarriageNo = map.warsCarriageNo,
                failedSegmentCount = scrapeErrorSegs.size,
                partialWagonWarnings = partialWarns,
                error = null,
                debugWebView = null
            )
            notifyScanCompleted(nm, trainNumber, details)
            return
        }

        ScanHistoryStore.saveScan(
            context = applicationContext,
            fromStation = fromStation,
            toStation = toStation,
            travelDate = travelDate,
            trainNumber = trainNumber,
            ticketClass = ticketClass,
            map = map,
            strategies = strategies,
            passengerCount = currentPassengerCount,
            groupMode = currentGroupMode.name
        )

        val distinctProfiles = computeDistinctProfilesForMap(
            map = map,
            seatFilters = seatFilters,
            passengerCount = currentPassengerCount,
            groupMode = currentGroupMode,
            excludedCarriages = currentExcludedCarriages,
            excludedSeats = currentExcludedSeats,
            activeProfile = profile,
            activeStrategies = strategies
        )

        _state.value = _state.value.copy(
            isRunning = false,
            isRetryingFailedSegments = false,
            progress = 100,
            statusMessage = "Zakończono pomyślnie!",
            availabilityMap = map,
            strategies = strategies,
            fastPathUsed = map.fastPathUsed,
            noSeatmapMode = map.noSeatmapMode,
            fullRouteStandingStatus = map.fullRouteStandingStatus,
            alternateClassAvailable = map.alternateClassAvailable,
            bikeSuggestion = SeatOptimizer.computeBikeSuggestion(
                map = map,
                profile = profile,
                seatFilters = seatFilters,
                currentStrategies = strategies,
                passengerCount = currentPassengerCount,
                groupMode = currentGroupMode,
                excludedCarriages = currentExcludedCarriages,
                excludedSeats = currentExcludedSeats
            ),
            fullRouteBookingUrl = fullUrl,
            distinctProfiles = distinctProfiles,
            excludedCarriages = currentExcludedCarriages,
            excludedSeats = currentExcludedSeats,
            unavailableCarriages = map.unavailableCarriages,
            warsCarriageNo = map.warsCarriageNo,
            failedSegmentCount = scrapeErrorSegs.size,
            partialWagonWarnings = partialWarns,
            error = null,
            debugWebView = null
        )
        notifyScanCompleted(
            nm,
            trainNumber,
            "Znaleziono: ${strategies.first().title} ($fromStation -> $toStation)"
        )
    }

    private fun runRetryFailedSegments(
        prevState: ScanProgressState,
        existingMap: FullTrainAvailabilityMap
    ) {
        scanJob?.cancel()
        val failedCount = existingMap.segments.count { it.status == "SCRAPE_ERROR" }
        _state.value = prevState.copy(
            isRunning = true,
            isRetryingFailedSegments = true,
            progress = 5,
            error = null,
            statusMessage = "Ponawiam $failedCount błędnych odcinków...",
            logs = (prevState.logs + "Ponawianie $failedCount błędnych odcinków (${prevState.trainNumber})").takeLast(40)
        )

        scanJob = serviceScope.launch {
            val myJob = coroutineContext[Job]
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            val wakeLock = try {
                pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SiadaICie:RetryWakeLock")?.apply {
                    acquire(6 * 60 * 1000L)
                }
            } catch (_: Exception) {
                null
            }
            val repo = StationsRepository(applicationContext)
            val scheduleClient = ScheduleClient(repo)
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            val scanner = EbiletWebViewScanner(
                context = applicationContext,
                scheduleClient = scheduleClient,
                onProgress = { pct, msg ->
                    if (!isActive || userCancelled.get() || scanJob !== myJob) return@EbiletWebViewScanner
                    val cur = _state.value
                    val nextPct = maxOf(cur.progress, pct)
                    val updatedLogs = (cur.logs + "[$nextPct%] $msg").takeLast(40)
                    _state.value = cur.copy(progress = nextPct, statusMessage = msg, logs = updatedLogs)
                    nm.notify(NOTIFICATION_ID, buildNotification(prevState.trainNumber, nextPct, msg))
                },
                onAttachDebugWebView = { wv ->
                    if (scanJob === myJob) {
                        _state.value = _state.value.copy(debugWebView = wv)
                    }
                }
            )

            try {
                val mergedMap = scanner.retryFailedSegments(
                    existingMap = existingMap,
                    ticketClass = prevState.ticketClass,
                    passengerCount = currentPassengerCount
                )
                if (scanJob !== myJob) return@launch
                finalizeScanMap(
                    nm = nm,
                    map = mergedMap,
                    fromStation = prevState.fromStation,
                    toStation = prevState.toStation,
                    travelDate = prevState.travelDate,
                    trainNumber = prevState.trainNumber,
                    ticketClass = prevState.ticketClass,
                    profile = currentProfile,
                    seatFilters = currentSeatFilters
                )
            } catch (_: CancellationException) {
                if (scanJob !== myJob) return@launch
                _state.value = _state.value.copy(
                    isRunning = false,
                    isRetryingFailedSegments = false,
                    statusMessage = if (userCancelled.get()) "Ponawianie anulowane." else "Ponawianie przerwane w tle.",
                    debugWebView = null
                )
            } catch (e: Exception) {
                if (scanJob !== myJob) return@launch
                val errMsg = e.message ?: "Błąd podczas ponawiania błędnych odcinków."
                _state.value = _state.value.copy(
                    isRunning = false,
                    isRetryingFailedSegments = false,
                    statusMessage = errMsg,
                    debugWebView = null
                )
            } finally {
                try {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                } catch (_: Exception) {
                }
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    stopServiceIfIdle(finishingScanJob = myJob)
                }
            }
        }
    }

    private fun runScan(
        fromStation: String,
        toStation: String,
        travelDate: String,
        trainNumber: String,
        depTime: String,
        ticketClass: Int,
        profile: OptimizationProfile,
        forceFull: Boolean,
        seatFilters: SeatFilterPrefs
    ) {
        scanJob?.cancel()
        _state.value = ScanProgressState(
            isRunning = true,
            progress = 2,
            statusMessage = "Przygotowywanie skanera...",
            logs = listOf("Start skanowania $trainNumber ($fromStation -> $toStation)"),
            ticketClass = ticketClass,
            trainNumber = trainNumber,
            fromStation = fromStation,
            toStation = toStation,
            travelDate = travelDate
        )

        scanJob = serviceScope.launch {
            val myJob = coroutineContext[Job]
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            val wakeLock = try {
                pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SiadaICie:ScanWakeLock")?.apply {
                    acquire(10 * 60 * 1000L)
                }
            } catch (_: Exception) {
                null
            }
            val repo = StationsRepository(applicationContext)
            val scheduleClient = ScheduleClient(repo)
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            try {
                nm.cancel(NOTIFICATION_ID_DONE)
            } catch (_: Exception) {
            }

            val scanner = EbiletWebViewScanner(
                context = applicationContext,
                scheduleClient = scheduleClient,
                onProgress = { pct, msg ->
                    if (!isActive || userCancelled.get() || scanJob !== myJob) return@EbiletWebViewScanner
                    val cur = _state.value
                    val nextPct = maxOf(cur.progress, pct)
                    val updatedLogs = (cur.logs + "[$nextPct%] $msg").takeLast(40)
                    _state.value = cur.copy(progress = nextPct, statusMessage = msg, logs = updatedLogs)
                    nm.notify(NOTIFICATION_ID, buildNotification(trainNumber, nextPct, msg))
                },
                onAttachDebugWebView = { wv ->
                    if (scanJob === myJob) {
                        _state.value = _state.value.copy(debugWebView = wv)
                    }
                }
            )

            try {
                val map = scanner.scanFullTrain(
                    fromStation = fromStation,
                    toStation = toStation,
                    travelDate = travelDate,
                    trainNumber = trainNumber,
                    departureTime = depTime,
                    ticketClass = ticketClass,
                    fastPath = !forceFull,
                    seatFilters = seatFilters,
                    passengerCount = currentPassengerCount
                )
                if (scanJob !== myJob) return@launch

                finalizeScanMap(
                    nm = nm,
                    map = map,
                    fromStation = fromStation,
                    toStation = toStation,
                    travelDate = travelDate,
                    trainNumber = trainNumber,
                    ticketClass = ticketClass,
                    profile = profile,
                    seatFilters = seatFilters
                )
            } catch (_: CancellationException) {
                if (scanJob !== myJob) return@launch
                if (userCancelled.get()) {
                    _state.value = _state.value.copy(
                        isRunning = false,
                        statusMessage = "Skanowanie anulowane przez użytkownika.",
                        debugWebView = null
                    )
                } else {
                    val errMsg = "Skanowanie zostało przerwane w tle."
                    _state.value = _state.value.copy(
                        isRunning = false,
                        error = errMsg,
                        statusMessage = errMsg,
                        debugWebView = null
                    )
                    notifyScanCompleted(nm, trainNumber, errMsg)
                }
            } catch (e: Exception) {
                if (scanJob !== myJob) return@launch
                val errMsg = e.message ?: "Błąd podczas skanowania."
                _state.value = _state.value.copy(
                    isRunning = false,
                    error = errMsg,
                    debugWebView = null
                )
                notifyScanCompleted(nm, trainNumber, errMsg)
            } finally {
                try {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                } catch (_: Exception) {
                }
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    stopServiceIfIdle(finishingScanJob = myJob)
                }
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            try {
                nm.deleteNotificationChannel("siadaicie_scan_done_channel")
            } catch (_: Exception) {
            }
            val progressChannel = NotificationChannel(
                CHANNEL_ID,
                "Skanowanie pociągów",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Postęp wyszukiwania wolnych miejsc PKP"
            }
            val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val audioAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val doneChannel = NotificationChannel(
                CHANNEL_ID_DONE,
                "Powiadomienia o wynikach skanowania",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Wyskakujące powiadomienia push po zakończeniu wyszukiwania w tle"
                enableVibration(true)
                vibrationPattern = longArrayOf(0L, 220L, 120L, 220L)
                setSound(soundUri, audioAttrs)
            }
            nm.createNotificationChannel(progressChannel)
            nm.createNotificationChannel(doneChannel)
        }
    }

    private fun buildNotification(trainNumber: String, progress: Int, text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_RESULT, true)
        }
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancelIntent = Intent(this, ScanForegroundService::class.java).apply {
            action = ACTION_CANCEL
        }
        val cancelPending = PendingIntent.getService(
            this, 1, cancelIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("SiadaICie: skanowanie $trainNumber ($progress%)")
            .setContentText(text)
            .setProgress(100, progress, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Anuluj", cancelPending)
            .build()
    }

    private fun notifyScanCompleted(nm: NotificationManager, trainNumber: String, summary: String) {
        if (appInForeground.get()) return
        try {
            val openIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_OPEN_RESULT, true)
            }
            val openPending = PendingIntent.getActivity(
                this, 2, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val notification = NotificationCompat.Builder(this, CHANNEL_ID_DONE)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Zakończono skanowanie ($trainNumber)")
                .setContentText(summary)
                .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setSound(soundUri)
                .setVibrate(longArrayOf(0L, 220L, 120L, 220L))
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setAutoCancel(true)
                .setContentIntent(openPending)
                .build()
            nm.notify(NOTIFICATION_ID_DONE, notification)
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }
}
