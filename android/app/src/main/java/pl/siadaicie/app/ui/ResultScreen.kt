package pl.siadaicie.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.ViewGroup
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Accessible
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.DirectionsBike
import androidx.compose.material.icons.automirrored.filled.DirectionsWalk
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.AccessibilityNew
import androidx.compose.material.icons.filled.AirlineSeatReclineNormal
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ChildFriendly
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Elderly
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PregnantWoman
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import pl.siadaicie.app.domain.FullTrainAvailabilityMap
import pl.siadaicie.app.domain.SeatFilterPrefs
import pl.siadaicie.app.optimizer.GroupMode
import pl.siadaicie.app.optimizer.OptimizationProfile
import pl.siadaicie.app.optimizer.OptimizationStrategy
import pl.siadaicie.app.optimizer.PathStep
import pl.siadaicie.app.optimizer.SeatOptimizer
import pl.siadaicie.app.scraper.GrmParser
import pl.siadaicie.app.service.ScanProgressState

internal fun copySeatToClipboard(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText("SiadaICie", text))
    Toast.makeText(context, "Skopiowano: $text", Toast.LENGTH_SHORT).show()
}

private fun formatStepCopyLabel(step: PathStep): String? {
    if (step.isStanding || step.seatNo.startsWith("AUTO") || step.carriageNo <= 0) return null
    return when {
        step.seatNo.startsWith("W") && step.groupSeats.isNotEmpty() -> step.seatNo
        step.groupSeats.size >= 2 -> "Wagon ${step.carriageNo}, miejsca ${step.seatNo}"
        else -> "Wagon ${step.carriageNo}, miejsce ${step.seatNo}"
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ResultScreen(
    ui: SearchUiState,
    scan: ScanProgressState,
    onBack: () -> Unit,
    onCancelScan: () -> Unit,
    onRetryScan: () -> Unit,
    onForceFullScan: () -> Unit,
    onProfileChange: (OptimizationProfile) -> Unit,
    onPassengerCountChange: (Int) -> Unit,
    onGroupModeChange: (GroupMode) -> Unit,
    onSeatFiltersChange: (SeatFilterPrefs) -> Unit,
    onSelectStrategy: (Int) -> Unit,
    onOpenBooking: (String) -> Unit,
    onOpenSupport: () -> Unit
) {
    val colors = LocalRailColors.current
    val context = LocalContext.current
    val isNoSeatmap = scan.noSeatmapMode || (scan.availabilityMap?.noSeatmapMode == true)
    val fullRouteStandingStatus = scan.fullRouteStandingStatus ?: scan.availabilityMap?.fullRouteStandingStatus
    var showLogs by remember { mutableStateOf(false) }
    var showResultFilters by remember { mutableStateOf(false) }
    var showSeatGrid by remember { mutableStateOf(false) }
    var seatGridInitialTab by remember { mutableStateOf("gantt") }
    var seatGridInitialCarriage by remember { mutableStateOf<String?>(null) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    val activeStrategyForSticky = if (!scan.isRunning && scan.strategies.isNotEmpty()) {
        scan.strategies[ui.selectedStrategyIdx.coerceIn(0, scan.strategies.lastIndex)]
    } else null
    val stickyDirectStep = remember(activeStrategyForSticky) {
        val strat = activeStrategyForSticky ?: return@remember null
        if (strat.totalStandingMin > 0) return@remember null
        val seated = strat.steps.filter { !it.isStanding }
        if (seated.size == 1 && !seated.first().bookingUrl.isNullOrBlank()) seated.first() else null
    }

    LaunchedEffect(scan.loadedFromHistoryAtMs) {
        if (scan.loadedFromHistoryAtMs != null) {
            nowMs = System.currentTimeMillis()
            while (true) {
                delay(30_000L)
                nowMs = System.currentTimeMillis()
            }
        }
    }

    Scaffold(
        containerColor = colors.canvas,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = colors.card,
                    titleContentColor = colors.textPrimary
                ),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Powrót",
                            tint = colors.textPrimary
                        )
                    }
                },
                title = {
                    val headerFrom = scan.fromStation.ifBlank { ui.fromQuery }
                    val headerTo = scan.toStation.ifBlank { ui.toQuery }
                    val headerDate = scan.travelDate.ifBlank { ui.travelDate }
                    Column {
                        Text(
                            text = "$headerFrom -> $headerTo",
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val trainTitle = scan.trainNumber.ifBlank { ui.lastScannedTrain?.trainNumber.orEmpty() }
                        Text(
                            text = "$trainTitle • ${formatDatePl(headerDate)} • Klasa ${scan.ticketClass}",
                            fontSize = 12.sp,
                            color = colors.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                },
                actions = {
                    BuyCoffeeTopBarAction(onClick = onOpenSupport)
                }
            )
        },
        bottomBar = {
            if (stickyDirectStep != null && !stickyDirectStep.bookingUrl.isNullOrBlank()) {
                val copyText = formatStepCopyLabel(stickyDirectStep)
                val seatSummary = when {
                    stickyDirectStep.seatNo.startsWith("AUTO") -> "Przydział automatyczny e-IC"
                    stickyDirectStep.seatNo.startsWith("W") && stickyDirectStep.groupSeats.isNotEmpty() -> stickyDirectStep.seatNo
                    else -> "Wag. ${stickyDirectStep.carriageNo} · m. ${stickyDirectStep.seatNo}"
                }
                Surface(
                    color = colors.card,
                    tonalElevation = 2.dp,
                    shadowElevation = 6.dp,
                    border = BorderStroke(1.dp, colors.hairline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = seatSummary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                color = colors.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "1 bilet · cała trasa na siedząco",
                                fontSize = 11.sp,
                                color = colors.seatEmerald,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (copyText != null) {
                            Surface(
                                onClick = { copySeatToClipboard(context, copyText) },
                                color = colors.cardTonal,
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, colors.hairline),
                                modifier = Modifier.size(40.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Default.ContentCopy,
                                        contentDescription = "Kopiuj numer wagonu i miejsca",
                                        tint = colors.textPrimary,
                                        modifier = Modifier.size(17.dp)
                                    )
                                }
                            }
                        }
                        Button(
                            onClick = { onOpenBooking(stickyDirectStep.bookingUrl) },
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colors.brandNavy,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            ),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                            modifier = Modifier.height(40.dp)
                        ) {
                            Text("Kup na e-IC", fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                            Spacer(modifier = Modifier.width(5.dp))
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                }
            }
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = padding.calculateTopPadding()),
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = 12.dp,
                bottom = padding.calculateBottomPadding() + 16.dp
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (scan.isRunning) {
                item(key = "scanning_card") {
                    Surface(
                        color = colors.card,
                        shape = RoundedCornerShape(24.dp),
                        shadowElevation = if (colors.isDark) 0.dp else 2.dp,
                        border = if (colors.isDark) BorderStroke(1.dp, colors.hairline) else null,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.Bottom
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Sprawdzanie wolnych miejsc",
                                        fontSize = 13.sp,
                                        color = colors.textSecondary,
                                        fontWeight = FontWeight.Medium
                                    )
                                    Text(
                                        text = scan.trainNumber,
                                        fontSize = 20.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = colors.textPrimary
                                    )
                                }
                                Text(
                                    text = "${scan.progress}%",
                                    style = TextStyle(
                                        fontSize = 28.sp,
                                        fontWeight = FontWeight.Bold,
                                        fontFeatureSettings = "tnum",
                                        color = colors.accent
                                    )
                                )
                            }

                            LinearProgressIndicator(
                                progress = { (scan.progress / 100f).coerceIn(0f, 1f) },
                                color = colors.accent,
                                trackColor = colors.cardTonal,
                                strokeCap = StrokeCap.Round,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(8.dp)
                            )

                            Text(
                                text = scan.statusMessage.ifBlank { "Łączenie z systemem rezerwacyjnym..." },
                                color = colors.textPrimary,
                                fontSize = 14.sp
                            )

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(colors.cardTonal.copy(alpha = 0.65f))
                                    .padding(horizontal = 10.dp, vertical = 8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Info,
                                    contentDescription = null,
                                    tint = colors.textSecondary,
                                    modifier = Modifier.size(15.dp)
                                )
                                Text(
                                    text = "Możesz wyjść z aplikacji — skanowanie będzie trwać w tle.",
                                    color = colors.textSecondary,
                                    fontSize = 12.sp,
                                    lineHeight = 16.sp
                                )
                            }

                            Surface(
                                color = colors.cardTonal,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { showLogs = !showLogs }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "Dziennik skanowania (${scan.logs.size})",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = colors.textSecondary
                                    )
                                    Icon(
                                        imageVector = if (showLogs) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                        contentDescription = null,
                                        tint = colors.textSecondary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }

                            AnimatedVisibility(visible = showLogs) {
                                Surface(
                                    color = colors.canvas,
                                    shape = RoundedCornerShape(12.dp),
                                    border = BorderStroke(1.dp, colors.hairline),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 180.dp)
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .verticalScroll(rememberScrollState())
                                            .padding(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(3.dp)
                                    ) {
                                        for (line in scan.logs) {
                                            Text(line, color = colors.textSecondary, fontSize = 11.sp)
                                        }
                                    }
                                }
                            }

                            val debugWv = if (ui.debugWebViewEnabled) scan.debugWebView else null
                            if (debugWv != null) {
                                Text(
                                    text = "Podgląd diagnostyczny WebView",
                                    fontSize = 12.sp,
                                    color = colors.textSecondary,
                                    fontWeight = FontWeight.Medium
                                )
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(250.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .border(1.dp, colors.hairline, RoundedCornerShape(12.dp))
                                ) {
                                    AndroidView(
                                        factory = {
                                            (debugWv.parent as? ViewGroup)?.removeView(debugWv)
                                            debugWv
                                        },
                                        modifier = Modifier.fillMaxSize()
                                    )
                                }
                            }

                            OutlinedButton(
                                onClick = onCancelScan,
                                shape = RoundedCornerShape(14.dp),
                                border = BorderStroke(1.dp, colors.errorRed.copy(alpha = 0.5f)),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(46.dp)
                            ) {
                                Text("Anuluj skanowanie", color = colors.errorRed, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }

            if (!scan.isRunning && scan.error != null) {
                item(key = "error_card") {
                    Surface(
                        color = colors.errorContainer,
                        shape = RoundedCornerShape(22.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Default.ErrorOutline,
                                    contentDescription = null,
                                    tint = colors.errorRed,
                                    modifier = Modifier.size(22.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "Nie udało się dokończyć skanu",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 16.sp,
                                    color = colors.errorRed
                                )
                            }
                            Text(
                                text = scan.error,
                                fontSize = 14.sp,
                                color = colors.textPrimary
                            )
                            if (scan.logs.isNotEmpty()) {
                                Surface(
                                    color = colors.card.copy(alpha = 0.7f),
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { showLogs = !showLogs }
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = "Dziennik skanowania (${scan.logs.size})",
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = colors.textSecondary
                                        )
                                        Icon(
                                            imageVector = if (showLogs) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                            contentDescription = null,
                                            tint = colors.textSecondary,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                                AnimatedVisibility(visible = showLogs) {
                                    Surface(
                                        color = colors.canvas,
                                        shape = RoundedCornerShape(12.dp),
                                        border = BorderStroke(1.dp, colors.hairline),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(max = 180.dp)
                                    ) {
                                        Column(
                                            modifier = Modifier
                                                .verticalScroll(rememberScrollState())
                                                .padding(10.dp),
                                            verticalArrangement = Arrangement.spacedBy(3.dp)
                                        ) {
                                            for (line in scan.logs) {
                                                Text(line, color = colors.textSecondary, fontSize = 11.sp)
                                            }
                                        }
                                    }
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Button(
                                    onClick = onRetryScan,
                                    colors = ButtonDefaults.buttonColors(containerColor = colors.accent),
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Ponów")
                                }
                                OutlinedButton(
                                    onClick = onBack,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Wróć do listy", color = colors.textPrimary)
                                }
                            }
                        }
                    }
                }
            }

            if (!scan.isRunning && scan.error == null && scan.strategies.isEmpty()) {
                item(key = "empty_fallback") {
                    Surface(
                        color = colors.card,
                        shape = RoundedCornerShape(22.dp),
                        border = BorderStroke(1.dp, colors.hairline),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                text = "Brak gotowych wariantów do wyświetlenia",
                                fontWeight = FontWeight.Bold,
                                fontSize = 16.sp,
                                color = colors.textPrimary
                            )
                            Text(
                                text = scan.statusMessage.ifBlank {
                                    "Skanowanie nie zwróciło żadnego wariantu z miejscem siedzącym lub zostało przerwane."
                                },
                                fontSize = 14.sp,
                                color = colors.textSecondary
                            )
                            val isEipEmpty = Regex("^EIP\\b", RegexOption.IGNORE_CASE)
                                .containsMatchIn(scan.trainNumber.trim())
                            val isOverbookedFull = fullRouteStandingStatus == "OVERBOOKED"
                            val isSpecialOnlyFull = fullRouteStandingStatus == "SPECIAL_ONLY"
                            val hasAltClass1 = scan.ticketClass == 2 &&
                                (scan.alternateClassAvailable || scan.availabilityMap?.alternateClassAvailable == true)
                            if (hasAltClass1) {
                                Surface(
                                    color = colors.seatEmeraldContainer,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = "Brak biletów w Klasie 2 — dostępne są wyłącznie bilety w Klasie 1.",
                                        color = colors.seatEmerald,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)
                                    )
                                }
                            }
                            if (isOverbookedFull && !isEipEmpty) {
                                Surface(
                                    color = colors.errorContainer,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = "PKP Intercity zablokowało sprzedaż w wybranej klasie (brak miejsc siedzących i stojących). Sprawdź 1. klasę lub inny pociąg.",
                                        color = colors.errorRed,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)
                                    )
                                }
                            } else if (isSpecialOnlyFull && !isEipEmpty) {
                                Surface(
                                    color = colors.corridorAmberContainer,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = "Na całej trasie e-IC nie sprzedaje zwykłych biletów ani biletów bez gwarancji — dostępne są wyłącznie miejsca specjalne (dla uprawnionych) lub 1. klasa.",
                                        color = colors.corridorAmber,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)
                                    )
                                }
                                if (!scan.fullRouteBookingUrl.isNullOrBlank()) {
                                    OutlinedButton(
                                        onClick = { onOpenBooking(scan.fullRouteBookingUrl) },
                                        shape = RoundedCornerShape(12.dp),
                                        border = BorderStroke(1.dp, colors.corridorAmber.copy(alpha = 0.7f)),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(
                                            text = "Sprawdź miejsca specjalne / 1. klasę (e-IC)",
                                            color = colors.corridorAmber,
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 13.sp
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                            contentDescription = null,
                                            tint = colors.corridorAmber,
                                            modifier = Modifier.size(15.dp)
                                        )
                                    }
                                }
                            } else if (scan.strategies.isEmpty() && !isEipEmpty && !scan.fullRouteBookingUrl.isNullOrBlank()) {
                                OutlinedButton(
                                    onClick = { onOpenBooking(scan.fullRouteBookingUrl) },
                                    shape = RoundedCornerShape(12.dp),
                                    border = BorderStroke(1.dp, colors.corridorAmber.copy(alpha = 0.7f)),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = "Sprawdź bilet bez gwarancji w e-IC",
                                        color = colors.corridorAmber,
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 13.sp
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                        contentDescription = null,
                                        tint = colors.corridorAmber,
                                        modifier = Modifier.size(15.dp)
                                    )
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Button(
                                    onClick = onRetryScan,
                                    colors = ButtonDefaults.buttonColors(containerColor = colors.accent),
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Ponów")
                                }
                                OutlinedButton(
                                    onClick = onBack,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("Wróć do listy", color = colors.textPrimary)
                                }
                            }
                        }
                    }
                }
            }

            if (!scan.isRunning && isNoSeatmap) {
                item(key = "no_seatmap_banner") {
                    Surface(
                        color = colors.cardTonal,
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, colors.brandNavy.copy(alpha = 0.28f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Icon(
                                imageVector = Icons.Default.Info,
                                contentDescription = null,
                                tint = colors.brandNavy,
                                modifier = Modifier
                                    .padding(top = 2.dp)
                                    .size(18.dp)
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(
                                    text = "Pociąg bez schematu miejsc (przydział automatyczny)",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    color = colors.textPrimary
                                )
                                Text(
                                    text = "Ten pociąg nie ma graficznej mapy miejsc w e-IC. System sprawdził odcinki bez blokowania biletów i znalazł najdłuższe fragmenty z gwarantowanym miejscem siedzącym.",
                                    fontSize = 12.sp,
                                    lineHeight = 16.sp,
                                    color = colors.textSecondary
                                )
                            }
                        }
                    }
                }
            }

            if (!scan.isRunning && scan.loadedFromHistoryAtMs != null) {
                item(key = "history_expiry_strip") {
                    Surface(
                        color = colors.cardTonal,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, colors.hairline),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 9.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Wynik z historii • ${formatHistoryRemainingPl(scan.loadedFromHistoryAtMs, nowMs)}",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = colors.textPrimary
                                )
                                Text(
                                    text = "Dostępność ostatnich miejsc może się szybko zmienić",
                                    fontSize = 11.sp,
                                    color = colors.textSecondary
                                )
                            }
                            if (ui.lastScannedTrain != null) {
                                androidx.compose.material3.TextButton(onClick = onRetryScan) {
                                    Icon(
                                        imageVector = Icons.Default.Refresh,
                                        contentDescription = null,
                                        tint = colors.accent,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        text = "Skanuj ponownie",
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

            if (!scan.isRunning && !isNoSeatmap && !scan.bikeSuggestion.isNullOrBlank() && !ui.seatFilters.allowBike) {
                item(key = "bike_suggestion_banner") {
                    Surface(
                        color = colors.seatEmeraldContainer,
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, colors.seatEmerald.copy(alpha = 0.35f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 11.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.DirectionsBike,
                                contentDescription = null,
                                tint = colors.seatEmerald,
                                modifier = Modifier.size(20.dp)
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    text = "Podpowiedź: włącz filtr Rower",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    color = colors.textPrimary
                                )
                                Text(
                                    text = scan.bikeSuggestion,
                                    fontSize = 12.sp,
                                    lineHeight = 16.sp,
                                    color = colors.textSecondary
                                )
                            }
                            Button(
                                onClick = { onSeatFiltersChange(ui.seatFilters.copy(allowBike = true)) },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = colors.seatEmerald,
                                    contentColor = Color.White
                                ),
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text("Włącz Rower", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }

            if (!scan.isRunning && scan.strategies.isNotEmpty()) {
                val safeIdx = ui.selectedStrategyIdx.coerceIn(0, scan.strategies.lastIndex)
                val selectedStrategy = scan.strategies[safeIdx]
                val isGoldenShot = selectedStrategy.transfersCount == 0 && selectedStrategy.totalStandingMin == 0

                // Hero Summary Banner
                item(key = "hero_summary") {
                    Surface(
                        color = if (isGoldenShot) colors.seatEmeraldContainer else colors.card,
                        shape = RoundedCornerShape(22.dp),
                        shadowElevation = if (colors.isDark || isGoldenShot) 0.dp else 2.dp,
                        border = if (isGoldenShot) {
                            BorderStroke(1.dp, colors.seatEmerald.copy(alpha = 0.35f))
                        } else if (colors.isDark) {
                            BorderStroke(1.dp, colors.hairline)
                        } else null,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.CheckCircle,
                                        contentDescription = null,
                                        tint = if (isGoldenShot) colors.seatEmerald else colors.brandNavy,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = selectedStrategy.title,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 16.sp,
                                        color = colors.textPrimary
                                    )
                                }
                                if (scan.fastPathUsed) {
                                    Surface(
                                        color = colors.seatEmerald.copy(alpha = 0.16f),
                                        shape = RoundedCornerShape(8.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Bolt,
                                                contentDescription = null,
                                                tint = colors.seatEmerald,
                                                modifier = Modifier.size(13.dp)
                                            )
                                            Spacer(modifier = Modifier.width(3.dp))
                                            Text(
                                                text = "Szybki skan",
                                                color = colors.seatEmerald,
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    }
                                }
                            }

                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (selectedStrategy.transfersCount > 0) {
                                    MetricPill(
                                        label = SeatOptimizer.formatTransfersPl(selectedStrategy.transfersCount).replaceFirstChar { it.uppercase() },
                                        fg = colors.textPrimary,
                                        bg = if (isGoldenShot) colors.card.copy(alpha = 0.7f) else colors.cardTonal
                                    )
                                }
                                if (selectedStrategy.totalStandingMin > 0) {
                                    MetricPill(
                                        label = "Stanie: ${selectedStrategy.totalStandingMin} min",
                                        fg = colors.corridorAmber,
                                        bg = colors.corridorAmberContainer
                                    )
                                }
                                val ticketsCount = selectedStrategy.steps.count { !it.isStanding }
                                MetricPill(
                                    label = if (ticketsCount == 1) "1 bilet" else "Biletów: $ticketsCount",
                                    fg = colors.textSecondary,
                                    bg = colors.cardTonal
                                )
                            }

                            if (scan.fastPathUsed && !isNoSeatmap) {
                                HorizontalDivider(
                                    color = if (isGoldenShot) {
                                        colors.seatEmerald.copy(alpha = 0.25f)
                                    } else {
                                        colors.hairline
                                    }
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "Szybki skan — pominięto odcinki pośrednie",
                                        fontSize = 11.sp,
                                        lineHeight = 14.sp,
                                        color = colors.textSecondary,
                                        modifier = Modifier.weight(1f)
                                    )
                                    OutlinedButton(
                                        onClick = onForceFullScan,
                                        shape = RoundedCornerShape(10.dp),
                                        border = BorderStroke(1.dp, colors.brandNavy.copy(alpha = 0.4f)),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                        modifier = Modifier.height(32.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Refresh,
                                            contentDescription = null,
                                            tint = colors.brandNavy,
                                            modifier = Modifier.size(13.dp)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text(
                                            text = "Pełny skan",
                                            color = colors.brandNavy,
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 11.sp,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Compact expandable Filters + Passenger count bar directly below hero summary
                if (scan.availabilityMap != null && !isNoSeatmap) {
                    item(key = "result_filters") {
                        ResultFiltersBar(
                            seatFilters = ui.seatFilters,
                            passengerCount = ui.passengerCount,
                            expanded = showResultFilters,
                            onToggleExpand = { showResultFilters = !showResultFilters },
                            onPassengerCountChange = onPassengerCountChange,
                            onSeatFiltersChange = onSeatFiltersChange
                        )
                    }
                }

                // Optimization profile (shown only when >= 2 profiles yield distinct plans) + group bar + variant switchers
                val visibleProfiles = if (scan.distinctProfiles.size <= 1) {
                    emptyList()
                } else if (ui.profile in scan.distinctProfiles) {
                    scan.distinctProfiles
                } else {
                    scan.distinctProfiles + ui.profile
                }
                val hasSelectorsContent = (!isNoSeatmap && (visibleProfiles.size >= 2 || ui.passengerCount >= 2)) ||
                    scan.strategies.size > 1
                if (hasSelectorsContent) {
                    item(key = "selectors") {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (!isNoSeatmap) {
                                if (visibleProfiles.size >= 2) {
                                    if (scan.fastPathUsed) {
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            val isDefaultMode = ui.profile != OptimizationProfile.MAX_PRIVACY
                                            FilterChip(
                                                selected = isDefaultMode,
                                                onClick = { onProfileChange(OptimizationProfile.BALANCED) },
                                                label = { Text("Domyślny", fontSize = 12.sp) },
                                                colors = FilterChipDefaults.filterChipColors(
                                                    selectedContainerColor = colors.brandNavy,
                                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                                                    containerColor = colors.card,
                                                    labelColor = colors.textSecondary
                                                ),
                                                border = FilterChipDefaults.filterChipBorder(
                                                    enabled = true,
                                                    selected = isDefaultMode,
                                                    borderColor = colors.hairline
                                                )
                                            )
                                            val isPrivacyMode = ui.profile == OptimizationProfile.MAX_PRIVACY
                                            FilterChip(
                                                selected = isPrivacyMode,
                                                onClick = { onProfileChange(OptimizationProfile.MAX_PRIVACY) },
                                                label = { Text(OptimizationProfile.MAX_PRIVACY.label, fontSize = 12.sp) },
                                                colors = FilterChipDefaults.filterChipColors(
                                                    selectedContainerColor = colors.brandNavy,
                                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                                                    containerColor = colors.card,
                                                    labelColor = colors.textSecondary
                                                ),
                                                border = FilterChipDefaults.filterChipBorder(
                                                    enabled = true,
                                                    selected = isPrivacyMode,
                                                    borderColor = colors.hairline
                                                )
                                            )
                                        }
                                    } else {
                                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Text(
                                                text = "Styl doboru miejsc",
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = colors.textSecondary
                                            )
                                            Column(
                                                modifier = Modifier.fillMaxWidth(),
                                                verticalArrangement = Arrangement.spacedBy(6.dp)
                                            ) {
                                                visibleProfiles.chunked(2).forEach { rowProfiles ->
                                                    Row(
                                                        modifier = Modifier.fillMaxWidth(),
                                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                                    ) {
                                                        rowProfiles.forEach { p ->
                                                            val isSelectedProfile = ui.profile == p
                                                            Surface(
                                                                onClick = { onProfileChange(p) },
                                                                color = if (isSelectedProfile) colors.brandNavy else colors.card,
                                                                shape = RoundedCornerShape(10.dp),
                                                                border = if (isSelectedProfile) null else BorderStroke(1.dp, colors.hairline),
                                                                modifier = Modifier.weight(1f)
                                                            ) {
                                                                Text(
                                                                    text = p.label,
                                                                    fontSize = 12.sp,
                                                                    fontWeight = if (isSelectedProfile) FontWeight.SemiBold else FontWeight.Medium,
                                                                    color = if (isSelectedProfile) MaterialTheme.colorScheme.onPrimary else colors.textSecondary,
                                                                    textAlign = TextAlign.Center,
                                                                    maxLines = 1,
                                                                    softWrap = false,
                                                                    overflow = TextOverflow.Ellipsis,
                                                                    modifier = Modifier
                                                                        .fillMaxWidth()
                                                                        .padding(horizontal = 8.dp, vertical = 8.dp)
                                                                )
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }

                                // Group mode bar (always visible when passengerCount >= 2, including Fast-Path)
                                if (ui.passengerCount >= 2) {
                                    Surface(
                                        color = colors.cardTonal,
                                        shape = RoundedCornerShape(14.dp),
                                        border = BorderStroke(1.dp, colors.hairline),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(
                                                    text = "Podróż w grupie (${ui.passengerCount} os.)",
                                                    fontSize = 13.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    color = colors.textPrimary
                                                )
                                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                    Surface(
                                                        onClick = { onPassengerCountChange((ui.passengerCount - 1).coerceAtLeast(1)) },
                                                        color = colors.card,
                                                        shape = RoundedCornerShape(8.dp),
                                                        border = BorderStroke(1.dp, colors.hairline),
                                                        modifier = Modifier.size(28.dp)
                                                    ) {
                                                        Box(contentAlignment = Alignment.Center) {
                                                            Text("-", fontWeight = FontWeight.Bold, color = colors.textPrimary)
                                                        }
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
                                                            Text("+", fontWeight = FontWeight.Bold, color = if (ui.passengerCount < 8) colors.textPrimary else colors.textSecondary)
                                                        }
                                                    }
                                                }
                                            }
                                            FlowRow(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                verticalArrangement = Arrangement.spacedBy(6.dp)
                                            ) {
                                                GroupMode.entries.forEach { gm ->
                                                    FilterChip(
                                                        selected = ui.groupMode == gm,
                                                        onClick = { onGroupModeChange(gm) },
                                                        label = { Text(gm.label, fontSize = 12.sp) },
                                                        colors = FilterChipDefaults.filterChipColors(
                                                            selectedContainerColor = colors.accent,
                                                            selectedLabelColor = Color.White,
                                                            containerColor = colors.card,
                                                            labelColor = colors.textSecondary
                                                        )
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            if (scan.strategies.size > 1) {
                                if (scan.fastPathUsed) {
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(
                                            text = "Proponowane miejsca",
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = colors.textSecondary
                                        )
                                        FlowRow(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            scan.strategies.take(3).forEachIndexed { idx, s ->
                                                val isSel = idx == safeIdx
                                                val chipLabel = formatFastPathSeatChip(s, idx)
                                                Surface(
                                                    onClick = { onSelectStrategy(idx) },
                                                    color = if (isSel) colors.accent else colors.card,
                                                    shape = RoundedCornerShape(12.dp),
                                                    border = if (!isSel) BorderStroke(1.dp, colors.hairline) else null
                                                ) {
                                                    Text(
                                                        text = chipLabel,
                                                        fontSize = 12.sp,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = if (isSel) Color.White else colors.textPrimary,
                                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                                                    )
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    val allDirectNoStanding = scan.strategies.all {
                                        it.transfersCount == 0 && it.totalStandingMin == 0
                                    }
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(
                                            text = if (allDirectNoStanding) "Alternatywne wagony / fotele" else "Warianty podróży",
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = colors.textSecondary
                                        )
                                        scan.strategies.forEachIndexed { idx, s ->
                                            val isSel = idx == safeIdx
                                            val routeSummary = formatStrategyRouteSummary(s)
                                            val metricsLabel = buildString {
                                                append(SeatOptimizer.formatTransfersPl(s.transfersCount))
                                                if (s.totalStandingMin > 0) {
                                                    append(" · stanie ${s.totalStandingMin} min")
                                                }
                                            }
                                            Surface(
                                                onClick = { onSelectStrategy(idx) },
                                                color = if (isSel) colors.accent else colors.card,
                                                shape = RoundedCornerShape(14.dp),
                                                border = if (!isSel) BorderStroke(1.dp, colors.hairline) else null,
                                                modifier = Modifier.fillMaxWidth()
                                            ) {
                                                Column(
                                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                                ) {
                                                    Row(
                                                        modifier = Modifier.fillMaxWidth(),
                                                        horizontalArrangement = Arrangement.SpaceBetween,
                                                        verticalAlignment = Alignment.CenterVertically
                                                    ) {
                                                        Text(
                                                            text = if (idx == 0) "Opcja 1 · Polecana" else "Opcja ${idx + 1}",
                                                            fontSize = 11.sp,
                                                            fontWeight = FontWeight.Bold,
                                                            color = if (isSel) Color.White.copy(alpha = 0.88f) else colors.accent
                                                        )
                                                        Text(
                                                            text = metricsLabel,
                                                            fontSize = 11.sp,
                                                            fontWeight = FontWeight.Medium,
                                                            color = if (isSel) Color.White.copy(alpha = 0.88f) else colors.textSecondary
                                                        )
                                                    }
                                                    Text(
                                                        text = routeSummary,
                                                        fontSize = 13.sp,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = if (isSel) Color.White else colors.textPrimary
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Timeline header: Selected Variant Only
                item(key = "timeline_header") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 2.dp, start = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Wybrany wariant",
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp,
                            color = colors.textPrimary,
                            modifier = Modifier.weight(1f)
                        )
                        val gridMap = scan.availabilityMap
                        if (!isNoSeatmap && gridMap != null) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Surface(
                                    onClick = {
                                        seatGridInitialTab = "wagon"
                                        seatGridInitialCarriage = null
                                        showSeatGrid = true
                                    },
                                    color = colors.brandNavy.copy(alpha = 0.1f),
                                    shape = RoundedCornerShape(9.dp),
                                    border = BorderStroke(1.dp, colors.brandNavy.copy(alpha = 0.35f))
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.AirlineSeatReclineNormal,
                                            contentDescription = null,
                                            tint = colors.brandNavy,
                                            modifier = Modifier.size(14.dp)
                                        )
                                        Text(
                                            text = "Wagon",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = colors.brandNavy
                                        )
                                    }
                                }
                                Surface(
                                    onClick = {
                                        seatGridInitialTab = "gantt"
                                        seatGridInitialCarriage = null
                                        showSeatGrid = true
                                    },
                                    color = colors.cardTonal,
                                    shape = RoundedCornerShape(9.dp),
                                    border = BorderStroke(1.dp, colors.brandNavy.copy(alpha = 0.25f))
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.GridOn,
                                            contentDescription = null,
                                            tint = colors.brandNavy,
                                            modifier = Modifier.size(14.dp)
                                        )
                                        Text(
                                            text = "Siatka",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = colors.brandNavy
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                item(key = "timeline_steps") {
                    val isEipTrain = Regex("^EIP\\b", RegexOption.IGNORE_CASE)
                        .containsMatchIn(scan.trainNumber.trim())
                    val seatedValidCount = selectedStrategy.steps.count {
                        !it.isStanding && !it.seatNo.startsWith("AUTO") && it.carriageNo > 0
                    }
                    val canOpenWagon = !isNoSeatmap && scan.availabilityMap != null && seatedValidCount > 1
                    val openCarriages = remember(scan.availabilityMap) {
                        scan.availabilityMap?.wagonLayouts
                            ?.filterValues { it.layoutType == "open" }
                            ?.keys
                            ?.mapNotNull { it.toIntOrNull() }
                            ?.toSet()
                            .orEmpty()
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        JourneyTimeline(
                            strategy = selectedStrategy,
                            isEipTrain = isEipTrain,
                            showWagonButton = canOpenWagon,
                            carriageOrder = scan.availabilityMap?.carriageOrder.orEmpty(),
                            openCarriages = openCarriages,
                            onOpenWagon = { carriageNo ->
                                seatGridInitialTab = "wagon"
                                seatGridInitialCarriage = carriageNo.toString()
                                showSeatGrid = true
                            },
                            onOpenBooking = onOpenBooking
                        )
                        if (
                            selectedStrategy.totalStandingMin > 0 &&
                            !isEipTrain &&
                            !scan.fullRouteBookingUrl.isNullOrBlank() &&
                            fullRouteStandingStatus != "OVERBOOKED" &&
                            fullRouteStandingStatus != "SPECIAL_ONLY"
                        ) {
                            OutlinedButton(
                                onClick = { onOpenBooking(scan.fullRouteBookingUrl) },
                                shape = RoundedCornerShape(14.dp),
                                border = BorderStroke(1.dp, colors.corridorAmber.copy(alpha = 0.65f)),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(44.dp)
                            ) {
                                Text(
                                    text = "Alternatywa: 1 bilet bez gwarancji (cała trasa)",
                                    color = colors.corridorAmber,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 13.sp
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                    contentDescription = null,
                                    tint = colors.corridorAmber,
                                    modifier = Modifier.size(15.dp)
                                )
                            }
                        }
                    }
                }
            }

            if (!scan.isRunning && scan.strategies.isEmpty() && scan.availabilityMap != null && !isNoSeatmap) {
                item(key = "result_filters_empty") {
                    ResultFiltersBar(
                        seatFilters = ui.seatFilters,
                        passengerCount = ui.passengerCount,
                        expanded = showResultFilters,
                        onToggleExpand = { showResultFilters = !showResultFilters },
                        onPassengerCountChange = onPassengerCountChange,
                        onSeatFiltersChange = onSeatFiltersChange
                    )
                }
            }
        }

        val modalMap = scan.availabilityMap
        if (showSeatGrid && !isNoSeatmap && modalMap != null) {
            val activeStrat = scan.strategies.getOrNull(ui.selectedStrategyIdx.coerceIn(0, (scan.strategies.size - 1).coerceAtLeast(0)))
            SeatAvailabilityGridDialog(
                map = modalMap,
                seatFilters = ui.seatFilters,
                selectedStrategy = activeStrat,
                initialTab = seatGridInitialTab,
                initialCarriage = seatGridInitialCarriage,
                onDismiss = { showSeatGrid = false }
            )
        }
    }
}

private fun formatFastPathSeatChip(s: OptimizationStrategy, idx: Int): String {
    if (s.passengerCount >= 2) {
        val firstStep = s.steps.firstOrNull { !it.isStanding }
        if (s.groupMode == GroupMode.TOGETHER && firstStep != null) {
            if (firstStep.groupSeats.isNotEmpty() && s.carriagesUsed.size <= 1) {
                return "Wag. ${firstStep.carriageNo} · m. ${firstStep.groupSeats.joinToString(", ")}"
            }
            if (firstStep.seatNo.startsWith("W")) {
                return firstStep.seatNo
            }
            return "Wag. ${firstStep.carriageNo} · m. ${firstStep.seatNo}"
        }
        val carsText = s.carriagesUsed.joinToString(", ") { "W$it" }
        return if (carsText.isNotBlank()) "${s.passengerCount} os. · $carsText" else "${s.passengerCount} os. · Opcja ${idx + 1}"
    }
    val step = s.steps.firstOrNull { !it.isStanding } ?: return "Wariant ${idx + 1}"
    val base = if (step.seatNo.startsWith("AUTO")) "Przydział e-IC" else "Wag. ${step.carriageNo} · m. ${step.seatNo}"
    val privShort = when {
        step.privacyLabel?.contains("Pusty przedział", ignoreCase = true) == true -> "Pusty przedział"
        !step.privacyLabel.isNullOrBlank() -> "Pusto obok"
        else -> null
    }
    return if (privShort != null) "$base · $privShort" else base
}

private fun formatStrategyRouteSummary(s: OptimizationStrategy): String {
    if (s.passengerCount >= 2) {
        val seatedSteps = s.steps.filter { !it.isStanding }
        if (s.groupMode == GroupMode.TOGETHER && seatedSteps.isNotEmpty()) {
            if (seatedSteps.size == 1 && s.steps.size == 1) {
                val st = seatedSteps.first()
                val base = if (st.groupSeats.isNotEmpty() && s.carriagesUsed.size <= 1) {
                    "Wag. ${st.carriageNo} · m. ${st.groupSeats.joinToString(", ")}"
                } else if (st.seatNo.startsWith("W")) {
                    st.seatNo
                } else {
                    "Wag. ${st.carriageNo} · m. ${st.seatNo}"
                }
                return if (!st.proximityLabel.isNullOrBlank()) "$base · ${st.proximityLabel}" else base
            }
            return s.steps.joinToString(" -> ") { st ->
                if (st.isStanding) {
                    "korytarz (${st.durationMin} min)"
                } else if (st.groupSeats.isNotEmpty() && s.carriagesUsed.size <= 1) {
                    "Wag. ${st.carriageNo} m. ${st.groupSeats.joinToString(",")}"
                } else if (st.seatNo.startsWith("W")) {
                    st.seatNo
                } else {
                    "Wag. ${st.carriageNo} m. ${st.seatNo}"
                }
            }
        }
        val cars = s.carriagesUsed.distinct()
        return "${s.passengerCount} os. · ${if (cars.isNotEmpty()) cars.joinToString(", ") { "Wag. $it" } else "indywidualnie"}"
    }

    val seatedSteps = s.steps.filter { !it.isStanding }
    if (seatedSteps.isNotEmpty() && seatedSteps.all { it.seatNo.startsWith("AUTO") }) {
        return s.steps.joinToString(" -> ") { st ->
            if (st.isStanding) "korytarz (${st.durationMin} min)" else "przydział e-IC"
        }
    }
    val distinctCarriages = seatedSteps.map { it.carriageNo }.distinct()
    if (distinctCarriages.size == 1 && distinctCarriages.first() > 0) {
        val carNo = distinctCarriages.first()
        val legLabels = s.steps.joinToString(" -> ") { st ->
            if (st.isStanding) "korytarz (${st.durationMin} min)" else "m. ${st.seatNo}"
        }
        return "Wag. $carNo · $legLabels"
    }
    return s.steps.joinToString(" -> ") { st ->
        if (st.isStanding) "korytarz (${st.durationMin} min)" else "Wag. ${st.carriageNo} m. ${st.seatNo}"
    }
}

@Composable
private fun ResultFiltersBar(
    seatFilters: SeatFilterPrefs,
    passengerCount: Int,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onPassengerCountChange: (Int) -> Unit,
    onSeatFiltersChange: (SeatFilterPrefs) -> Unit
) {
    val colors = LocalRailColors.current
    val activeFilters = seatFilters.activeSpecialCount()
    val hasActiveOverride = activeFilters > 0 || passengerCount >= 2
    Surface(
        color = colors.card,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(
            1.dp,
            if (hasActiveOverride) colors.accent.copy(alpha = 0.45f) else colors.hairline
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggleExpand)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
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
                        tint = if (hasActiveOverride) colors.accent else colors.brandNavy,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = "Filtry ($activeFilters/6)",
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        color = colors.textPrimary
                    )
                    Surface(
                        color = if (passengerCount >= 2) colors.accentContainer else colors.cardTonal,
                        shape = RoundedCornerShape(7.dp)
                    ) {
                        Text(
                            text = "$passengerCount os.",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (passengerCount >= 2) colors.accent else colors.textSecondary,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                        )
                    }
                }
                Icon(
                    imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = if (expanded) "Zwiń filtry" else "Rozwiń filtry",
                    tint = colors.textSecondary,
                    modifier = Modifier.size(18.dp)
                )
            }
            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    HorizontalDivider(color = colors.hairline)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Liczba osób",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.textPrimary
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Surface(
                                onClick = { onPassengerCountChange((passengerCount - 1).coerceAtLeast(1)) },
                                enabled = passengerCount > 1,
                                color = colors.cardTonal,
                                shape = RoundedCornerShape(8.dp),
                                border = BorderStroke(1.dp, colors.hairline),
                                modifier = Modifier.size(28.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        "-",
                                        fontWeight = FontWeight.Bold,
                                        color = if (passengerCount > 1) colors.textPrimary else colors.textSecondary
                                    )
                                }
                            }
                            Text(
                                text = "$passengerCount os.",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                color = colors.textPrimary
                            )
                            Surface(
                                onClick = { onPassengerCountChange((passengerCount + 1).coerceAtMost(8)) },
                                enabled = passengerCount < 8,
                                color = colors.cardTonal,
                                shape = RoundedCornerShape(8.dp),
                                border = BorderStroke(1.dp, colors.hairline),
                                modifier = Modifier.size(28.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        "+",
                                        fontWeight = FontWeight.Bold,
                                        color = if (passengerCount < 8) colors.textPrimary else colors.textSecondary
                                    )
                                }
                            }
                        }
                    }
                    HorizontalDivider(color = colors.hairline)
                    SeatFilterChipsSection(
                        filters = seatFilters,
                        onFiltersChange = onSeatFiltersChange
                    )
                }
            }
        }
    }
}

@Composable
private fun MetricPill(label: String, fg: Color, bg: Color) {
    Surface(color = bg, shape = RoundedCornerShape(8.dp)) {
        Text(
            text = label,
            color = fg,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
        )
    }
}

private fun formatWagonTransitionLabel(
    prevStep: PathStep?,
    step: PathStep,
    carriageOrder: List<Int>,
    disconnectedCarriages: List<Int>
): String? {
    if (prevStep == null || prevStep.isStanding || step.isStanding) return null
    val c1 = prevStep.carriageNo
    val c2 = step.carriageNo
    if (c1 <= 0 || c2 <= 0) return null
    if (c1 == c2) return "Ten sam wagon"
    if (c1 in disconnectedCarriages || c2 in disconnectedCarriages) {
        return "Przejście przez WARS / inny człon"
    }
    val i1 = carriageOrder.indexOf(c1)
    val i2 = carriageOrder.indexOf(c2)
    val delta = if (i1 >= 0 && i2 >= 0) kotlin.math.abs(i1 - i2) else kotlin.math.abs(c1 - c2)
    return when (delta) {
        1 -> "Sąsiedni wagon"
        in 2..4 -> "Przejście o $delta wagony"
        else -> "Przejście o $delta wagonów"
    }
}

@Composable
private fun JourneyTimeline(
    strategy: OptimizationStrategy,
    isEipTrain: Boolean,
    showWagonButton: Boolean,
    carriageOrder: List<Int> = emptyList(),
    disconnectedCarriages: List<Int> = emptyList(),
    openCarriages: Set<Int> = emptySet(),
    onOpenWagon: (Int) -> Unit,
    onOpenBooking: (String) -> Unit
) {
    val colors = LocalRailColors.current
    Column(verticalArrangement = Arrangement.spacedBy(0.dp)) {
        strategy.steps.forEachIndexed { idx, step ->
            val prevStep = strategy.steps.getOrNull(idx - 1)
            val transitionLabel = formatWagonTransitionLabel(prevStep, step, carriageOrder, disconnectedCarriages)
            val isLast = idx == strategy.steps.lastIndex
            val railColor = when {
                step.isStanding && step.standingStatus == "OVERBOOKED" -> colors.errorRed
                step.isStanding -> colors.corridorAmber
                else -> colors.seatEmerald
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min)
            ) {
                // Vertical transit rail column
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .width(28.dp)
                        .fillMaxHeight()
                ) {
                    Spacer(modifier = Modifier.height(14.dp))
                    Box(
                        modifier = Modifier
                            .size(12.dp)
                            .background(railColor, CircleShape)
                            .border(2.dp, colors.canvas, CircleShape)
                    )
                    if (!isLast) {
                        Box(
                            modifier = Modifier
                                .width(3.dp)
                                .weight(1f)
                                .background(railColor.copy(alpha = 0.55f))
                        )
                    }
                }

                Spacer(modifier = Modifier.width(6.dp))

                TimelineStepCard(
                    step = step,
                    stepNum = idx + 1,
                    isEipTrain = isEipTrain,
                    showWagonButton = showWagonButton,
                    isOpenCarriage = step.carriageNo in openCarriages,
                    transitionLabel = transitionLabel,
                    onOpenWagon = onOpenWagon,
                    onOpenBooking = onOpenBooking,
                    modifier = Modifier
                        .weight(1f)
                        .padding(bottom = if (isLast) 0.dp else 12.dp)
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TimelineStepCard(
    step: PathStep,
    stepNum: Int,
    isEipTrain: Boolean,
    showWagonButton: Boolean,
    isOpenCarriage: Boolean = false,
    transitionLabel: String? = null,
    onOpenWagon: (Int) -> Unit,
    onOpenBooking: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalRailColors.current
    val context = LocalContext.current
    val isOverbookedStep = step.isStanding && step.standingStatus == "OVERBOOKED"
    val badgeBg = when {
        isOverbookedStep -> colors.errorContainer
        step.isStanding -> colors.corridorAmberContainer
        else -> colors.seatEmeraldContainer
    }
    val badgeFg = when {
        isOverbookedStep -> colors.errorRed
        step.isStanding -> colors.corridorAmber
        else -> colors.seatEmerald
    }
    val copyLabel = formatStepCopyLabel(step)

    Surface(
        color = colors.card,
        shape = RoundedCornerShape(18.dp),
        shadowElevation = if (colors.isDark) 0.dp else 1.5.dp,
        border = if (colors.isDark) BorderStroke(1.dp, colors.hairline) else null,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(13.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "$stepNum. ${step.fromStationName} -> ${step.toStationName}",
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                    color = colors.textPrimary,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "${step.durationMin} min",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = colors.textSecondary
                )
            }

            if (!transitionLabel.isNullOrBlank()) {
                Text(
                    text = transitionLabel,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = colors.textSecondary
                )
            }

            // Seat badge + inline tags on one compact horizontal flow
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Surface(color = badgeBg, shape = RoundedCornerShape(10.dp)) {
                    Row(
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (step.isStanding) Icons.AutoMirrored.Filled.DirectionsWalk else Icons.Default.AirlineSeatReclineNormal,
                            contentDescription = null,
                            tint = badgeFg,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        val specialTagsSuffix = if (step.availableSpecialTags.isNotEmpty()) {
                            " (${step.availableSpecialTags.joinToString(", ")})"
                        } else ""
                        Text(
                            text = when {
                                isOverbookedStep ->
                                    "BRAK BILETÓW W TEJ KLASIE (nawet stojących)"
                                step.isStanding && step.standingStatus == "SPECIAL_ONLY" ->
                                    "Tylko miejsca specjalne$specialTagsSuffix"
                                step.isStanding ->
                                    "KORYTARZ - brak miejsca siedzącego"
                                step.seatNo.startsWith("AUTO") ->
                                    "Miejsce siedzące · przydział e-IC"
                                step.seatNo.startsWith("W") && step.groupSeats.isNotEmpty() ->
                                    "Miejsca: ${step.seatNo}"
                                else ->
                                    "Wagon ${step.carriageNo} · Miejsce ${step.seatNo}" +
                                        (if (step.compartment != null && !isOpenCarriage) " (przedział ${step.compartment})" else "")
                            },
                            color = badgeFg,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp
                        )
                    }
                }

                if (!step.isStanding) {
                    step.seatTags.forEach { tag ->
                        val restricted = GrmParser.isRestrictedTag(tag)
                        Surface(
                            color = if (restricted) colors.corridorAmberContainer else colors.cardTonal,
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(
                                text = GrmParser.formatSeatTagPl(tag),
                                color = if (restricted) colors.corridorAmber else colors.textSecondary,
                                fontSize = 11.sp,
                                fontWeight = if (restricted) FontWeight.SemiBold else FontWeight.Medium,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                            )
                        }
                    }
                    if (!step.proximityLabel.isNullOrBlank()) {
                        MetricPill(
                            label = step.proximityLabel,
                            fg = colors.accent,
                            bg = colors.accentContainer
                        )
                    }
                    if (!step.privacyLabel.isNullOrBlank()) {
                        MetricPill(
                            label = step.privacyLabel,
                            fg = colors.seatEmerald,
                            bg = colors.seatEmeraldContainer
                        )
                    }
                }
            }

            if (isOverbookedStep) {
                Text(
                    text = "Na tym odcinku system e-IC zablokował sprzedaż w wybranej klasie. Sprawdź 1. klasę lub inny pociąg.",
                    fontSize = 12.sp,
                    color = colors.errorRed
                )
            } else if (step.isStanding && step.standingStatus == "SPECIAL_ONLY") {
                val specDesc = if (step.availableSpecialTags.isNotEmpty()) {
                    " (${step.availableSpecialTags.joinToString(", ")})"
                } else ""
                Text(
                    text = "Na tym odcinku e-IC nie sprzedaje zwykłych biletów ani biletów bez gwarancji miejsca — dostępne są wyłącznie miejsca specjalne$specDesc (dla uprawnionych) lub 1. klasa.",
                    fontSize = 12.sp,
                    color = colors.textSecondary
                )
            }

            if (!step.isStanding && step.alternativeSeatsInSameCarriage.isNotEmpty()) {
                val shown = step.alternativeSeatsInSameCarriage.take(3).joinToString(", ") { "m$it" }
                val extra = (step.alternativeSeatsInSameCarriage.size - 3).coerceAtLeast(0)
                val extraSuffix = if (extra > 0) " (+$extra)" else ""
                Text(
                    text = "Inne wolne w wag. ${step.carriageNo}: $shown$extraSuffix",
                    fontSize = 11.5.sp,
                    color = colors.textSecondary
                )
            }

            val showInstruction = !step.transferInstruction.isNullOrBlank() &&
                !(
                    !step.isStanding &&
                        step.transferInstruction.startsWith("Na stacji ${step.fromStationName} zajmij miejsce ")
                    )
            if (showInstruction) {
                Text(
                    text = step.transferInstruction!!,
                    fontSize = 11.5.sp,
                    color = colors.textSecondary
                )
            }

            val canShowWagonAction = showWagonButton && !step.isStanding && !step.seatNo.startsWith("AUTO") && step.carriageNo > 0
            if (!step.isStanding && (!step.bookingUrl.isNullOrBlank() || canShowWagonAction || copyLabel != null)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (canShowWagonAction) {
                        Surface(
                            onClick = { onOpenWagon(step.carriageNo) },
                            color = colors.cardTonal,
                            shape = RoundedCornerShape(11.dp),
                            border = BorderStroke(1.dp, colors.brandNavy.copy(alpha = 0.28f)),
                            modifier = Modifier.height(40.dp)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.AirlineSeatReclineNormal,
                                    contentDescription = null,
                                    tint = colors.brandNavy,
                                    modifier = Modifier.size(15.dp)
                                )
                                Text(
                                    text = "Wagon",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.brandNavy,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                    if (copyLabel != null) {
                        Surface(
                            onClick = { copySeatToClipboard(context, copyLabel) },
                            color = colors.cardTonal,
                            shape = RoundedCornerShape(11.dp),
                            border = BorderStroke(1.dp, colors.hairline),
                            modifier = Modifier.size(40.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Default.ContentCopy,
                                    contentDescription = "Kopiuj numer wagonu i miejsca",
                                    tint = colors.textPrimary,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                    if (!step.bookingUrl.isNullOrBlank()) {
                        Button(
                            onClick = { onOpenBooking(step.bookingUrl) },
                            shape = RoundedCornerShape(11.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colors.brandNavy,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            ),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(40.dp)
                        ) {
                            Text(
                                text = if (canShowWagonAction) "Kup na e-IC" else "Kup bilet na e-IC",
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.sp,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(modifier = Modifier.width(5.dp))
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                }
            } else if (step.isStanding && !isEipTrain && !isOverbookedStep && !step.bookingUrl.isNullOrBlank()) {
                OutlinedButton(
                    onClick = { onOpenBooking(step.bookingUrl) },
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, colors.corridorAmber.copy(alpha = 0.7f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(40.dp)
                ) {
                    Text(
                        text = if (step.standingStatus == "SPECIAL_ONLY") {
                            "Sprawdź miejsca specjalne / 1. klasę (e-IC)"
                        } else {
                            "Kup bilet bez gwarancji (e-IC)"
                        },
                        color = colors.corridorAmber,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 12.sp
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                        contentDescription = null,
                        tint = colors.corridorAmber,
                        modifier = Modifier.size(14.dp)
                    )
                }
            }
        }
    }
}

private fun Modifier.verticalRotated(): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(
        constraints.copy(
            minWidth = 0,
            maxWidth = constraints.maxHeight,
            minHeight = 0,
            maxHeight = constraints.maxWidth
        )
    )
    layout(placeable.height, placeable.width) {
        placeable.place(
            x = -(placeable.width / 2 - placeable.height / 2),
            y = placeable.width / 2 - placeable.height / 2
        )
    }
}

private fun abbreviateStationForGrid(name: String): String {
    return name
        .replace("Warszawa ", "W-wa ")
        .replace("Wrocław ", "Wro ")
        .replace("Kraków ", "Kra ")
        .replace("Gdańsk ", "Gda ")
        .replace("Poznań ", "Poz ")
        .replace("Główny", "Gł.")
        .replace("Główna", "Gł.")
        .replace("Centralna", "Centr.")
        .replace("Zachodnia", "Zach.")
        .replace("Wschodnia", "Wsch.")
        .replace("Trybunalski", "Tryb.")
        .trim()
}

private fun specialSeatIcon(tags: List<String>): ImageVector? = when {
    GrmParser.TAG_WHEELCHAIR in tags -> Icons.AutoMirrored.Filled.Accessible
    GrmParser.TAG_PRM_ASSIST in tags -> Icons.Default.AccessibilityNew
    GrmParser.TAG_ELDERLY in tags -> Icons.Default.Elderly
    GrmParser.TAG_PREGNANT in tags -> Icons.Default.PregnantWoman
    GrmParser.TAG_CHILD in tags -> Icons.Default.ChildFriendly
    GrmParser.TAG_BIKE in tags -> Icons.AutoMirrored.Filled.DirectionsBike
    else -> null
}

@Composable
private fun SeatAvailabilityGridDialog(
    map: FullTrainAvailabilityMap,
    seatFilters: SeatFilterPrefs,
    selectedStrategy: OptimizationStrategy? = null,
    initialTab: String = "gantt",
    initialCarriage: String? = null,
    onDismiss: () -> Unit
) {
    val colors = LocalRailColors.current
    var activeTab by remember(initialTab) { mutableStateOf(initialTab) } // "gantt" | "wagon"
    val matrix = remember(map) { SeatOptimizer.availabilityMapToMatrix(map) }
    val allCarriages = remember(matrix) {
        matrix.seatsMeta.values
            .map { it.carriageNo }
            .distinct()
            .sorted()
    }
    var selectedCarriage by remember(allCarriages, initialCarriage) {
        mutableStateOf(initialCarriage?.toIntOrNull()?.takeIf { it in allCarriages })
    }
    var selectedSegIdx by remember(map) { mutableStateOf<Int?>(null) }
    var selectedSeatInfo by remember(map) { mutableStateOf<String?>(null) }

    // Show ALL scanned seats (including special seats in orange with icons so user sees full train availability)
    val filteredSeats = remember(matrix, selectedCarriage) {
        matrix.availabilityMatrix.entries
            .mapNotNull { (uid, vec) ->
                val meta = matrix.seatsMeta[uid] ?: return@mapNotNull null
                if (selectedCarriage != null && meta.carriageNo != selectedCarriage) return@mapNotNull null
                if (vec.none { it == 1 }) return@mapNotNull null
                meta to vec
            }
    }

    val segments = map.segments
    val anyScrapeError = remember(segments) { segments.any { it.status == "SCRAPE_ERROR" } }
    val hScroll = rememberScrollState()
    val seatColWidth = 78.dp
    val cellColWidth = 28.dp

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            color = colors.card,
            shape = RoundedCornerShape(22.dp),
            border = BorderStroke(1.dp, colors.hairline),
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.88f)
                .padding(horizontal = 12.dp, vertical = 20.dp)
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 6.dp, top = 10.dp, bottom = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (activeTab == "wagon") "Podgląd wagonu" else "Siatka wolnych miejsc",
                            fontWeight = FontWeight.Bold,
                            fontSize = 16.sp,
                            color = colors.textPrimary
                        )
                        Text(
                            text = "${map.trainNumber} · ${filteredSeats.size} miejsc · ${segments.size} odc.",
                            fontSize = 12.sp,
                            color = colors.textSecondary
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Zamknij siatkę",
                            tint = colors.textSecondary
                        )
                    }
                }

                // View switcher: Siatka odcinków | Podgląd wagonu
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = activeTab == "gantt",
                        onClick = { activeTab = "gantt" },
                        label = { Text("Siatka odcinków", fontSize = 12.sp, fontWeight = FontWeight.SemiBold) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = colors.brandNavy,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimary
                        )
                    )
                    FilterChip(
                        selected = activeTab == "wagon",
                        onClick = { activeTab = "wagon" },
                        label = { Text("Podgląd wagonu", fontSize = 12.sp, fontWeight = FontWeight.SemiBold) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = colors.brandNavy,
                            selectedLabelColor = MaterialTheme.colorScheme.onPrimary
                        )
                    )
                }

                if (activeTab == "wagon") {
                    WagonSeatMapView(
                        map = map,
                        selectedStrategy = selectedStrategy,
                        initialCarriage = initialCarriage,
                        modifier = Modifier.weight(1f)
                    )
                } else {
                // Carriage filter chips
                if (allCarriages.size > 1) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 14.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        FilterChip(
                            selected = selectedCarriage == null,
                            onClick = { selectedCarriage = null },
                            label = { Text("Wszystkie", fontSize = 12.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = colors.brandNavy,
                                selectedLabelColor = MaterialTheme.colorScheme.onPrimary
                            )
                        )
                        allCarriages.forEach { wNo ->
                            FilterChip(
                                selected = selectedCarriage == wNo,
                                onClick = { selectedCarriage = if (selectedCarriage == wNo) null else wNo },
                                label = { Text("Wag. $wNo", fontSize = 12.sp) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = colors.brandNavy,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary
                                )
                            )
                        }
                    }
                }

                // Compact legend
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Box(
                            modifier = Modifier
                                .size(12.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(colors.seatEmerald)
                        )
                        Text("Wolne", fontSize = 11.sp, color = colors.textSecondary)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Box(
                            modifier = Modifier
                                .size(12.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(colors.corridorAmber)
                        )
                        Text("Specjalne", fontSize = 11.sp, color = colors.textSecondary)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Box(
                            modifier = Modifier
                                .size(12.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(colors.cardTonal)
                                .border(1.dp, colors.hairline, RoundedCornerShape(3.dp))
                        )
                        Text("Zajęte", fontSize = 11.sp, color = colors.textSecondary)
                    }
                    if (anyScrapeError) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            Box(
                                modifier = Modifier
                                    .size(12.dp)
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(colors.errorContainer)
                                    .border(1.dp, colors.errorRed.copy(alpha = 0.6f), RoundedCornerShape(3.dp))
                            )
                            Text("Błąd odczytu", fontSize = 11.sp, color = colors.errorRed)
                        }
                    }
                }

                val activeSeg = selectedSegIdx?.let { segments.getOrNull(it) }
                if (activeSeg != null || selectedSeatInfo != null) {
                    Surface(
                        color = colors.cardTonal,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 3.dp)
                    ) {
                        val stripText = selectedSeatInfo
                            ?: "Odc. ${activeSeg!!.segmentIndex + 1}: ${activeSeg.fromStation} -> ${activeSeg.toStation} (${activeSeg.departureTime})"
                        Text(
                            text = stripText,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.textPrimary,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                }

                HorizontalDivider(color = colors.hairline)

                if (filteredSeats.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "Brak wolnych miejsc pasujących do wybranych filtrów.",
                            fontSize = 13.sp,
                            color = colors.textSecondary
                        )
                    }
                } else {
                    // Column headers with vertical rotated station pairs
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(colors.cardTonal.copy(alpha = 0.55f))
                            .padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.Bottom
                    ) {
                        Box(
                            modifier = Modifier
                                .width(seatColWidth)
                                .height(92.dp),
                            contentAlignment = Alignment.BottomStart
                        ) {
                            Text(
                                text = "Wagon · M.",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = colors.textSecondary
                            )
                        }
                        Row(modifier = Modifier.horizontalScroll(hScroll)) {
                            segments.forEachIndexed { idx, seg ->
                                val shortLabel = "${abbreviateStationForGrid(seg.fromStation)} -> ${abbreviateStationForGrid(seg.toStation)}"
                                val isErrCol = seg.status == "SCRAPE_ERROR"
                                Box(
                                    modifier = Modifier
                                        .width(cellColWidth)
                                        .height(92.dp)
                                        .clickable {
                                            selectedSegIdx = if (selectedSegIdx == idx) null else idx
                                        },
                                    contentAlignment = Alignment.BottomCenter
                                ) {
                                    Text(
                                        text = shortLabel,
                                        fontSize = 10.sp,
                                        fontWeight = if (selectedSegIdx == idx) FontWeight.Bold else FontWeight.Medium,
                                        color = when {
                                            isErrCol -> colors.errorRed
                                            selectedSegIdx == idx -> colors.accent
                                            else -> colors.textSecondary
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier
                                            .verticalRotated()
                                            .rotate(-90f)
                                    )
                                }
                            }
                        }
                    }

                    HorizontalDivider(color = colors.hairline)

                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(vertical = 4.dp)
                    ) {
                        items(
                            count = filteredSeats.size,
                            key = { idx -> filteredSeats[idx].first.seatUid }
                        ) { rowIdx ->
                            val (meta, vec) = filteredSeats[rowIdx]
                            val hasRestricted = meta.seatTags.any { GrmParser.isRestrictedTag(it) }
                            val seatIcon = specialSeatIcon(meta.seatTags)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        val tagsLabel = if (meta.seatTags.isNotEmpty()) {
                                            meta.seatTags.joinToString(", ") { GrmParser.formatSeatTagPl(it) }
                                        } else {
                                            "Miejsce zwykłe"
                                        }
                                        val info = "Wagon ${meta.carriageNo} · m. ${meta.seatNo}: $tagsLabel"
                                        selectedSeatInfo = if (selectedSeatInfo == info) null else info
                                    }
                                    .padding(horizontal = 12.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    modifier = Modifier.width(seatColWidth),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                                ) {
                                    Text(
                                        text = "W${meta.carriageNo} · ${meta.seatNo}",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (hasRestricted) colors.corridorAmber else colors.textPrimary,
                                        maxLines = 1
                                    )
                                    if (seatIcon != null) {
                                        Icon(
                                            imageVector = seatIcon,
                                            contentDescription = null,
                                            tint = colors.corridorAmber,
                                            modifier = Modifier.size(14.dp)
                                        )
                                    }
                                }
                                Row(modifier = Modifier.horizontalScroll(hScroll)) {
                                    segments.forEachIndexed { segIdx, seg ->
                                        val isFree = vec.getOrElse(segIdx) { 0 } == 1
                                        val isErr = seg.status == "SCRAPE_ERROR"
                                        val isSpecialFree = isFree && hasRestricted
                                        Box(
                                            modifier = Modifier.width(cellColWidth),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Box(
                                                contentAlignment = Alignment.Center,
                                                modifier = Modifier
                                                    .size(20.dp)
                                                    .clip(RoundedCornerShape(5.dp))
                                                    .background(
                                                        when {
                                                            isErr -> colors.errorContainer
                                                            isSpecialFree -> colors.corridorAmber
                                                            isFree -> colors.seatEmerald
                                                            else -> colors.cardTonal
                                                        }
                                                    )
                                                    .border(
                                                        width = 1.dp,
                                                        color = when {
                                                            isErr -> colors.errorRed.copy(alpha = 0.55f)
                                                            isSpecialFree -> colors.corridorAmber
                                                            isFree -> colors.seatEmerald
                                                            else -> colors.hairline
                                                        },
                                                        shape = RoundedCornerShape(5.dp)
                                                    )
                                            ) {
                                                if (isSpecialFree && seatIcon != null) {
                                                    Icon(
                                                        imageVector = seatIcon,
                                                        contentDescription = null,
                                                        tint = Color.White,
                                                        modifier = Modifier.size(13.dp)
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                } // end else (activeTab == "gantt")
            }
        }
    }
}
