package pl.siadaicie.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.LocalCafe
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pl.siadaicie.app.R
import pl.siadaicie.app.data.ScanHistoryItem
import pl.siadaicie.app.data.ScanHistorySerializer
import pl.siadaicie.app.domain.RouteHelpers
import pl.siadaicie.app.domain.SeatFilterPrefs
import pl.siadaicie.app.domain.StationInfo
import pl.siadaicie.app.domain.StationStop
import pl.siadaicie.app.domain.TrainConnection
import pl.siadaicie.app.optimizer.SeatOptimizer
import pl.siadaicie.app.service.ScanProgressState
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

internal const val EIC_SALES_CUTOFF_MINUTES = 5

internal fun resolveMaintenanceWindowMessage(
    nowWarsaw: ZonedDateTime = ZonedDateTime.now(WARSAW_ZONE)
): Pair<String, String>? {
    val date = nowWarsaw.toLocalDate()
    val hour = nowWarsaw.hour
    val minute = nowWarsaw.minute
    val isFirstDay = date.dayOfMonth == 1
    val isLastDay = date.dayOfMonth == date.lengthOfMonth()
    val title = when {
        isFirstDay && (hour == 0 || (hour == 1 && minute == 0)) ->
            "Nocna przerwa serwisowa na przełomie miesięcy (do godz. 01:00)"
        isLastDay && hour == 23 && minute >= 45 ->
            "Nocna przerwa serwisowa na przełomie miesięcy (23:45 - 01:00)"
        (hour == 23 && minute >= 45) || (hour == 0 && minute <= 30) ->
            "Codzienna nocna przerwa serwisowa (23:45 - 00:30)"
        else -> null
    } ?: return null
    val body = "W tych godzinach systemy PKP Intercity przeprowadzają przerwę techniczną. Skanowanie i zakup biletów w e-IC mogą być chwilowo niedostępne."
    return title to body
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SearchScreen(
    ui: SearchUiState,
    scan: ScanProgressState,
    history: List<ScanHistoryItem>,
    onFromChange: (String) -> Unit,
    onToChange: (String) -> Unit,
    onSelectFrom: (StationInfo) -> Unit,
    onSelectTo: (StationInfo) -> Unit,
    onSwap: () -> Unit,
    onOpenDate: () -> Unit,
    onOpenTime: () -> Unit,
    onResetTime: () -> Unit,
    onSelectClass: (Int) -> Unit,
    onPassengerCountChange: (Int) -> Unit,
    onDirectOnlyChange: (Boolean) -> Unit,
    onSeatFiltersChange: (SeatFilterPrefs) -> Unit,
    onSearchTrains: () -> Unit,
    onSelectTrain: (TrainConnection) -> Unit,
    onAutoShiftScan: (TrainConnection, StationStop) -> Unit,
    onManualTrainScan: (String, String) -> Unit,
    onClearManualTrainError: () -> Unit,
    onExpandTrainStops: (TrainConnection) -> Unit,
    onRefreshTrainStops: (TrainConnection) -> Unit,
    onSelectStartStop: (TrainConnection, StationStop) -> Unit,
    onRefreshDateRollover: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenSupport: () -> Unit,
    onOpenCurrentScan: () -> Unit,
    onOpenHistoryItem: (ScanHistoryItem) -> Unit,
    onRescanHistoryItem: (ScanHistoryItem) -> Unit,
    onRefreshHistory: () -> Unit,
    isFavoritesOpen: Boolean,
    onToggleFavorites: () -> Unit,
    onClearHistory: () -> Unit
) {
    val colors = LocalRailColors.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var showFilters by remember { mutableStateOf(false) }
    var showManualTrainInput by remember { mutableStateOf(false) }
    var manualTrainNo by remember { mutableStateOf("") }
    var manualDepTime by remember { mutableStateOf("") }
    var showEarlierTrains by remember(ui.travelDate, ui.fromQuery, ui.toQuery, ui.trains.size) { mutableStateOf(false) }
    var showHistoryInfoDialog by remember { mutableStateOf(false) }
    var showMidJourneyInfoDialog by remember { mutableStateOf(false) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val nowZoned = remember(nowMs) { ZonedDateTime.now(WARSAW_ZONE) }
    val nowDate = remember(nowZoned) { nowZoned.toLocalDate() }
    val nowTime = remember(nowZoned) { nowZoned.toLocalTime() }
    val maintenanceAlert = remember(nowZoned) { resolveMaintenanceWindowMessage(nowZoned) }

    LaunchedEffect(history.size) {
        nowMs = System.currentTimeMillis()
        onRefreshDateRollover()
        while (true) {
            delay(30_000L)
            nowMs = System.currentTimeMillis()
            onRefreshDateRollover()
            onRefreshHistory()
        }
    }

    val (upcomingTrains, earlierTrains) = remember(ui.trains, ui.minDepartureTime, ui.travelDate, nowDate, nowTime) {
        val up = ArrayList<TrainConnection>()
        val prev = ArrayList<TrainConnection>()
        val minDepMin = RouteHelpers.timeToMinutes(ui.minDepartureTime).coerceAtLeast(0)
        ui.trains.forEach { train ->
            val delayMin = train.delayMinutes?.takeIf { it > 0 } ?: 0
            val depMin = RouteHelpers.timeToMinutes(train.departure)
            val effectiveDepMin = if (depMin >= 0) depMin + delayMin else -1
            val isSalesClosed = isDeparturePastForDate(
                travelDate = ui.travelDate,
                timeStr = train.departure,
                dayOffset = 0,
                nowDate = nowDate,
                nowTime = nowTime,
                cutoffMinutes = EIC_SALES_CUTOFF_MINUTES
            )
            // Keep delayed trains whose scheduled sales cutoff passed, yet real (delayed) departure
            // hasn't happened yet, right in the main upcoming list (while respecting minDepartureTime).
            val isDelayedStillWaiting = isSalesClosed && delayMin > 0 && !isDeparturePastForDate(
                travelDate = ui.travelDate,
                timeStr = train.departure,
                dayOffset = 0,
                nowDate = nowDate,
                nowTime = nowTime,
                cutoffMinutes = -delayMin
            )
            val meetsMinTime = if (effectiveDepMin >= 0) effectiveDepMin >= minDepMin else true
            if (meetsMinTime && (!isSalesClosed || isDelayedStillWaiting)) {
                up.add(train)
            } else {
                prev.add(train)
            }
        }
        up to prev
    }

    Scaffold(
        containerColor = colors.canvas,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = colors.canvas,
                    titleContentColor = colors.textPrimary
                ),
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Image(
                            painter = painterResource(id = R.drawable.ic_brand_logo),
                            contentDescription = "SiadaICie",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(46.dp)
                                .clip(RoundedCornerShape(12.dp))
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Column {
                            Text(
                                text = buildAnnotatedString {
                                    withStyle(SpanStyle(color = colors.textPrimary)) { append("SIADA") }
                                    withStyle(SpanStyle(color = colors.accent)) { append("IC") }
                                    withStyle(SpanStyle(color = colors.textPrimary)) { append("IE") }
                                },
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 19.sp,
                                letterSpacing = 0.5.sp
                            )
                            Text(
                                text = "Wolne miejsca PKP Intercity",
                                fontSize = 11.sp,
                                color = colors.textSecondary
                            )
                        }
                    }
                },
                actions = {
                    IconButton(onClick = onOpenSettings) {
                        Icon(
                            imageVector = Icons.Default.Tune,
                            contentDescription = "Ustawienia",
                            tint = colors.textPrimary
                        )
                    }
                    BuyCoffeeTopBarAction(onClick = onOpenSupport)
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = padding.calculateTopPadding())
                .imePadding(),
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = 8.dp,
                bottom = padding.calculateBottomPadding() + 12.dp
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (maintenanceAlert != null) {
                item(key = "maintenance_alert") {
                    Surface(
                        color = colors.corridorAmberContainer,
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, colors.corridorAmber.copy(alpha = 0.45f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Icon(
                                imageVector = Icons.Default.Warning,
                                contentDescription = null,
                                tint = colors.corridorAmber,
                                modifier = Modifier
                                    .padding(top = 2.dp)
                                    .size(18.dp)
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = maintenanceAlert.first,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 12.5.sp,
                                    color = colors.corridorAmber
                                )
                                Text(
                                    text = maintenanceAlert.second,
                                    fontSize = 11.5.sp,
                                    lineHeight = 16.sp,
                                    color = colors.textPrimary
                                )
                            }
                        }
                    }
                }
            }

            val hasReopenableScan = shouldShowReopenableScanBanner(scan)
            if (hasReopenableScan) {
                item(key = "active_banner") {
                    val bannerBg = when {
                        scan.isRunning -> colors.accentContainer
                        scan.strategies.isNotEmpty() -> colors.seatEmeraldContainer
                        scan.error != null -> colors.errorContainer
                        else -> colors.corridorAmberContainer
                    }
                    val bannerAccent = when {
                        scan.isRunning -> colors.accent
                        scan.strategies.isNotEmpty() -> colors.seatEmerald
                        scan.error != null -> colors.errorRed
                        else -> colors.corridorAmber
                    }
                    Surface(
                        onClick = onOpenCurrentScan,
                        color = bannerBg,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = when {
                                        scan.isRunning ->
                                            "Skanowanie ${scan.trainNumber} (${scan.progress}%)"
                                        scan.strategies.isNotEmpty() ->
                                            "Gotowe wyniki dla ${scan.trainNumber}"
                                        scan.error != null ->
                                            "Błąd skanu ${scan.trainNumber}"
                                        else ->
                                            "Zakończono skan ${scan.trainNumber} (0 wariantów)"
                                    },
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 13.sp,
                                    color = bannerAccent
                                )
                                Text(
                                    text = when {
                                        scan.isRunning -> scan.statusMessage
                                        scan.strategies.isNotEmpty() -> "Dotknij, aby otworzyć szczegóły wariantów"
                                        scan.error != null -> scan.error
                                        else -> "Dotknij, aby zobaczyć szczegóły, Klasę 1 lub siatkę"
                                    },
                                    fontSize = 11.sp,
                                    color = colors.textSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                                contentDescription = null,
                                tint = bannerAccent,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }

            // Unified Route Input Card
            item(key = "route_card") {
                Surface(
                    color = colors.card,
                    shape = RoundedCornerShape(24.dp),
                    shadowElevation = if (colors.isDark) 0.dp else 2.dp,
                    border = if (colors.isDark) BorderStroke(1.dp, colors.hairline) else null,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            // Vertical transit dots graphic
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                                modifier = Modifier.padding(end = 12.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(10.dp)
                                        .border(2.dp, colors.brandNavy, CircleShape)
                                )
                                Box(
                                    modifier = Modifier
                                        .width(2.dp)
                                        .height(42.dp)
                                        .background(colors.hairline)
                                )
                                Box(
                                    modifier = Modifier
                                        .size(10.dp)
                                        .background(colors.accent, CircleShape)
                                )
                            }

                            // Origin & Destination borderless inputs
                            Column(modifier = Modifier.weight(1f)) {
                                StationFieldRow(
                                    label = "STACJA POCZĄTKOWA",
                                    value = ui.fromQuery,
                                    placeholder = "Skąd jedziesz?",
                                    onValueChange = onFromChange
                                )

                                AnimatedVisibility(visible = ui.fromSuggestions.isNotEmpty()) {
                                    SuggestionsList(ui.fromSuggestions) { st ->
                                        onSelectFrom(st)
                                        focusManager.clearFocus()
                                        keyboardController?.hide()
                                    }
                                }

                                HorizontalDivider(
                                    color = colors.hairline,
                                    modifier = Modifier.padding(vertical = 8.dp)
                                )

                                StationFieldRow(
                                    label = "STACJA DOCELOWA",
                                    value = ui.toQuery,
                                    placeholder = "Dokąd jedziesz?",
                                    onValueChange = onToChange
                                )

                                AnimatedVisibility(visible = ui.toSuggestions.isNotEmpty()) {
                                    SuggestionsList(ui.toSuggestions) { st ->
                                        onSelectTo(st)
                                        focusManager.clearFocus()
                                        keyboardController?.hide()
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.width(8.dp))

                            Column(
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Surface(
                                    onClick = onSwap,
                                    shape = CircleShape,
                                    color = colors.cardTonal,
                                    modifier = Modifier.size(40.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            imageVector = Icons.Default.SwapVert,
                                            contentDescription = "Zamień stacje",
                                            tint = colors.brandNavy,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }

                                val hasFavorites = ui.favorites.isNotEmpty()
                                Surface(
                                    onClick = {
                                        focusManager.clearFocus()
                                        keyboardController?.hide()
                                        onToggleFavorites()
                                    },
                                    shape = CircleShape,
                                    color = if (isFavoritesOpen || hasFavorites) colors.accentContainer else colors.cardTonal,
                                    modifier = Modifier.size(40.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            imageVector = if (isFavoritesOpen || hasFavorites) Icons.Default.Star else Icons.Default.StarBorder,
                                            contentDescription = "Ulubione połączenia",
                                            tint = if (isFavoritesOpen || hasFavorites) colors.accent else colors.textSecondary,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            }
                        }

                        // Recent stations quick-fill row (when From or To is empty)
                        val showRecentRow = ui.recentStations.isNotEmpty() &&
                            (ui.fromQuery.isBlank() || ui.toQuery.isBlank()) &&
                            ui.fromSuggestions.isEmpty() &&
                            ui.toSuggestions.isEmpty()
                        if (showRecentRow) {
                            val fillingFrom = ui.fromQuery.isBlank()
                            val otherQuery = if (fillingFrom) ui.toQuery.trim() else ui.fromQuery.trim()
                            val recentCandidates = ui.recentStations.filterNot {
                                otherQuery.isNotEmpty() && it.equals(otherQuery, ignoreCase = true)
                            }
                            if (recentCandidates.isNotEmpty()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = if (fillingFrom) "Ostatnie (skąd):" else "Ostatnie (dokąd):",
                                        fontSize = 11.sp,
                                        color = colors.textSecondary
                                    )
                                    recentCandidates.forEach { stName ->
                                        Surface(
                                            onClick = {
                                                val info = StationInfo(
                                                    evaCode = "",
                                                    name = stName,
                                                    normalizedName = stName.lowercase()
                                                )
                                                if (fillingFrom) onSelectFrom(info) else onSelectTo(info)
                                                focusManager.clearFocus()
                                                keyboardController?.hide()
                                            },
                                            shape = RoundedCornerShape(10.dp),
                                            color = colors.cardTonal,
                                            border = BorderStroke(1.dp, colors.hairline)
                                        ) {
                                            Text(
                                                text = stName,
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.Medium,
                                                color = colors.textPrimary,
                                                maxLines = 1,
                                                softWrap = false,
                                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // Compact 2-row controls: Date + Time, then Class + Passengers
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Surface(
                                    onClick = onOpenDate,
                                    shape = RoundedCornerShape(12.dp),
                                    color = colors.cardTonal,
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(38.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.Center
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.CalendarMonth,
                                            contentDescription = null,
                                            tint = colors.brandNavy,
                                            modifier = Modifier.size(15.dp)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(
                                            text = formatDatePl(ui.travelDate),
                                            color = colors.textPrimary,
                                            fontWeight = FontWeight.Medium,
                                            fontSize = 13.sp,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                }

                                val isTimeFiltered = ui.minDepartureTime != "00:00"
                                Surface(
                                    onClick = onOpenTime,
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (isTimeFiltered) colors.accentContainer else colors.cardTonal,
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(38.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(
                                            start = 10.dp,
                                            end = if (isTimeFiltered) 6.dp else 10.dp
                                        ),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.Center
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Schedule,
                                            contentDescription = null,
                                            tint = if (isTimeFiltered) colors.accent else colors.brandNavy,
                                            modifier = Modifier.size(15.dp)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(
                                            text = if (isTimeFiltered) "Od ${ui.minDepartureTime}" else "Od 00:00",
                                            color = if (isTimeFiltered) colors.accent else colors.textPrimary,
                                            fontWeight = FontWeight.Medium,
                                            fontSize = 13.sp,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                        if (isTimeFiltered) {
                                            Spacer(modifier = Modifier.width(4.dp))
                                            Box(
                                                modifier = Modifier
                                                    .size(20.dp)
                                                    .clip(CircleShape)
                                                    .clickable { onResetTime() },
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.Close,
                                                    contentDescription = "Resetuj godzinę",
                                                    tint = colors.accent,
                                                    modifier = Modifier.size(13.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                SingleChoiceSegmentedButtonRow(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(38.dp)
                                ) {
                                    listOf(2 to "Kl. 2", 1 to "Kl. 1").forEachIndexed { idx, (cls, label) ->
                                        SegmentedButton(
                                            selected = ui.ticketClass == cls,
                                            onClick = { onSelectClass(cls) },
                                            icon = {},
                                            shape = SegmentedButtonDefaults.itemShape(index = idx, count = 2),
                                            colors = SegmentedButtonDefaults.colors(
                                                activeContainerColor = colors.brandNavy,
                                                activeContentColor = MaterialTheme.colorScheme.onPrimary,
                                                inactiveContainerColor = colors.cardTonal,
                                                inactiveContentColor = colors.textSecondary,
                                                activeBorderColor = Color.Transparent,
                                                inactiveBorderColor = Color.Transparent
                                            ),
                                            label = {
                                                Text(
                                                    text = label,
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    maxLines = 1,
                                                    softWrap = false
                                                )
                                            }
                                        )
                                    }
                                }

                                val isGroup = ui.passengerCount >= 2
                                Surface(
                                    color = if (isGroup) colors.accentContainer else colors.cardTonal,
                                    shape = RoundedCornerShape(12.dp),
                                    border = if (isGroup) BorderStroke(1.dp, colors.accent.copy(alpha = 0.45f)) else null,
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(38.dp)
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .padding(horizontal = 6.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Surface(
                                            onClick = { onPassengerCountChange((ui.passengerCount - 1).coerceAtLeast(1)) },
                                            enabled = ui.passengerCount > 1,
                                            color = colors.card,
                                            shape = RoundedCornerShape(8.dp),
                                            border = BorderStroke(1.dp, colors.hairline),
                                            modifier = Modifier.size(28.dp)
                                        ) {
                                            Box(contentAlignment = Alignment.Center) {
                                                Text(
                                                    text = "-",
                                                    fontSize = 15.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    color = if (ui.passengerCount > 1) colors.textPrimary else colors.textSecondary
                                                )
                                            }
                                        }
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Person,
                                                contentDescription = null,
                                                tint = if (isGroup) colors.accent else colors.textSecondary,
                                                modifier = Modifier.size(15.dp)
                                            )
                                            Text(
                                                text = "${ui.passengerCount} os.",
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = if (isGroup) colors.accent else colors.textPrimary,
                                                maxLines = 1,
                                                softWrap = false
                                            )
                                        }
                                        Surface(
                                            onClick = { onPassengerCountChange((ui.passengerCount + 1).coerceAtMost(8)) },
                                            enabled = ui.passengerCount < 8,
                                            color = colors.card,
                                            shape = RoundedCornerShape(8.dp),
                                            border = BorderStroke(1.dp, colors.hairline),
                                            modifier = Modifier.size(28.dp)
                                        ) {
                                            Box(contentAlignment = Alignment.Center) {
                                                Text(
                                                    text = "+",
                                                    fontSize = 15.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    color = if (ui.passengerCount < 8) colors.textPrimary else colors.textSecondary
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            if (ui.passengerCount > 6) {
                                Text(
                                    text = "PKP e-IC pozwala kupić maks. 6 biletów w jednej transakcji — dla ${ui.passengerCount} os. podziel zakup na 2 transakcje.",
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
                                    color = colors.corridorAmber
                                )
                            }
                        }

                        Button(
                            onClick = {
                                focusManager.clearFocus()
                                keyboardController?.hide()
                                onSearchTrains()
                            },
                            enabled = !ui.isLoadingTrains,
                            shape = RoundedCornerShape(16.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colors.accent,
                                contentColor = Color.White
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(50.dp)
                        ) {
                            if (ui.isLoadingTrains) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    color = Color.White,
                                    strokeWidth = 2.dp
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Text("Szukanie połączeń...", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                            } else {
                                Icon(
                                    imageVector = Icons.Default.Search,
                                    contentDescription = null,
                                    modifier = Modifier.size(19.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Szukaj pociągów", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                            }
                        }

                        // Collapsible manual train number fallback (for rozklad-pkp.pl outages / missing delayed trains)
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable {
                                        showManualTrainInput = !showManualTrainInput
                                        onClearManualTrainError()
                                    }
                                    .padding(horizontal = 4.dp, vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Edit,
                                        contentDescription = null,
                                        tint = colors.textSecondary,
                                        modifier = Modifier.size(14.dp)
                                    )
                                    Text(
                                        text = "Wpisz numer ręcznie",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = colors.textSecondary
                                    )
                                }
                                Icon(
                                    imageVector = if (showManualTrainInput) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                    contentDescription = null,
                                    tint = colors.textSecondary,
                                    modifier = Modifier.size(16.dp)
                                )
                            }

                            AnimatedVisibility(visible = showManualTrainInput) {
                                Surface(
                                    color = colors.cardTonal,
                                    shape = RoundedCornerShape(14.dp),
                                    border = BorderStroke(1.dp, colors.hairline),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(
                                        modifier = Modifier.padding(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Text(
                                            text = "Tryb awaryjny, gdy rozklad-pkp.pl nie zwraca pociągu lub skład jest opóźniony.",
                                            fontSize = 11.sp,
                                            color = colors.textSecondary
                                        )
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Surface(
                                                color = colors.card,
                                                shape = RoundedCornerShape(10.dp),
                                                border = BorderStroke(1.dp, colors.hairline),
                                                modifier = Modifier
                                                    .weight(1.3f)
                                                    .height(40.dp)
                                            ) {
                                                Box(
                                                    contentAlignment = Alignment.CenterStart,
                                                    modifier = Modifier.padding(horizontal = 10.dp)
                                                ) {
                                                    if (manualTrainNo.isEmpty()) {
                                                        Text(
                                                            text = "np. IC 1646 lub 1646",
                                                            fontSize = 13.sp,
                                                            color = colors.textSecondary.copy(alpha = 0.7f)
                                                        )
                                                    }
                                                    BasicTextField(
                                                        value = manualTrainNo,
                                                        onValueChange = {
                                                            manualTrainNo = it
                                                            onClearManualTrainError()
                                                        },
                                                        singleLine = true,
                                                        cursorBrush = SolidColor(colors.accent),
                                                        textStyle = TextStyle(
                                                            color = colors.textPrimary,
                                                            fontSize = 13.sp,
                                                            fontWeight = FontWeight.SemiBold
                                                        ),
                                                        modifier = Modifier.fillMaxWidth()
                                                    )
                                                }
                                            }
                                            Surface(
                                                color = colors.card,
                                                shape = RoundedCornerShape(10.dp),
                                                border = BorderStroke(1.dp, colors.hairline),
                                                modifier = Modifier
                                                    .width(86.dp)
                                                    .height(40.dp)
                                            ) {
                                                Box(
                                                    contentAlignment = Alignment.CenterStart,
                                                    modifier = Modifier.padding(horizontal = 10.dp)
                                                ) {
                                                    if (manualDepTime.isEmpty()) {
                                                        Text(
                                                            text = "HH:MM",
                                                            fontSize = 13.sp,
                                                            color = colors.textSecondary.copy(alpha = 0.7f)
                                                        )
                                                    }
                                                    BasicTextField(
                                                        value = manualDepTime,
                                                        onValueChange = {
                                                            manualDepTime = it
                                                            onClearManualTrainError()
                                                        },
                                                        singleLine = true,
                                                        cursorBrush = SolidColor(colors.accent),
                                                        textStyle = TextStyle(
                                                            color = colors.textPrimary,
                                                            fontSize = 13.sp,
                                                            fontWeight = FontWeight.Medium,
                                                            fontFeatureSettings = "tnum"
                                                        ),
                                                        modifier = Modifier.fillMaxWidth()
                                                    )
                                                }
                                            }
                                            Button(
                                                onClick = {
                                                    focusManager.clearFocus()
                                                    keyboardController?.hide()
                                                    onManualTrainScan(manualTrainNo, manualDepTime)
                                                },
                                                enabled = !scan.isRunning,
                                                shape = RoundedCornerShape(10.dp),
                                                colors = ButtonDefaults.buttonColors(
                                                    containerColor = colors.brandNavy,
                                                    contentColor = MaterialTheme.colorScheme.onPrimary
                                                ),
                                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                                                modifier = Modifier.height(40.dp)
                                            ) {
                                                Text(
                                                    text = "Skanuj",
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    maxLines = 1,
                                                    softWrap = false
                                                )
                                            }
                                        }
                                        if (ui.manualTrainError != null) {
                                            Text(
                                                text = ui.manualTrainError,
                                                fontSize = 11.5.sp,
                                                color = colors.errorRed
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Collapsible Filters Bar directly below Search button
            item(key = "filters_bar") {
                Surface(
                    color = colors.card,
                    shape = RoundedCornerShape(18.dp),
                    border = BorderStroke(1.dp, colors.hairline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showFilters = !showFilters }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.FilterList,
                                    contentDescription = null,
                                    tint = colors.brandNavy,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = "Filtry",
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 14.sp,
                                    color = colors.textPrimary
                                )
                                val directBadge = if (ui.directOnly) "Bezpośrednie" else "Z przesiadkami"
                                Text(
                                    text = "$directBadge • ${ui.seatFilters.activeSpecialCount()}/6",
                                    fontSize = 12.sp,
                                    color = colors.textSecondary
                                )
                            }
                            Icon(
                                imageVector = if (showFilters) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                contentDescription = if (showFilters) "Zwiń filtry" else "Rozwiń filtry",
                                tint = colors.textSecondary
                            )
                        }

                        AnimatedVisibility(visible = showFilters) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                HorizontalDivider(color = colors.hairline)
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                        Text(
                                            text = "Tylko pociągi bezpośrednie",
                                            color = colors.textPrimary,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Medium
                                        )
                                        Text(
                                            text = "Ukrywa z listy rozkładu połączenia z przesiadkami",
                                            color = colors.textSecondary,
                                            fontSize = 11.sp
                                        )
                                    }
                                    Switch(
                                        checked = ui.directOnly,
                                        onCheckedChange = onDirectOnlyChange
                                    )
                                }

                                HorizontalDivider(color = colors.hairline)

                                SeatFilterChipsSection(
                                    filters = ui.seatFilters,
                                    onFiltersChange = onSeatFiltersChange
                                )
                            }
                        }
                    }
                }
            }

            if (ui.trainsError != null) {
                item(key = "trains_error") {
                    Surface(
                        color = colors.errorContainer,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = ui.trainsError,
                                color = colors.errorRed,
                                fontSize = 13.sp
                            )
                            if (!showManualTrainInput) {
                                Surface(
                                    onClick = { showManualTrainInput = true },
                                    color = colors.card,
                                    shape = RoundedCornerShape(10.dp),
                                    border = BorderStroke(1.dp, colors.errorRed.copy(alpha = 0.35f))
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Edit,
                                            contentDescription = null,
                                            tint = colors.accent,
                                            modifier = Modifier.size(14.dp)
                                        )
                                        Text(
                                            text = "Wpisz numer pociągu ręcznie",
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = colors.accent
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (ui.trains.isNotEmpty()) {
                item(key = "trains_header") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp, start = 4.dp, end = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (earlierTrains.isNotEmpty()) {
                                "Połączenia (${upcomingTrains.size} z ${ui.trains.size})"
                            } else {
                                "Połączenia (${ui.trains.size})"
                            },
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp,
                            color = colors.textPrimary
                        )
                        if (earlierTrains.isNotEmpty()) {
                            Surface(
                                onClick = { showEarlierTrains = !showEarlierTrains },
                                color = if (showEarlierTrains) colors.accentContainer else colors.cardTonal,
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(
                                    1.dp,
                                    if (showEarlierTrains) colors.accent.copy(alpha = 0.45f) else colors.hairline
                                )
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Text(
                                        text = if (showEarlierTrains) {
                                            "Ukryj wcześniejsze"
                                        } else {
                                            "Wcześniejsze (${earlierTrains.size})"
                                        },
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (showEarlierTrains) colors.accent else colors.textSecondary
                                    )
                                    Icon(
                                        imageVector = if (showEarlierTrains) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                        contentDescription = null,
                                        tint = if (showEarlierTrains) colors.accent else colors.textSecondary,
                                        modifier = Modifier.size(14.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                if (upcomingTrains.isEmpty() && !showEarlierTrains) {
                    item(key = "empty_filtered") {
                        Surface(
                            color = colors.card,
                            shape = RoundedCornerShape(18.dp),
                            border = BorderStroke(1.dp, colors.hairline),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = "Brak nadchodzących pociągów po godzinie ${ui.minDepartureTime}.",
                                    color = colors.textSecondary,
                                    fontSize = 14.sp
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (earlierTrains.isNotEmpty()) {
                                        TextButton(onClick = { showEarlierTrains = true }) {
                                            Text("Pokaż wcześniejsze (${earlierTrains.size})", color = colors.accent)
                                        }
                                    }
                                    if (ui.minDepartureTime != "00:00") {
                                        TextButton(onClick = onResetTime) {
                                            Text("Resetuj godzinę", color = colors.textSecondary)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (showEarlierTrains && earlierTrains.isNotEmpty()) {
                    item(key = "earlier_trains_label") {
                        Text(
                            text = "Wcześniejsze / odjechały (${earlierTrains.size})",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.textSecondary,
                            modifier = Modifier.padding(start = 4.dp, top = 2.dp)
                        )
                    }
                    items(
                        items = earlierTrains,
                        key = { "prev_${it.trainNumber}_${it.departure}" }
                    ) { train ->
                        val tKey = "${train.trainNumber}_${train.departure}"
                        BoardingPassTrainCard(
                            train = train,
                            travelDate = ui.travelDate,
                            nowDate = nowDate,
                            nowTime = nowTime,
                            enabled = !scan.isRunning,
                            stops = ui.trainRoutesByKey[tKey].orEmpty(),
                            isLoadingStops = tKey in ui.loadingRouteKeys,
                            stopsError = ui.routeErrorsByKey[tKey],
                            selectedStartStop = ui.selectedStartStopByKey[tKey],
                            onExpandStops = { onExpandTrainStops(train) },
                            onRefreshStops = { onRefreshTrainStops(train) },
                            onSelectStartStop = { stop -> onSelectStartStop(train, stop) },
                            onAutoShiftScan = { stop -> onAutoShiftScan(train, stop) },
                            onShowStartStopInfo = { showMidJourneyInfoDialog = true },
                            onClick = { onSelectTrain(train) }
                        )
                    }
                    if (upcomingTrains.isNotEmpty()) {
                        item(key = "upcoming_trains_label") {
                            Text(
                                text = "Nadchodzące (${upcomingTrains.size})",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.textSecondary,
                                modifier = Modifier.padding(start = 4.dp, top = 4.dp)
                            )
                        }
                    }
                }

                if (upcomingTrains.isNotEmpty()) {
                    items(
                        items = upcomingTrains,
                        key = { "${it.trainNumber}_${it.departure}" }
                    ) { train ->
                        val tKey = "${train.trainNumber}_${train.departure}"
                        BoardingPassTrainCard(
                            train = train,
                            travelDate = ui.travelDate,
                            nowDate = nowDate,
                            nowTime = nowTime,
                            enabled = !scan.isRunning,
                            stops = ui.trainRoutesByKey[tKey].orEmpty(),
                            isLoadingStops = tKey in ui.loadingRouteKeys,
                            stopsError = ui.routeErrorsByKey[tKey],
                            selectedStartStop = ui.selectedStartStopByKey[tKey],
                            onExpandStops = { onExpandTrainStops(train) },
                            onRefreshStops = { onRefreshTrainStops(train) },
                            onSelectStartStop = { stop -> onSelectStartStop(train, stop) },
                            onAutoShiftScan = { stop -> onAutoShiftScan(train, stop) },
                            onShowStartStopInfo = { showMidJourneyInfoDialog = true },
                            onClick = { onSelectTrain(train) }
                        )
                    }
                }
            }

            if (history.isNotEmpty()) {
                item(key = "history_header") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 6.dp, start = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.History,
                                contentDescription = null,
                                tint = colors.textSecondary,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "Ostatnie analizy (${history.size}/3)",
                                fontWeight = FontWeight.Bold,
                                fontSize = 14.sp,
                                color = colors.textPrimary
                            )
                            IconButton(
                                onClick = { showHistoryInfoDialog = true },
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Info,
                                    contentDescription = "Informacja o ważności wyników",
                                    tint = colors.textSecondary,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                        TextButton(onClick = onClearHistory) {
                            Text("Wyczyść historię", fontSize = 12.sp, color = colors.textSecondary)
                        }
                    }
                }

                items(
                    items = history,
                    key = { "hist_${it.id}" }
                ) { item ->
                    HistorySummaryCard(
                        item = item,
                        nowMs = nowMs,
                        canRescan = !scan.isRunning,
                        onClick = { onOpenHistoryItem(item) },
                        onRescan = { onRescanHistoryItem(item) }
                    )
                }
            }
        }
    }

    if (showHistoryInfoDialog) {
        AlertDialog(
            onDismissRequest = { showHistoryInfoDialog = false },
            containerColor = colors.card,
            title = {
                Text(
                    text = "Ważność ostatnich analiz",
                    color = colors.textPrimary,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(
                    text = "Ostatnie wolne miejsca w pociągu potrafią bardzo szybko się wyprzedawać lub zmieniać, więc nie można zakładać, że będą wolne przez cały czas. Zapisane wyniki wygasają automatycznie po 1 godzinie — w każdej chwili możesz je odświeżyć przyciskiem ponownego skanu.",
                    color = colors.textSecondary,
                    fontSize = 13.sp,
                    lineHeight = 19.sp
                )
            },
            confirmButton = {
                TextButton(onClick = { showHistoryInfoDialog = false }) {
                    Text("Rozumiem", color = colors.accent)
                }
            }
        )
    }

    if (showMidJourneyInfoDialog) {
        AlertDialog(
            onDismissRequest = { showMidJourneyInfoDialog = false },
            containerColor = colors.card,
            title = {
                Text(
                    text = "Skanowanie od wybranej stacji",
                    color = colors.textPrimary,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(
                    text = "Jedziesz już tym pociągiem bez gwarancji miejsca? Rozwiń trasę, zaznacz najbliższą stację przed sobą i kliknij Skanuj. Aplikacja sprawdzi aktualne wolne miejsca na resztę podróży z pominięciem stacji już miniętych. Bez wybrania przystanku skan obejmie całą trasę.",
                    color = colors.textSecondary,
                    fontSize = 13.sp,
                    lineHeight = 19.sp
                )
            },
            confirmButton = {
                TextButton(onClick = { showMidJourneyInfoDialog = false }) {
                    Text("Rozumiem", color = colors.accent)
                }
            }
        )
    }
}

internal fun formatHistoryRemainingPl(savedAtEpochMs: Long, nowMs: Long): String {
    val remainingMs = (ScanHistorySerializer.MAX_AGE_MS - (nowMs - savedAtEpochMs)).coerceAtLeast(0L)
    val remainingMin = remainingMs / 60_000L
    return if (remainingMin < 1L) "wygasa za <1 min" else "wygasa za $remainingMin min"
}

@Composable
private fun HistorySummaryCard(
    item: ScanHistoryItem,
    nowMs: Long,
    canRescan: Boolean,
    onClick: () -> Unit,
    onRescan: () -> Unit
) {
    val colors = LocalRailColors.current
    val isGolden = item.transfersCount == 0 && item.totalStandingMin == 0
    val expiryLabel = formatHistoryRemainingPl(item.savedAtEpochMs, nowMs)
    Surface(
        onClick = onClick,
        color = colors.card,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, colors.hairline),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(start = 14.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = "${item.fromStation} -> ${item.toStation}",
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                    color = colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${item.trainNumber} • ${formatDatePl(item.travelDate)} • Kl. ${item.ticketClass} • $expiryLabel",
                    fontSize = 11.sp,
                    color = colors.textSecondary
                )
                Text(
                    text = item.topStrategyTitle,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = if (isGolden) colors.seatEmerald else colors.accent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            IconButton(
                onClick = onRescan,
                enabled = canRescan,
                modifier = Modifier.size(36.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription = "Skanuj ponownie",
                    tint = colors.accent,
                    modifier = Modifier.size(19.dp)
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                contentDescription = null,
                tint = colors.textSecondary,
                modifier = Modifier
                    .padding(end = 6.dp)
                    .size(18.dp)
            )
        }
    }
}

@Composable
internal fun StationFieldRow(
    label: String,
    value: String,
    placeholder: String,
    onValueChange: (String) -> Unit
) {
    val colors = LocalRailColors.current
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.6.sp,
            color = colors.textSecondary
        )
        Spacer(modifier = Modifier.height(2.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            Box(modifier = Modifier.weight(1f)) {
                if (value.isEmpty()) {
                    Text(
                        text = placeholder,
                        color = colors.textSecondary.copy(alpha = 0.7f),
                        fontSize = 16.sp
                    )
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    singleLine = true,
                    cursorBrush = SolidColor(colors.accent),
                    textStyle = TextStyle(
                        color = colors.textPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Medium
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            if (value.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .clickable { onValueChange("") },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Wyczyść",
                        tint = colors.textSecondary,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}

@Composable
internal fun SuggestionsList(items: List<StationInfo>, onSelect: (StationInfo) -> Unit) {
    val colors = LocalRailColors.current
    Surface(
        color = colors.cardTonal,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp)
            .heightIn(max = 180.dp)
    ) {
        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
            items.forEachIndexed { idx, st ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSelect(st) }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.LocationOn,
                        contentDescription = null,
                        tint = colors.brandNavy,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = st.name,
                        color = colors.textPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f)
                    )
                    if (st.isMainHub) {
                        Text(
                            text = "Główny",
                            fontSize = 10.sp,
                            color = colors.textSecondary
                        )
                    }
                }
                if (idx < items.lastIndex) {
                    HorizontalDivider(color = colors.hairline.copy(alpha = 0.6f))
                }
            }
        }
    }
}

internal fun isDeparturePastForDate(
    travelDate: String,
    timeStr: String,
    dayOffset: Int = 0,
    nowDate: LocalDate = LocalDate.now(WARSAW_ZONE),
    nowTime: LocalTime = LocalTime.now(WARSAW_ZONE),
    cutoffMinutes: Int = 0
): Boolean {
    val baseDate = try {
        LocalDate.parse(travelDate.trim(), DateTimeFormatter.ISO_LOCAL_DATE)
    } catch (_: Exception) {
        return false
    }
    val effectiveDate = baseDate.plusDays(dayOffset.toLong())
    val parts = timeStr.trim().split(":")
    if (parts.size < 2) {
        return effectiveDate.isBefore(nowDate)
    }
    val hh = parts[0].toIntOrNull() ?: return effectiveDate.isBefore(nowDate)
    val mm = parts[1].toIntOrNull() ?: return effectiveDate.isBefore(nowDate)
    if (hh !in 0..23 || mm !in 0..59) return effectiveDate.isBefore(nowDate)
    val depDateTime = LocalDateTime.of(effectiveDate, LocalTime.of(hh, mm))
    val cutoffDateTime = LocalDateTime.of(nowDate, nowTime).plusMinutes(cutoffMinutes.toLong())
    return depDateTime.isBefore(cutoffDateTime)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BoardingPassTrainCard(
    train: TrainConnection,
    travelDate: String,
    nowDate: LocalDate,
    nowTime: LocalTime,
    enabled: Boolean,
    stops: List<StationStop>,
    isLoadingStops: Boolean,
    stopsError: String?,
    selectedStartStop: StationStop?,
    onExpandStops: () -> Unit,
    onRefreshStops: () -> Unit,
    onSelectStartStop: (StationStop) -> Unit,
    onAutoShiftScan: (StationStop) -> Unit,
    onShowStartStopInfo: () -> Unit,
    onClick: () -> Unit
) {
    val colors = LocalRailColors.current
    var expanded by remember(train.trainNumber, train.departure) { mutableStateOf(false) }
    val hasChanges = train.changes > 0
    val delayMin = train.delayMinutes?.takeIf { it > 0 }
    val delayedDeparture = remember(train.departure, delayMin) {
        if (delayMin != null && train.departure.isNotBlank()) {
            RouteHelpers.addMinutesToTime(train.departure, delayMin)
        } else null
    }
    val isOriginDeparted = isDeparturePastForDate(
        travelDate, train.departure, 0, nowDate, nowTime, EIC_SALES_CUTOFF_MINUTES
    )
    val isOriginStrictlyPast = isDeparturePastForDate(
        travelDate, train.departure, 0, nowDate, nowTime, 0
    )
    val isEffectiveDeparted = if (selectedStartStop != null) {
        val selTime = selectedStartStop.departureTime.ifBlank { selectedStartStop.arrivalTime }
        isDeparturePastForDate(
            travelDate, selTime, selectedStartStop.dayOffset, nowDate, nowTime, EIC_SALES_CUTOFF_MINUTES
        )
    } else {
        isOriginDeparted
    }
    val isOriginDelayedStillWaiting = isOriginDeparted && delayMin != null && !isDeparturePastForDate(
        travelDate, train.departure, 0, nowDate, nowTime, -delayMin
    )
    val effectiveStopTime = selectedStartStop?.let {
        it.departureTime.ifBlank { it.arrivalTime }
    } ?: train.departure
    val effectiveStopDayOffset = selectedStartStop?.dayOffset ?: 0
    val isDelayedStillWaiting = isEffectiveDeparted && delayMin != null && !isDeparturePastForDate(
        travelDate, effectiveStopTime, effectiveStopDayOffset, nowDate, nowTime, -delayMin
    )
    val arrivalDayOffset = remember(train.departure, train.arrival) {
        val dMin = RouteHelpers.timeToMinutes(train.departure)
        val aMin = RouteHelpers.timeToMinutes(train.arrival)
        if (dMin >= 0 && aMin >= 0 && aMin < dMin) 1 else 0
    }
    val isArrivalStillInFuture = train.arrival.isNotBlank() && !isDeparturePastForDate(
        travelDate, train.arrival, arrivalDayOffset, nowDate, nowTime, -(delayMin ?: 0)
    )
    val isPhysicallyStillRunning = isOriginDelayedStillWaiting || isArrivalStillInFuture
    val firstSellableStop = remember(stops, travelDate, nowDate, nowTime) {
        if (stops.size < 2) null
        else stops.dropLast(1).firstOrNull { st ->
            val tLbl = st.departureTime.ifBlank { st.arrivalTime }
            !isDeparturePastForDate(
                travelDate, tLbl, st.dayOffset, nowDate, nowTime, EIC_SALES_CUTOFF_MINUTES
            )
        }
    }
    val canScan = enabled && !hasChanges && (!isEffectiveDeparted || isPhysicallyStillRunning)
    val isInTransitScan = !hasChanges && isEffectiveDeparted && isPhysicallyStillRunning && !isDelayedStillWaiting
    val isAmberScanButton = isDelayedStillWaiting || isInTransitScan
    val brand = train.trainNumber.trim().split(Regex("\\s+")).firstOrNull()?.uppercase().orEmpty()
    val (badgeBg, badgeFg) = when (brand) {
        "EIP" -> Color(0xFFFEF3C7) to Color(0xFF92400E)
        "EIC" -> Color(0xFFE0E7FF) to Color(0xFF3730A3)
        "TLK" -> Color(0xFFCCFBF1) to Color(0xFF115E59)
        else -> colors.cardTonal to colors.brandNavy
    }

    Surface(
        color = colors.card,
        shape = RoundedCornerShape(18.dp),
        shadowElevation = if (colors.isDark) 0.dp else 1.5.dp,
        border = if (colors.isDark) BorderStroke(1.dp, colors.hairline) else null,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = canScan) { onClick() }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Surface(color = badgeBg, shape = RoundedCornerShape(6.dp)) {
                            Text(
                                text = brand.ifEmpty { "IC" },
                                color = badgeFg,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                            )
                        }
                        Text(
                            text = train.trainNumber,
                            color = if (isEffectiveDeparted || hasChanges) colors.textSecondary else colors.textPrimary,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 14.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Text(
                        text = when {
                            hasChanges -> SeatOptimizer.formatTransfersPl(train.changes)
                            isDelayedStillWaiting -> "Przed odjazdem"
                            isInTransitScan -> "W trasie (skan GRM)"
                            isEffectiveDeparted && !isPhysicallyStillRunning -> "Zakończył bieg"
                            isEffectiveDeparted && isOriginStrictlyPast -> "Odjechał"
                            isEffectiveDeparted -> "Sprzedaż zamknięta (<5 min)"
                            delayMin != null -> "Opóźniony"
                            else -> "Bezpośredni"
                        },
                        color = when {
                            hasChanges -> colors.corridorAmber
                            isEffectiveDeparted && !isPhysicallyStillRunning -> colors.textSecondary
                            isEffectiveDeparted || delayMin != null -> colors.corridorAmber
                            else -> colors.seatEmerald
                        },
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        softWrap = false
                    )
                }

                if (delayMin != null && !delayedDeparture.isNullOrBlank()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Surface(
                            color = colors.corridorAmberContainer,
                            shape = RoundedCornerShape(7.dp),
                            border = BorderStroke(1.dp, colors.corridorAmber.copy(alpha = 0.45f))
                        ) {
                            Text(
                                text = "+$delayMin min -> $delayedDeparture",
                                color = colors.corridorAmber,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                            )
                        }
                        if (isDelayedStillWaiting) {
                            Text(
                                text = "wciąż przed odjazdem",
                                color = colors.textSecondary,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                val clockFontSize = if (isAmberScanButton) 20.sp else 22.sp
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = train.departure.ifBlank { "--:--" },
                        maxLines = 1,
                        softWrap = false,
                        style = TextStyle(
                            fontSize = clockFontSize,
                            fontWeight = FontWeight.Bold,
                            fontFeatureSettings = "tnum",
                            color = if (isOriginDeparted || hasChanges) colors.textSecondary else colors.textPrimary,
                            textDecoration = if (isOriginDeparted) TextDecoration.LineThrough else TextDecoration.None
                        )
                    )

                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = if (isAmberScanButton) 8.dp else 12.dp)
                    ) {
                        if (train.duration.isNotBlank()) {
                            Text(
                                text = formatDurationCompact(train.duration),
                                fontSize = 11.sp,
                                color = colors.textSecondary,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(modifier = Modifier.height(3.dp))
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(1.5.dp)
                                .background(colors.hairline)
                        )
                    }

                    Text(
                        text = train.arrival.ifBlank { "--:--" },
                        maxLines = 1,
                        softWrap = false,
                        style = TextStyle(
                            fontSize = clockFontSize,
                            fontWeight = FontWeight.Bold,
                            fontFeatureSettings = "tnum",
                            color = if (isEffectiveDeparted || hasChanges) colors.textSecondary else colors.textPrimary
                        )
                    )

                    Spacer(modifier = Modifier.width(if (isAmberScanButton) 8.dp else 12.dp))

                    Surface(
                        color = when {
                            !canScan -> colors.cardTonal
                            isAmberScanButton -> colors.corridorAmberContainer
                            else -> colors.accentContainer
                        },
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(
                                horizontal = if (isAmberScanButton) 9.dp else 10.dp,
                                vertical = 6.dp
                            ),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = when {
                                    hasChanges -> "Niedostępne"
                                    isDelayedStillWaiting -> "Skanuj (opóźn.)"
                                    isInTransitScan -> "Skanuj w trasie"
                                    else -> "Skanuj"
                                },
                                color = when {
                                    !canScan -> colors.textSecondary
                                    isAmberScanButton -> colors.corridorAmber
                                    else -> colors.accent
                                },
                                fontWeight = FontWeight.SemiBold,
                                fontSize = if (isAmberScanButton) 11.5.sp else 12.sp,
                                maxLines = 1,
                                softWrap = false,
                                textDecoration = if (!hasChanges && !canScan && isEffectiveDeparted) TextDecoration.LineThrough else TextDecoration.None
                            )
                            if (canScan) {
                                Spacer(modifier = Modifier.width(3.dp))
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                                    contentDescription = null,
                                    tint = if (isAmberScanButton) colors.corridorAmber else colors.accent,
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                        }
                    }
                }

                if (hasChanges) {
                    Surface(
                        color = colors.corridorAmberContainer,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, colors.corridorAmber.copy(alpha = 0.35f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "Wymaga przesiadki (skan dostępny tylko dla bezpośrednich)",
                            color = colors.corridorAmber,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                }

                // 1-tap Auto-Shift suggestion only while train is still physically running
                // (never on finished trains that already reached destination hours ago).
                val canAutoShift = !hasChanges &&
                    isOriginDeparted &&
                    isPhysicallyStillRunning &&
                    selectedStartStop == null &&
                    (stops.size < 2 || firstSellableStop != null)
                if (canAutoShift) {
                    val autoShiftEnabled = enabled && !isLoadingStops
                    Surface(
                        onClick = {
                            if (firstSellableStop != null) {
                                onAutoShiftScan(firstSellableStop)
                            } else {
                                expanded = true
                                onExpandStops()
                            }
                        },
                        enabled = autoShiftEnabled,
                        color = colors.accentContainer,
                        shape = RoundedCornerShape(11.dp),
                        border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.5f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = if (firstSellableStop != null) {
                                        val stTime = firstSellableStop.departureTime.ifBlank { firstSellableStop.arrivalTime }
                                        "Skanuj od najbliższej sprzedawalnej stacji: ${firstSellableStop.name}" +
                                            (if (stTime.isNotBlank()) " ($stTime)" else "")
                                    } else {
                                        "Skanuj od najbliższej sprzedawalnej stacji"
                                    },
                                    color = colors.accent,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = when {
                                        isDelayedStillWaiting ->
                                            "Opóźnienie +$delayMin min · e-IC zamyka sprzedaż 5 min przed planowym odjazdem — użyj „Skanuj (opóźn.)” powyżej lub wybierz stację z trasy poniżej."
                                        isInTransitScan ->
                                            "Możesz też kliknąć „Skanuj w trasie” powyżej (podgląd GRM), a do zakupu biletu wybrać stację z tego kafelka lub z trasy poniżej."
                                        else ->
                                            "e-IC zamyka sprzedaż 5 min przed odjazdem — wybierz najbliższą stację na trasie poniżej."
                                    },
                                    color = colors.textSecondary,
                                    fontSize = 10.5.sp
                                )
                            }
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                                contentDescription = null,
                                tint = colors.accent,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }

            if (!hasChanges) {
            HorizontalDivider(color = colors.hairline.copy(alpha = 0.6f))

            val highlightStopPicker = isEffectiveDeparted && isPhysicallyStillRunning
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(if (highlightStopPicker) colors.accentContainer.copy(alpha = 0.55f) else Color.Transparent)
                    .clickable(enabled = enabled) {
                        val next = !expanded
                        expanded = next
                        if (next) onExpandStops()
                    }
                    .padding(horizontal = 16.dp, vertical = 9.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = when {
                        selectedStartStop != null && !isEffectiveDeparted ->
                            "Skanuj od: ${selectedStartStop.name} (zmień)"
                        selectedStartStop != null ->
                            "Skanuj od: ${selectedStartStop.name} (GRM · zmień)"
                        expanded ->
                            "Zwiń trasę i listę stacji"
                        highlightStopPicker ->
                            "Sprzedaż zamknięta — wybierz stację na trasie"
                        isEffectiveDeparted && !isPhysicallyStillRunning ->
                            "Pokaż trasę (pociąg już dotarł)"
                        else ->
                            "Pokaż trasę i wybierz stację startową"
                    },
                    fontSize = 11.sp,
                    fontWeight = if (selectedStartStop != null || highlightStopPicker) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (selectedStartStop != null || highlightStopPicker) colors.accent else colors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = if (expanded) "Zwiń trasę" else "Rozwiń trasę",
                    tint = if (highlightStopPicker) colors.accent else colors.textSecondary,
                    modifier = Modifier.size(18.dp)
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.cardTonal.copy(alpha = 0.5f))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Od której stacji skanować?",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.textPrimary
                        )
                        IconButton(
                            onClick = onShowStartStopInfo,
                            modifier = Modifier.size(26.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Info,
                                contentDescription = "Informacja o wyborze stacji",
                                tint = colors.textSecondary,
                                modifier = Modifier.size(15.dp)
                            )
                        }
                    }

                    when {
                        isLoadingStops -> {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    color = colors.accent,
                                    strokeWidth = 2.dp
                                )
                                Text(
                                    text = "Pobieranie przystanków...",
                                    fontSize = 12.sp,
                                    color = colors.textSecondary
                                )
                            }
                        }
                        stopsError != null -> {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = stopsError,
                                    fontSize = 12.sp,
                                    color = colors.errorRed
                                )
                                Surface(
                                    onClick = onRefreshStops,
                                    color = colors.card,
                                    shape = RoundedCornerShape(9.dp),
                                    border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.5f))
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Refresh,
                                            contentDescription = null,
                                            tint = colors.accent,
                                            modifier = Modifier.size(14.dp)
                                        )
                                        Text(
                                            text = "Odśwież trasę",
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = colors.accent
                                        )
                                    }
                                }
                            }
                        }
                        stops.size >= 2 -> {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                val selectableStops = stops.dropLast(1)
                                val firstUpcomingIdx = selectableStops.indexOfFirst { st ->
                                    val tLbl = st.departureTime.ifBlank { st.arrivalTime }
                                    !isDeparturePastForDate(
                                        travelDate, tLbl, st.dayOffset, nowDate, nowTime, EIC_SALES_CUTOFF_MINUTES
                                    )
                                }
                                selectableStops.forEachIndexed { idx, stop ->
                                    val timeLabel = stop.departureTime.ifBlank { stop.arrivalTime }
                                    val isPastStop = isDeparturePastForDate(
                                        travelDate, timeLabel, stop.dayOffset, nowDate, nowTime, EIC_SALES_CUTOFF_MINUTES
                                    )
                                    val stopClickable = !isPastStop || isPhysicallyStillRunning
                                    val isSel = stopClickable &&
                                        selectedStartStop != null &&
                                        selectedStartStop.seq == stop.seq &&
                                        selectedStartStop.name == stop.name
                                    val isFirstUpcomingHighlight = isOriginDeparted &&
                                        selectedStartStop == null &&
                                        idx == firstUpcomingIdx
                                    Surface(
                                        onClick = { if (stopClickable) onSelectStartStop(stop) },
                                        enabled = stopClickable,
                                        color = when {
                                            isSel -> colors.accent
                                            isFirstUpcomingHighlight -> colors.accentContainer
                                            isPastStop && isPhysicallyStillRunning -> colors.corridorAmberContainer.copy(alpha = 0.65f)
                                            isPastStop -> colors.cardTonal.copy(alpha = 0.7f)
                                            else -> colors.card
                                        },
                                        shape = RoundedCornerShape(10.dp),
                                        border = BorderStroke(
                                            1.dp,
                                            when {
                                                isSel || isFirstUpcomingHighlight -> colors.accent
                                                isPastStop && isPhysicallyStillRunning -> colors.corridorAmber.copy(alpha = 0.45f)
                                                isPastStop -> colors.hairline.copy(alpha = 0.5f)
                                                else -> colors.hairline
                                            }
                                        )
                                    ) {
                                        Text(
                                            text = if (timeLabel.isNotBlank()) "${stop.name} $timeLabel" else stop.name,
                                            fontSize = 11.sp,
                                            fontWeight = if (isSel || isFirstUpcomingHighlight) FontWeight.Bold else FontWeight.Medium,
                                            color = when {
                                                isSel -> Color.White
                                                isFirstUpcomingHighlight -> colors.accent
                                                isPastStop && isPhysicallyStillRunning -> colors.corridorAmber
                                                isPastStop -> colors.textSecondary.copy(alpha = 0.65f)
                                                else -> colors.textPrimary
                                            },
                                            textDecoration = if (isPastStop && !isPhysicallyStillRunning) TextDecoration.LineThrough else TextDecoration.None,
                                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)
                                        )
                                    }
                                }
                                Surface(
                                    color = colors.cardTonal,
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Text(
                                        text = "Cel: ${stops.last().name}",
                                        fontSize = 11.sp,
                                        color = colors.textSecondary,
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
            } // end if (!hasChanges)
        }
    }
}

fun formatDatePl(isoDate: String): String {
    return try {
        val dt = LocalDate.parse(isoDate.trim(), DateTimeFormatter.ISO_LOCAL_DATE)
        val formatter = DateTimeFormatter.ofPattern("d MMM, EEE", Locale("pl", "PL"))
        dt.format(formatter)
    } catch (_: Exception) {
        isoDate
    }
}

private fun formatDurationCompact(raw: String): String {
    val parts = raw.trim().split(":")
    if (parts.size == 2) {
        val h = parts[0].toIntOrNull()
        val m = parts[1].toIntOrNull()
        if (h != null && m != null) {
            return if (h > 0) "${h}h ${m}m" else "${m} min"
        }
    }
    return raw
}

internal fun shouldShowReopenableScanBanner(scan: ScanProgressState): Boolean =
    scan.isRunning ||
        scan.strategies.isNotEmpty() ||
        scan.availabilityMap != null ||
        scan.error != null

@Composable
internal fun BuyCoffeeTopBarAction(onClick: () -> Unit) {
    val colors = LocalRailColors.current
    IconButton(
        onClick = onClick,
        modifier = Modifier.size(48.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(11.dp),
            color = colors.accentContainer,
            border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.35f)),
            modifier = Modifier.size(36.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Default.LocalCafe,
                    contentDescription = "Wesprzyj autora (BuyCoffee)",
                    tint = colors.accent,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SeatFilterChipsSection(
    filters: SeatFilterPrefs,
    onFiltersChange: (SeatFilterPrefs) -> Unit
) {
    val colors = LocalRailColors.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = "Dodatkowe typy miejsc (zwykłe i strefa ciszy zawsze priorytetowe)",
            fontSize = 12.sp,
            color = colors.textSecondary
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            val options = listOf(
                Triple("Miejsce z rowerem", filters.allowBike) { on: Boolean -> filters.copy(allowBike = on) },
                Triple("Kobieta w ciąży", filters.allowPregnant) { on: Boolean -> filters.copy(allowPregnant = on) },
                Triple("Osoba z dzieckiem (do lat 6)", filters.allowChild) { on: Boolean -> filters.copy(allowChild = on) },
                Triple("Senior", filters.allowElderly) { on: Boolean -> filters.copy(allowElderly = on) },
                Triple("Niepełnosprawność (bez wózka)", filters.allowPrmAssist) { on: Boolean -> filters.copy(allowPrmAssist = on) },
                Triple("Osoba na wózku", filters.allowWheelchair) { on: Boolean -> filters.copy(allowWheelchair = on) }
            )
            options.forEach { (label, selected, updater) ->
                FilterChip(
                    selected = selected,
                    onClick = { onFiltersChange(updater(!selected)) },
                    label = { Text(label, fontSize = 12.sp) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = colors.brandNavy,
                        selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                        containerColor = colors.cardTonal,
                        labelColor = colors.textSecondary
                    ),
                    border = FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = selected,
                        borderColor = colors.hairline
                    )
                )
            }
        }
    }
}
