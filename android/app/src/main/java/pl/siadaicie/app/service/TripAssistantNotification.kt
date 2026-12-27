package pl.siadaicie.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import pl.siadaicie.app.MainActivity
import pl.siadaicie.app.domain.RouteHelpers
import pl.siadaicie.app.optimizer.GroupMode
import pl.siadaicie.app.optimizer.OptimizationStrategy
import pl.siadaicie.app.optimizer.PathStep
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class TripAssistantState(
    val isActive: Boolean = false,
    val trainNumber: String = "",
    val travelDate: String = "",
    val delayMinutes: Int = 0,
    val currentStepIndex: Int = 0,
    val currentStepLabel: String = "",
    val nextSwapStation: String? = null,
    val nextSwapTime: String? = null,
    val minutesToNextSwap: Int? = null,
    val nextSeatLabel: String? = null,
    val walkDirectionText: String? = null,
    val crossesWars: Boolean = false,
    val summaryLine: String = "",
    val detailText: String = "",
    val isAlertTriggered: Boolean = false
)

internal data class TripSession(
    val trainNumber: String,
    val travelDate: String,
    val steps: List<PathStep>,
    val carriageOrder: List<Int>,
    val warsCarriageNo: Int?,
    @Volatile var delayMinutes: Int = 0,
    val alertedSwapIndices: MutableSet<Int> = Collections.newSetFromMap(ConcurrentHashMap())
)

internal data class TripEvaluation(
    val state: TripAssistantState,
    val newlyTriggeredAlert: Boolean,
    val tripCompleted: Boolean
)

internal object TripAssistantCalculator {
    val WARSAW_ZONE: ZoneId = ZoneId.of("Europe/Warsaw")
    private val HH_MM_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
    const val ALERT_WINDOW_MIN = 5

    private fun formatCountdownPl(mins: Int): String {
        if (mins <= 0) return "0 min"
        if (mins < 60) return "$mins min"
        if (mins < 1440) {
            val h = mins / 60
            val m = mins % 60
            return if (m == 0) "$h h" else "$h h $m min"
        }
        val d = mins / 1440
        val h = (mins % 1440) / 60
        val dayWord = if (d == 1) "dzień" else "dni"
        return if (h == 0) "$d $dayWord" else "$d $dayWord $h h"
    }

    private fun formatWagonsPl(count: Int): String = when {
        count <= 0 -> "0 wagonów"
        count == 1 -> "1 wagon"
        count % 10 in 2..4 && count % 100 !in 12..14 -> "$count wagony"
        else -> "$count wagonów"
    }

    internal fun distinctCarriagesOf(step: PathStep): List<Int> {
        if (step.isStanding) return emptyList()
        val fromUids = step.groupSeatUids
            .mapNotNull { uid -> uid.substringBefore('_', "").toIntOrNull()?.takeIf { it > 0 } }
            .distinct()
        if (fromUids.isNotEmpty()) return fromUids
        val fromLabel = Regex("""\bW(\d+)\b""")
            .findAll(step.seatNo)
            .mapNotNull { it.groupValues[1].toIntOrNull()?.takeIf { c -> c > 0 } }
            .distinct()
            .toList()
        if (fromLabel.size > 1) return fromLabel
        return if (step.carriageNo > 0) listOf(step.carriageNo) else emptyList()
    }

    private fun isMultiCarriageStep(step: PathStep): Boolean {
        if (step.isStanding) return false
        if (distinctCarriagesOf(step).size > 1) return true
        return step.seatNo.startsWith("W") && (step.groupSeats.isNotEmpty() || step.groupSeatUids.size >= 2 || step.seatNo.contains(" m."))
    }

    fun formatStepSeatLabel(step: PathStep): String {
        if (step.isStanding) return "Korytarz"
        if (step.seatNo.startsWith("AUTO")) return "Miejsce przydzielone przez e-IC"
        if (isMultiCarriageStep(step)) return step.seatNo
        return if (step.carriageNo > 0) "Wag. ${step.carriageNo}, m. ${step.seatNo}" else "m. ${step.seatNo}"
    }

    internal fun pairCrossesWars(
        cFrom: Int,
        cTo: Int,
        carriageOrder: List<Int>,
        warsCarriageNo: Int?
    ): Boolean {
        if (warsCarriageNo == null || cFrom == cTo) return false
        val idxFrom = carriageOrder.indexOf(cFrom)
        val idxTo = carriageOrder.indexOf(cTo)
        val idxWars = carriageOrder.indexOf(warsCarriageNo)
        return if (carriageOrder.isNotEmpty() && idxFrom >= 0 && idxTo >= 0 && idxWars >= 0) {
            min(idxFrom, idxTo) < idxWars && idxWars < max(idxFrom, idxTo)
        } else {
            min(cFrom, cTo) < warsCarriageNo && warsCarriageNo < max(cFrom, cTo)
        }
    }

    fun computeWalkGuidance(
        fromStep: PathStep,
        toStep: PathStep,
        carriageOrder: List<Int>,
        warsCarriageNo: Int?
    ): Pair<String, Boolean> {
        if (toStep.isStanding) {
            return "Przejście na korytarz (${toStep.durationMin} min)" to false
        }
        if (fromStep.isStanding) {
            return "Zajmij miejsce: ${formatStepSeatLabel(toStep)}" to false
        }
        val fromCars = distinctCarriagesOf(fromStep)
        val toCars = distinctCarriagesOf(toStep)
        if (fromCars.isEmpty() || toCars.isEmpty()) {
            return "Przesiadka na: ${formatStepSeatLabel(toStep)}" to false
        }
        if (fromCars.size > 1 || toCars.size > 1) {
            val crossesWars = fromCars.any { cf ->
                toCars.any { ct -> pairCrossesWars(cf, ct, carriageOrder, warsCarriageNo) }
            }
            val warsNote = if (crossesWars && warsCarriageNo != null) {
                " — uwaga: przejście przez WARS (wag. $warsCarriageNo)"
            } else ""
            val fromLbl = formatStepSeatLabel(fromStep)
            val toLbl = formatStepSeatLabel(toStep)
            return "Przesiadka grupy: $fromLbl -> $toLbl$warsNote" to crossesWars
        }
        val cFrom = fromCars[0]
        val cTo = toCars[0]
        if (cFrom == cTo) {
            return "Ten sam wagon ($cTo), m. ${fromStep.seatNo} -> m. ${toStep.seatNo}" to false
        }

        val idxFrom = carriageOrder.indexOf(cFrom)
        val idxTo = carriageOrder.indexOf(cTo)
        val useOrder = carriageOrder.isNotEmpty() && idxFrom >= 0 && idxTo >= 0
        val delta = if (useOrder) abs(idxTo - idxFrom) else abs(cTo - cFrom)
        val crossesWars = pairCrossesWars(cFrom, cTo, carriageOrder, warsCarriageNo)

        val dirText = if (useOrder) {
            if (idxTo < idxFrom) {
                "${formatWagonsPl(delta)} w stronę początku składu"
            } else {
                "${formatWagonsPl(delta)} w stronę końca składu"
            }
        } else {
            "${formatWagonsPl(delta)} (Wag. $cFrom -> Wag. $cTo)"
        }
        val warsNote = if (crossesWars && warsCarriageNo != null) {
            " — uwaga: przejście przez WARS (wag. $warsCarriageNo)"
        } else ""
        return "$dirText$warsNote" to crossesWars
    }

    private fun parseBaseDate(travelDate: String, fallback: LocalDate): LocalDate {
        return try {
            LocalDate.parse(travelDate.trim(), DateTimeFormatter.ISO_LOCAL_DATE)
        } catch (_: Exception) {
            fallback
        }
    }

    private fun parseLocalTime(hhMm: String?): LocalTime? {
        val norm = RouteHelpers.normalizeHhMm(hhMm.orEmpty()) ?: return null
        return try {
            LocalTime.parse(norm, HH_MM_FMT)
        } catch (_: Exception) {
            null
        }
    }

    fun buildStepIntervals(
        steps: List<PathStep>,
        travelDate: String,
        delayMinutes: Int,
        fallbackNow: ZonedDateTime
    ): List<Pair<ZonedDateTime, ZonedDateTime>> {
        if (steps.isEmpty()) return emptyList()
        val baseDate = parseBaseDate(travelDate, fallbackNow.toLocalDate())
        val intervals = ArrayList<Pair<ZonedDateTime, ZonedDateTime>>(steps.size)
        var dayOffset = 0L
        var prevClockMin: Int? = null
        var prevEndZdt: ZonedDateTime? = null

        for (step in steps) {
            val depTime = parseLocalTime(step.departureTime)
            val startBase = if (depTime != null) {
                val clockMin = depTime.hour * 60 + depTime.minute
                if (prevClockMin != null && clockMin < prevClockMin - 180) {
                    dayOffset++
                }
                prevClockMin = clockMin
                ZonedDateTime.of(baseDate.plusDays(dayOffset), depTime, WARSAW_ZONE)
            } else {
                prevEndZdt ?: fallbackNow
            }

            val durMin = step.durationMin.coerceAtLeast(1).toLong()
            val arrTime = parseLocalTime(step.arrivalTime)
            val endBase = if (arrTime != null) {
                val arrClockMin = arrTime.hour * 60 + arrTime.minute
                val depClockMin = startBase.hour * 60 + startBase.minute
                val endDayOffset = if (arrClockMin < depClockMin - 60) dayOffset + 1 else dayOffset
                val candidate = ZonedDateTime.of(baseDate.plusDays(endDayOffset), arrTime, WARSAW_ZONE)
                if (candidate.isAfter(startBase)) candidate else startBase.plusMinutes(durMin)
            } else {
                startBase.plusMinutes(durMin)
            }
            prevEndZdt = endBase

            val delayLong = delayMinutes.toLong()
            intervals.add(startBase.plusMinutes(delayLong) to endBase.plusMinutes(delayLong))
        }
        return intervals
    }

    fun evaluate(
        session: TripSession,
        now: ZonedDateTime = ZonedDateTime.now(WARSAW_ZONE)
    ): TripEvaluation {
        val steps = session.steps
        if (steps.isEmpty()) {
            return TripEvaluation(
                state = TripAssistantState(isActive = false),
                newlyTriggeredAlert = false,
                tripCompleted = true
            )
        }

        val intervals = buildStepIntervals(steps, session.travelDate, session.delayMinutes, now)
        val lastEnd = intervals.last().second
        val tripCompleted = now.isAfter(lastEnd.plusMinutes(5))

        var curIdx = steps.lastIndex
        for (i in steps.indices) {
            if (!now.isAfter(intervals[i].second)) {
                curIdx = i
                break
            }
        }

        val curStep = steps[curIdx]
        val curInterval = intervals[curIdx]
        val nextStep = steps.getOrNull(curIdx + 1)
        val curSeatLabel = formatStepSeatLabel(curStep)
        val delaySuffix = if (session.delayMinutes > 0) " (+${session.delayMinutes} min)" else ""

        if (nextStep == null) {
            val minsToDest = max(0, Duration.between(now, curInterval.second).toMinutes().toInt())
            val arrClock = curInterval.second.format(HH_MM_FMT)
            val summary = "Teraz: $curSeatLabel · Koniec w ${curStep.toStationName} o $arrClock$delaySuffix"
            val detail = "Pociąg ${session.trainNumber}: siedzisz na ostatnim odcinku do ${curStep.toStationName} " +
                "(przyjazd $arrClock, pozostało ${formatCountdownPl(minsToDest)}).$delaySuffix"
            return TripEvaluation(
                state = TripAssistantState(
                    isActive = !tripCompleted,
                    trainNumber = session.trainNumber,
                    travelDate = session.travelDate,
                    delayMinutes = session.delayMinutes,
                    currentStepIndex = curIdx,
                    currentStepLabel = curSeatLabel,
                    nextSwapStation = curStep.toStationName,
                    nextSwapTime = arrClock,
                    minutesToNextSwap = minsToDest,
                    nextSeatLabel = null,
                    walkDirectionText = "Ostatni odcinek do stacji docelowej",
                    crossesWars = false,
                    summaryLine = summary,
                    detailText = detail,
                    isAlertTriggered = false
                ),
                newlyTriggeredAlert = false,
                tripCompleted = tripCompleted
            )
        }

        val swapAt = curInterval.second
        val secsToSwap = Duration.between(now, swapAt).seconds
        val minsToSwap = if (secsToSwap <= 0L) 0 else ((secsToSwap + 59L) / 60L).toInt()
        val swapClock = swapAt.format(HH_MM_FMT)
        val nextSeatLabel = formatStepSeatLabel(nextStep)
        val (walkText, crossesWars) = computeWalkGuidance(
            fromStep = curStep,
            toStep = nextStep,
            carriageOrder = session.carriageOrder,
            warsCarriageNo = session.warsCarriageNo
        )

        val inAlertWindow = minsToSwap in 1..ALERT_WINDOW_MIN
        val newlyAlerted = inAlertWindow && session.alertedSwapIndices.add(curIdx)
        val isAlerted = inAlertWindow || (curIdx in session.alertedSwapIndices && minsToSwap <= ALERT_WINDOW_MIN)

        val countdownStr = formatCountdownPl(minsToSwap)
        val countdownPart = if (minsToSwap > 0) "Za $countdownStr ($swapClock)" else "Teraz ($swapClock)"
        val summary = "Teraz: $curSeatLabel · $countdownPart ${curStep.toStationName} -> $nextSeatLabel"
        val detail = buildString {
            append("Teraz: $curSeatLabel (${curStep.fromStationName} -> ${curStep.toStationName}).")
            append("\nPrzesiadka za $countdownStr o $swapClock na stacji ${curStep.toStationName}.")
            append("\nNowe miejsce: $nextSeatLabel.")
            append("\nPrzejście: $walkText.")
            if (session.delayMinutes > 0) {
                append("\nKorekta opóźnienia: +${session.delayMinutes} min.")
            }
        }

        return TripEvaluation(
            state = TripAssistantState(
                isActive = !tripCompleted,
                trainNumber = session.trainNumber,
                travelDate = session.travelDate,
                delayMinutes = session.delayMinutes,
                currentStepIndex = curIdx,
                currentStepLabel = curSeatLabel,
                nextSwapStation = curStep.toStationName,
                nextSwapTime = swapClock,
                minutesToNextSwap = minsToSwap,
                nextSeatLabel = nextSeatLabel,
                walkDirectionText = walkText,
                crossesWars = crossesWars,
                summaryLine = summary,
                detailText = detail,
                isAlertTriggered = isAlerted
            ),
            newlyTriggeredAlert = newlyAlerted,
            tripCompleted = tripCompleted
        )
    }
}

object TripAssistant {
    const val CHANNEL_ID_TRIP = "siadaicie_trip_assistant_v1"
    const val CHANNEL_ID_TRIP_ALERT = "siadaicie_trip_alert_v1"
    const val NOTIFICATION_ID_TRIP = 3003
    const val NOTIFICATION_ID_TRIP_ALERT = 3004

    private val _state = MutableStateFlow(TripAssistantState())
    val state: StateFlow<TripAssistantState> = _state.asStateFlow()

    @Volatile
    internal var activeSession: TripSession? = null

    fun isActive(): Boolean = activeSession != null && _state.value.isActive

    fun activeStepSignature(): String? {
        val sess = activeSession ?: return null
        return sess.steps.joinToString("|") {
            "${it.carriageNo}_${it.seatNo}_${it.fromStationIdx}_${it.toStationIdx}_${it.isStanding}"
        }
    }

    fun stepSignatureForStrategy(strategy: OptimizationStrategy, passengerIndex: Int? = null): String {
        val steps = when {
            passengerIndex != null ->
                strategy.steps.filter { it.passengerIndex == passengerIndex || it.passengerIndex == 0 }
            strategy.groupMode == GroupMode.SPLIT_ALLOWED ->
                strategy.steps.filter { it.passengerIndex == 1 }.ifEmpty { strategy.steps }
            else -> strategy.steps
        }
        return steps.joinToString("|") {
            "${it.carriageNo}_${it.seatNo}_${it.fromStationIdx}_${it.toStationIdx}_${it.isStanding}"
        }
    }

    fun start(
        context: Context,
        strategy: OptimizationStrategy,
        trainNumber: String,
        travelDate: String,
        carriageOrder: List<Int> = emptyList(),
        warsCarriageNo: Int? = null,
        initialDelayMinutes: Int = 0,
        passengerIndex: Int? = null
    ) {
        val steps = when {
            passengerIndex != null ->
                strategy.steps.filter { it.passengerIndex == passengerIndex || it.passengerIndex == 0 }
            strategy.groupMode == GroupMode.SPLIT_ALLOWED ->
                strategy.steps.filter { it.passengerIndex == 1 }.ifEmpty { strategy.steps }
            else -> strategy.steps
        }
        if (steps.isEmpty()) return

        val session = TripSession(
            trainNumber = trainNumber,
            travelDate = travelDate,
            steps = steps,
            carriageOrder = carriageOrder,
            warsCarriageNo = warsCarriageNo,
            delayMinutes = initialDelayMinutes.coerceIn(0, 360)
        )
        activeSession = session
        val eval = TripAssistantCalculator.evaluate(session)
        _state.value = eval.state.copy(isActive = true)

        val intent = Intent(context, ScanForegroundService::class.java).apply {
            action = ScanForegroundService.ACTION_TRIP_START
        }
        startServiceCompat(context, intent)
    }

    fun shiftDelay(context: Context, deltaMinutes: Int) {
        if (activeSession == null) return
        applyDelayDeltaInternal(deltaMinutes)
        val intent = Intent(context, ScanForegroundService::class.java).apply {
            action = ScanForegroundService.ACTION_TRIP_SHIFT_DELAY
            putExtra(ScanForegroundService.EXTRA_DELAY_DELTA_MIN, 0) // already applied; refresh notification
        }
        startServiceCompat(context, intent)
    }

    fun setDelay(context: Context, delayMinutes: Int) {
        if (activeSession == null) return
        applyDelayAbsoluteInternal(delayMinutes)
        // Already applied synchronously in-process; omit EXTRA_DELAY_TOTAL_MIN so delayed
        // Intent delivery only refreshes the notification and never reverts rapid edits or +5/+15 taps.
        val intent = Intent(context, ScanForegroundService::class.java).apply {
            action = ScanForegroundService.ACTION_TRIP_SET_DELAY
        }
        startServiceCompat(context, intent)
    }

    fun stop(context: Context) {
        clearInternal()
        val intent = Intent(context, ScanForegroundService::class.java).apply {
            action = ScanForegroundService.ACTION_TRIP_STOP
        }
        try {
            context.startService(intent)
        } catch (_: Exception) {
            try {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(NOTIFICATION_ID_TRIP)
                nm?.cancel(NOTIFICATION_ID_TRIP_ALERT)
            } catch (_: Exception) {
            }
        }
    }

    internal fun applyDelayDeltaInternal(deltaMinutes: Int): TripEvaluation? {
        val session = activeSession ?: return null
        if (deltaMinutes != 0) {
            session.delayMinutes = (session.delayMinutes + deltaMinutes).coerceIn(0, 360)
            // Re-arm alert for upcoming swap when delay pushes swap out of 5-min window
            session.alertedSwapIndices.clear()
        }
        val eval = TripAssistantCalculator.evaluate(session)
        _state.value = eval.state
        return eval
    }

    internal fun applyDelayAbsoluteInternal(totalMinutes: Int): TripEvaluation? {
        val session = activeSession ?: return null
        val clamped = totalMinutes.coerceIn(0, 360)
        if (session.delayMinutes != clamped) {
            session.delayMinutes = clamped
            session.alertedSwapIndices.clear()
        }
        val eval = TripAssistantCalculator.evaluate(session)
        _state.value = eval.state
        return eval
    }

    internal fun refreshTickInternal(now: ZonedDateTime = ZonedDateTime.now(TripAssistantCalculator.WARSAW_ZONE)): TripEvaluation? {
        val session = activeSession ?: return null
        val eval = TripAssistantCalculator.evaluate(session, now)
        _state.value = eval.state
        return eval
    }

    internal fun clearInternal() {
        activeSession = null
        _state.value = TripAssistantState(isActive = false)
    }

    private fun startServiceCompat(context: Context, intent: Intent) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        } catch (_: Exception) {
            try {
                context.startService(intent)
            } catch (_: Exception) {
            }
        }
    }

    internal fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ongoingChannel = NotificationChannel(
            CHANNEL_ID_TRIP,
            "Przypomnienia w trasie — asystent przesiadek",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Przypięta karta podróży z odliczaniem do zmiany miejsca i korektą opóźnienia"
        }
        val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val alertChannel = NotificationChannel(
            CHANNEL_ID_TRIP_ALERT,
            "Alarm przesiadki w pociągu (5 min przed)",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Wibracja i alert na 5 minut przed zmianą fotela lub wagonu"
            enableVibration(true)
            vibrationPattern = longArrayOf(0L, 300L, 150L, 300L, 150L, 300L)
            setSound(soundUri, audioAttrs)
        }
        nm.createNotificationChannel(ongoingChannel)
        nm.createNotificationChannel(alertChannel)
    }

    private fun serviceActionPendingIntent(context: Context, requestCode: Int, intent: Intent): PendingIntent {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(context, requestCode, intent, flags)
        } else {
            PendingIntent.getService(context, requestCode, intent, flags)
        }
    }

    internal fun buildOngoingNotification(context: Context, st: TripAssistantState): Notification {
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(ScanForegroundService.EXTRA_OPEN_RESULT, true)
        }
        val openPending = PendingIntent.getActivity(
            context, 30, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val shiftMinus5 = serviceActionPendingIntent(
            context,
            31,
            Intent(context, ScanForegroundService::class.java).apply {
                action = ScanForegroundService.ACTION_TRIP_SHIFT_DELAY
                putExtra(ScanForegroundService.EXTRA_DELAY_DELTA_MIN, -5)
            }
        )
        val shiftPlus5 = serviceActionPendingIntent(
            context,
            32,
            Intent(context, ScanForegroundService::class.java).apply {
                action = ScanForegroundService.ACTION_TRIP_SHIFT_DELAY
                putExtra(ScanForegroundService.EXTRA_DELAY_DELTA_MIN, 5)
            }
        )
        val shiftPlus15 = serviceActionPendingIntent(
            context,
            33,
            Intent(context, ScanForegroundService::class.java).apply {
                action = ScanForegroundService.ACTION_TRIP_SHIFT_DELAY
                putExtra(ScanForegroundService.EXTRA_DELAY_DELTA_MIN, 15)
            }
        )
        val stopPending = PendingIntent.getService(
            context,
            34,
            Intent(context, ScanForegroundService::class.java).apply {
                action = ScanForegroundService.ACTION_TRIP_STOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val delayTag = if (st.delayMinutes > 0) " (+${st.delayMinutes} min)" else ""
        val title = "Przypomnienia w trasie · ${st.trainNumber}$delayTag"

        return NotificationCompat.Builder(context, CHANNEL_ID_TRIP)
            .setSmallIcon(android.R.drawable.ic_menu_directions)
            .setContentTitle(title)
            .setContentText(st.summaryLine.ifBlank { st.currentStepLabel })
            .setStyle(NotificationCompat.BigTextStyle().bigText(st.detailText.ifBlank { st.summaryLine }))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(openPending)
            .setDeleteIntent(stopPending)
            .addAction(0, "-5 min", shiftMinus5)
            .addAction(0, "+5 min", shiftPlus5)
            .addAction(0, "+15 min", shiftPlus15)
            .build()
    }

    internal fun postSwapAlertNotification(context: Context, st: TripAssistantState) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(ScanForegroundService.EXTRA_OPEN_RESULT, true)
            }
            val openPending = PendingIntent.getActivity(
                context, 35, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val mins = st.minutesToNextSwap ?: 5
            val station = st.nextSwapStation.orEmpty()
            val nextSeat = st.nextSeatLabel.orEmpty()
            val walk = st.walkDirectionText.orEmpty()
            val body = buildString {
                append("Za $mins min stacja $station (${st.nextSwapTime.orEmpty()}). ")
                if (nextSeat.isNotBlank()) append("Nowe miejsce: $nextSeat. ")
                if (walk.isNotBlank()) append(walk)
            }.trim()

            val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val notif = NotificationCompat.Builder(context, CHANNEL_ID_TRIP_ALERT)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("Za $mins min zmiana miejsca (${st.trainNumber})")
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setSound(soundUri)
                .setVibrate(longArrayOf(0L, 300L, 150L, 300L, 150L, 300L))
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setAutoCancel(true)
                .setContentIntent(openPending)
                .build()
            nm.notify(NOTIFICATION_ID_TRIP_ALERT, notif)
        } catch (_: Exception) {
        }
    }
}
