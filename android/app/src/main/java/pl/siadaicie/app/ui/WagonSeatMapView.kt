package pl.siadaicie.app.ui

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pl.siadaicie.app.domain.FullTrainAvailabilityMap
import pl.siadaicie.app.domain.WagonLayout
import pl.siadaicie.app.domain.WagonSeatLayout
import pl.siadaicie.app.optimizer.OptimizationStrategy
import pl.siadaicie.app.scraper.GrmParser
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WagonSeatMapView(
    map: FullTrainAvailabilityMap,
    selectedStrategy: OptimizationStrategy?,
    initialCarriage: String? = null,
    excludedCarriages: Set<Int> = emptySet(),
    excludedSeats: Set<String> = emptySet(),
    onExcludeSeat: ((String) -> Unit)? = null,
    onExcludeCarriage: ((Int) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val colors = LocalRailColors.current
    val segments = map.segments

    // Build availability lookup: seatUid -> BooleanArray(segments.size)
    val availByUid = remember(map) {
        val out = HashMap<String, BooleanArray>()
        segments.forEachIndexed { segIdx, seg ->
            seg.carriages.forEach { (wNo, seats) ->
                seats.forEach { sNo ->
                    val uid = "${wNo}_$sNo"
                    val arr = out.getOrPut(uid) { BooleanArray(segments.size) }
                    arr[segIdx] = true
                }
            }
        }
        out
    }

    // Build resolved wagonLayouts (real GRM SVG layouts + synthesized fallback for any carriage without SVG)
    val resolvedLayouts = remember(map) {
        val out = LinkedHashMap<String, WagonLayout>()
        out.putAll(map.wagonLayouts)
        val seatsByCar = LinkedHashMap<Int, LinkedHashSet<String>>()
        val tagsByCar = LinkedHashMap<Int, MutableMap<String, List<String>>>()
        segments.forEach { seg ->
            seg.carriages.forEach { (wNo, seats) ->
                val cInt = wNo.toIntOrNull() ?: return@forEach
                val set = seatsByCar.getOrPut(cInt) { LinkedHashSet() }
                val tagMap = tagsByCar.getOrPut(cInt) { LinkedHashMap() }
                seats.forEach { sNo ->
                    set.add(sNo)
                    val tags = seg.seatTags["${wNo}_$sNo"]
                    if (!tags.isNullOrEmpty()) tagMap[sNo] = tags
                }
            }
        }
        for ((cInt, seatSet) in seatsByCar) {
            val cKey = cInt.toString()
            if (cKey !in out && seatSet.isNotEmpty()) {
                out[cKey] = GrmParser.synthesizeFallbackWagonLayout(
                    carriageNo = cInt,
                    seatNumbers = seatSet.toList(),
                    seatTagsByNo = tagsByCar[cInt].orEmpty()
                )
            }
        }
        out
    }

    val orderedCarriages = remember(map, resolvedLayouts) {
        val list = ArrayList<String>()
        map.carriageOrder.forEach { c ->
            val k = c.toString()
            if (k in resolvedLayouts && k !in list) list.add(k)
        }
        resolvedLayouts.keys
            .sortedBy { it.toIntOrNull() ?: Int.MAX_VALUE }
            .forEach { k -> if (k !in list) list.add(k) }
        list
    }

    val selectedSeatSegs = remember(selectedStrategy) {
        val out = HashMap<String, MutableSet<Int>>()
        selectedStrategy?.steps?.forEach { step ->
            if (!step.isStanding) {
                val uids = if (step.groupSeatUids.isNotEmpty()) step.groupSeatUids else listOf(step.seatUid)
                uids.forEach { u ->
                    val set = out.getOrPut(u) { HashSet() }
                    for (i in step.fromStationIdx until step.toStationIdx) set.add(i)
                }
            }
        }
        out
    }

    val strategyCarriages = remember(selectedStrategy) {
        selectedStrategy?.carriagesUsed?.map { it.toString() }.orEmpty()
    }

    var selectedCarriage by remember(orderedCarriages, strategyCarriages, initialCarriage) {
        mutableStateOf(
            initialCarriage?.takeIf { it in resolvedLayouts }
                ?: strategyCarriages.firstOrNull { it in resolvedLayouts }
                ?: orderedCarriages.firstOrNull()
        )
    }
    var selectedSegIdx by remember(segments.size) { mutableStateOf<Int?>(null) } // null = Cała trasa
    var inspectedSeatUid by remember(selectedCarriage) { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val prefs = remember(context) {
        context.applicationContext.getSharedPreferences("ic_seat_optimizer_prefs", Context.MODE_PRIVATE)
    }
    var fitToWidth by remember(prefs) { mutableStateOf(prefs.getBoolean("wagon_fit_to_width", true)) }
    val carriageListState = rememberLazyListState()
    var hasInitialCarriageScroll by remember { mutableStateOf(false) }

    LaunchedEffect(selectedCarriage, orderedCarriages) {
        val targetIdx = orderedCarriages.indexOf(selectedCarriage)
        if (targetIdx >= 0) {
            if (!hasInitialCarriageScroll) {
                carriageListState.scrollToItem(targetIdx)
                hasInitialCarriageScroll = true
            } else {
                carriageListState.animateScrollToItem(targetIdx)
            }
        }
    }

    if (orderedCarriages.isEmpty() || selectedCarriage == null) {
        Box(
            modifier = modifier.fillMaxSize().padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "Brak danych przestrzennych wagonu dla tego skanu.",
                color = colors.textSecondary,
                fontSize = 13.sp,
                textAlign = TextAlign.Center
            )
        }
        return
    }

    fun seatState(uid: String): String {
        val arr = availByUid[uid] ?: return "occupied"
        if (segments.isEmpty()) return "occupied"
        return if (selectedSegIdx == null) {
            val freeCnt = arr.count { it }
            when {
                freeCnt == segments.size -> "full"
                freeCnt > 0 -> "partial"
                else -> "occupied"
            }
        } else {
            val idx = selectedSegIdx!!
            if (idx in arr.indices && arr[idx]) "full" else "occupied"
        }
    }

    fun neighborsAllFree(cKey: String, seat: WagonSeatLayout): Boolean {
        if (seat.neighbors.isEmpty()) return false
        return seat.neighbors.all { n -> seatState("${cKey}_$n") == "full" }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Carriage selector strip in real train order (auto-scrolls to active carriage)
        LazyRow(
            state = carriageListState,
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(items = orderedCarriages, key = { it }) { cKey ->
                val lay = resolvedLayouts[cKey] ?: return@items
                val isOpen = lay.layoutType == "open"
                val freeCnt = lay.seats.count { seatState("${cKey}_${it.seatNo}") == "full" }
                val partialCnt = if (selectedSegIdx == null) {
                    lay.seats.count { seatState("${cKey}_${it.seatNo}") == "partial" }
                } else 0
                val countBadge = when {
                    freeCnt > 0 -> "($freeCnt)"
                    partialCnt > 0 -> "($partialCnt odc.)"
                    else -> "(0)"
                }
                val hasEmptyComp = !isOpen && lay.seats
                    .filter { it.compartment != null }
                    .groupBy { it.compartment }
                    .values
                    .any { group ->
                        group.size >= 2 && group.all { seatState("${cKey}_${it.seatNo}") == "full" }
                    }
                val isActive = cKey == selectedCarriage
                val inStrat = cKey in strategyCarriages
                val isCarExcluded = cKey.toIntOrNull()?.let { it in excludedCarriages } == true
                Surface(
                    onClick = {
                        selectedCarriage = cKey
                        inspectedSeatUid = null
                    },
                    color = when {
                        isCarExcluded -> colors.errorContainer.copy(alpha = 0.45f)
                        isActive -> colors.accent.copy(alpha = 0.14f)
                        else -> colors.cardTonal
                    },
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(
                        width = if (isActive) 1.5.dp else 1.dp,
                        color = when {
                            isCarExcluded -> colors.errorRed.copy(alpha = 0.6f)
                            isActive -> colors.accent
                            else -> colors.hairline
                        }
                    )
                ) {
                    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            if (inStrat) {
                                Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(colors.accent)
                                )
                            }
                            Text(
                                text = "Wag. $cKey $countBadge",
                                fontSize = 12.sp,
                                fontWeight = if (isActive) FontWeight.Bold else FontWeight.SemiBold,
                                color = when {
                                    isCarExcluded -> colors.errorRed
                                    isActive -> colors.accent
                                    else -> colors.textPrimary
                                },
                                textDecoration = if (isCarExcluded) TextDecoration.LineThrough else TextDecoration.None
                            )
                            if (hasEmptyComp && !isCarExcluded) {
                                Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(colors.seatEmerald)
                                )
                            }
                        }
                        Text(
                            text = when {
                                isCarExcluded -> "Wykluczony"
                                isOpen -> "Bezprzedziałowy"
                                else -> "Przedziałowy"
                            },
                            fontSize = 10.sp,
                            color = if (isCarExcluded) colors.errorRed else colors.textSecondary
                        )
                    }
                }
            }
        }

        // Segment timeline strip ("Cała trasa" + per-segment)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            FilterChip(
                selected = selectedSegIdx == null,
                onClick = { selectedSegIdx = null },
                label = { Text("Cała trasa", fontSize = 12.sp) },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = colors.accent,
                    selectedLabelColor = Color.White
                )
            )
            segments.forEachIndexed { idx, seg ->
                FilterChip(
                    selected = selectedSegIdx == idx,
                    onClick = { selectedSegIdx = idx },
                    label = { Text("${seg.fromStation} -> ${seg.toStation}", fontSize = 11.sp) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = colors.accent,
                        selectedLabelColor = Color.White
                    )
                )
            }
        }

        // Compact legend
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            WagonLegendDot(colors.accent, "Wybrane")
            WagonLegendDot(colors.seatEmerald, "Wolne / pusty przedział")
            WagonLegendDot(colors.corridorAmber, "Częściowo / Specjalne")
            WagonLegendDot(colors.textSecondary.copy(alpha = 0.4f), "Zajęte")
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Box(
                    modifier = Modifier
                        .width(12.dp)
                        .height(3.dp)
                        .clip(RoundedCornerShape(1.5.dp))
                        .background(colors.brandNavy.copy(alpha = 0.75f))
                )
                Text(text = "Stolik", fontSize = 11.sp, color = colors.textSecondary)
            }
        }

        // Horizontal wagon hull
        val activeKey = selectedCarriage!!
        val layout = resolvedLayouts[activeKey]!!
        val seats = layout.seats
        val isOpen = layout.layoutType == "open"

        if (seats.isNotEmpty()) {
            val baseSeatW = 40f
            val baseSeatH = 34f
            val minX = seats.minOf { it.x }
            val maxX = seats.maxOf { it.x }
            val minY = seats.minOf { it.y }
            val maxY = seats.maxOf { it.y }
            var minDx = Double.POSITIVE_INFINITY
            var minDy = Double.POSITIVE_INFINITY
            for (i in seats.indices) {
                for (j in (i + 1) until seats.size) {
                    val dx = abs(seats[i].x - seats[j].x)
                    val dy = abs(seats[i].y - seats[j].y)
                    if (dx > 5.0 && dy < 12.0 && dx < minDx) minDx = dx
                    if (dy > 5.0 && dx < 12.0 && dy < minDy) minDy = dy
                }
            }
            val scaleX = if (minDx.isFinite()) 48.0 / minDx else 1.0
            val scaleY = if (minDy.isFinite()) 40.0 / minDy else 1.0
            val scale = max(scaleX, scaleY).coerceIn(0.85, 2.2)

            val corridorTop = !isOpen && layout.corridor.position == "top"
            val corridorBottom = !isOpen && !corridorTop

            var extraMiddleAisle = 0f
            val middleSplitY = if (isOpen && layout.corridor.y1 != null && layout.corridor.y2 != null && layout.corridor.y2 > layout.corridor.y1) {
                val scaledGap = ((layout.corridor.y2 - layout.corridor.y1) * scale - baseSeatH).toFloat()
                if (scaledGap < 36f) extraMiddleAisle = 36f - scaledGap
                (layout.corridor.y1 + layout.corridor.y2) / 2.0
            } else null

            val padLeft = 24f
            val padRight = 24f
            val padTop = if (corridorTop) 50f else if (!isOpen) 40f else 28f
            val padBottom = if (corridorBottom) 50f else 28f

            data class MappedSeat(val seat: WagonSeatLayout, val px: Float, val py: Float)
            val baseMapped = seats.map { s ->
                val yBoost = if (middleSplitY != null && s.y > middleSplitY) extraMiddleAisle else 0f
                MappedSeat(
                    seat = s,
                    px = padLeft + ((s.x - minX) * scale).toFloat(),
                    py = padTop + ((s.y - minY) * scale).toFloat() + yBoost
                )
            }

            val baseHullW = max(240f, padLeft + ((maxX - minX) * scale).toFloat() + baseSeatW + padRight)
            val baseHullH = max(190f, padTop + ((maxY - minY) * scale).toFloat() + extraMiddleAisle + baseSeatH + padBottom)

            // Detect horizontal vestibule/entrance gaps >= 95.dp in unscaled coordinates
            val vestibuleRanges = remember(baseMapped) {
                val xs = baseMapped.map { it.px }.sorted()
                val cols = ArrayList<Float>()
                for (x in xs) {
                    if (cols.isEmpty() || x - cols.last() > baseSeatW * 0.65f) {
                        cols.add(x)
                    }
                }
                val gaps = ArrayList<Pair<Float, Float>>()
                for (i in 0 until (cols.size - 1)) {
                    val gapStart = cols[i] + baseSeatW
                    val gapEnd = cols[i + 1]
                    if (gapEnd - gapStart >= 95f) {
                        gaps.add((gapStart + 8f) to (gapEnd - 8f))
                    }
                }
                gaps
            }

            val compStats = remember(baseMapped, selectedSegIdx, availByUid) {
                val stats = HashMap<Int, Pair<Int, Int>>() // comp -> (free, total)
                if (!isOpen) {
                    baseMapped.groupBy { it.seat.compartment }.forEach { (comp, group) ->
                        if (comp != null && group.size >= 2) {
                            val free = group.count { seatState("${activeKey}_${it.seat.seatNo}") == "full" }
                            stats[comp] = free to group.size
                        }
                    }
                }
                stats
            }

            var customZoom by remember(activeKey) { mutableStateOf<Float?>(null) }

            // Zoom toggle + scroll/pinch hint row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = when {
                        customZoom != null -> "Skala ${(customZoom!! * 100).roundToInt()}% — uszczypnij lub zresetuj"
                        fitToWidth -> "Dopasowano do szerokości (uszczypnij, aby powiększyć)"
                        else -> "Przesuń schemat w bok (uszczypnij, aby zmienić skalę)"
                    },
                    fontSize = 11.sp,
                    color = colors.textSecondary,
                    modifier = Modifier.weight(1f)
                )
                Surface(
                    onClick = {
                        if (customZoom != null) {
                            customZoom = null
                        } else {
                            val next = !fitToWidth
                            fitToWidth = next
                            prefs.edit().putBoolean("wagon_fit_to_width", next).apply()
                        }
                    },
                    color = if (fitToWidth || customZoom != null) colors.brandNavy else colors.cardTonal,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, if (fitToWidth || customZoom != null) colors.brandNavy else colors.hairline)
                ) {
                    Text(
                        text = when {
                            customZoom != null -> "Reset"
                            fitToWidth -> "Skala 1:1"
                            else -> "Dopasuj"
                        },
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (fitToWidth || customZoom != null) MaterialTheme.colorScheme.onPrimary else colors.textPrimary,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }
            }

            Surface(
                color = colors.canvas,
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, colors.hairline),
                modifier = Modifier.fillMaxWidth()
            ) {
                BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                    val availHullW = max(180f, maxWidth.value - 24f)
                    val fitZoom = if (baseHullW > availHullW) {
                        (availHullW / baseHullW).coerceIn(0.32f, 1f)
                    } else {
                        1f
                    }
                    val zoom = (customZoom ?: if (fitToWidth) fitZoom else 1f).coerceIn(fitZoom, 1.5f)
                    val isFitted = zoom <= fitZoom + 0.015f
                    val seatW = baseSeatW * zoom
                    val seatH = baseSeatH * zoom
                    val hullW = baseHullW * zoom
                    val hullH = baseHullH * zoom
                    val mapped = remember(baseMapped, zoom) {
                        if (zoom == 1f) baseMapped
                        else baseMapped.map { it.copy(px = it.px * zoom, py = it.py * zoom) }
                    }

                    val wagonHScroll = key(activeKey) { rememberScrollState() }
                    val density = LocalDensity.current
                    val viewportPx = with(density) { maxWidth.toPx() }
                    var lastAutoScrollKey by remember { mutableStateOf<String?>(null) }
                    val autoScrollKey = "$activeKey|${selectedStrategy?.rank}|$fitToWidth"

                    LaunchedEffect(autoScrollKey, wagonHScroll.maxValue) {
                        if (!isFitted && customZoom == null && wagonHScroll.maxValue > 0 && lastAutoScrollKey != autoScrollKey) {
                            val targetSeat = mapped.firstOrNull { ms ->
                                val uid = "${activeKey}_${ms.seat.seatNo}"
                                val segs = selectedSeatSegs[uid]
                                segs != null && (selectedSegIdx == null || selectedSegIdx in segs)
                            }
                            if (targetSeat != null) {
                                val centerPx = with(density) { (targetSeat.px + seatW / 2f + 12f).dp.toPx() }
                                val targetOffset = (centerPx - viewportPx / 2f)
                                    .roundToInt()
                                    .coerceIn(0, wagonHScroll.maxValue)
                                wagonHScroll.animateScrollTo(targetOffset)
                            }
                            lastAutoScrollKey = autoScrollKey
                        }
                    }

                    Box(
                        modifier = Modifier
                            .pointerInput(activeKey, fitZoom) {
                                awaitEachGesture {
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val pressed = event.changes.count { it.pressed }
                                        if (pressed == 0) break
                                        if (pressed >= 2) {
                                            val factor = event.calculateZoom()
                                            if (factor != 1f) {
                                                val baseZ = customZoom ?: if (fitToWidth) fitZoom else 1f
                                                customZoom = (baseZ * factor).coerceIn(fitZoom, 1.5f)
                                                event.changes.forEach { it.consume() }
                                            }
                                        }
                                    }
                                }
                            }
                            .then(
                                if (isFitted) Modifier.fillMaxWidth()
                                else Modifier.horizontalScroll(wagonHScroll)
                            )
                            .padding(12.dp),
                        contentAlignment = if (isFitted) Alignment.Center else Alignment.CenterStart
                    ) {
                        Box(
                            modifier = Modifier
                                .width(hullW.dp)
                                .height(hullH.dp)
                                .clip(RoundedCornerShape((22f * zoom).coerceAtLeast(10f).dp))
                                .background(colors.card)
                                .border(
                                    1.5.dp,
                                    colors.hairline,
                                    RoundedCornerShape((22f * zoom).coerceAtLeast(10f).dp)
                                )
                                .pointerInput(activeKey, mapped, seatW, seatH, fitZoom, fitToWidth) {
                                    detectTapGestures(
                                        onTap = { tapOffset ->
                                            val tapX = tapOffset.x / density.density
                                            val tapY = tapOffset.y / density.density
                                            // Exact seat hit first, then generous nearest-seat hit (comfortable tap in fitToWidth)
                                            val directHit = mapped.firstOrNull { ms ->
                                                tapX >= ms.px && tapX <= ms.px + seatW &&
                                                    tapY >= ms.py && tapY <= ms.py + seatH
                                            }
                                            val hit = directHit ?: run {
                                                val maxHitRadius = max(24f, max(seatW, seatH) * 0.85f)
                                                mapped
                                                    .map { ms ->
                                                        val cx = ms.px + seatW / 2f
                                                        val cy = ms.py + seatH / 2f
                                                        ms to hypot((tapX - cx).toDouble(), (tapY - cy).toDouble()).toFloat()
                                                    }
                                                    .filter { (_, d) -> d <= maxHitRadius }
                                                    .minByOrNull { (_, d) -> d }
                                                    ?.first
                                            }
                                            if (hit != null) {
                                                val uid = "${activeKey}_${hit.seat.seatNo}"
                                                inspectedSeatUid = if (inspectedSeatUid == uid) null else uid
                                            }
                                        },
                                        onDoubleTap = {
                                            customZoom = if (customZoom != null || !fitToWidth) {
                                                if (customZoom != null) null else fitZoom
                                            } else {
                                                1.0f
                                            }
                                        }
                                    )
                                }
                        ) {
                            // Outer window strips + labels
                            val winBarColor = colors.brandNavy.copy(alpha = 0.22f)
                            val winStripHorizPad = (20f * zoom).dp
                            if (isOpen) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopCenter)
                                        .padding(top = 2.dp, start = winStripHorizPad, end = winStripHorizPad)
                                        .fillMaxWidth()
                                        .height(3.dp)
                                        .clip(RoundedCornerShape(2.dp))
                                        .background(winBarColor)
                                )
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .padding(bottom = 2.dp, start = winStripHorizPad, end = winStripHorizPad)
                                        .fillMaxWidth()
                                        .height(3.dp)
                                        .clip(RoundedCornerShape(2.dp))
                                        .background(winBarColor)
                                )
                                if (zoom >= 0.65f) {
                                    Text(
                                        text = "OKNA",
                                        fontSize = (9f * zoom).coerceAtLeast(7f).sp,
                                        fontWeight = FontWeight.Bold,
                                        color = colors.textSecondary,
                                        modifier = Modifier.align(Alignment.TopCenter).padding(top = 6.dp)
                                    )
                                    Text(
                                        text = "OKNA",
                                        fontSize = (9f * zoom).coerceAtLeast(7f).sp,
                                        fontWeight = FontWeight.Bold,
                                        color = colors.textSecondary,
                                        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 6.dp)
                                    )
                                }
                            } else if (corridorBottom) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopCenter)
                                        .padding(top = 2.dp, start = winStripHorizPad, end = winStripHorizPad)
                                        .fillMaxWidth()
                                        .height(3.dp)
                                        .clip(RoundedCornerShape(2.dp))
                                        .background(winBarColor)
                                )
                                if (zoom >= 0.65f) {
                                    Text(
                                        text = "OKNA",
                                        fontSize = (9f * zoom).coerceAtLeast(7f).sp,
                                        fontWeight = FontWeight.Bold,
                                        color = colors.textSecondary,
                                        modifier = Modifier.align(Alignment.TopCenter).padding(top = 6.dp)
                                    )
                                }
                            } else {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .padding(bottom = 2.dp, start = winStripHorizPad, end = winStripHorizPad)
                                        .fillMaxWidth()
                                        .height(3.dp)
                                        .clip(RoundedCornerShape(2.dp))
                                        .background(winBarColor)
                                )
                                if (zoom >= 0.65f) {
                                    Text(
                                        text = "OKNA",
                                        fontSize = (9f * zoom).coerceAtLeast(7f).sp,
                                        fontWeight = FontWeight.Bold,
                                        color = colors.textSecondary,
                                        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 6.dp)
                                    )
                                }
                            }

                            // Corridor band
                            if (isOpen && layout.corridor.y1 != null && layout.corridor.y2 != null) {
                                val cy1 = (padTop + ((layout.corridor.y1 - minY) * scale).toFloat() + baseSeatH + 3f) * zoom
                                val cy2 = (padTop + ((layout.corridor.y2 - minY) * scale).toFloat() + extraMiddleAisle - 3f) * zoom
                                val ch = max(14f * zoom, cy2 - cy1)
                                Box(
                                    modifier = Modifier
                                        .offset(x = (14f * zoom).dp, y = cy1.dp)
                                        .width((hullW - 28f * zoom).dp)
                                        .height(ch.dp)
                                        .clip(RoundedCornerShape((8f * zoom).dp))
                                        .background(colors.cardTonal),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (zoom >= 0.6f) {
                                        Text(
                                            "KORYTARZ",
                                            fontSize = (9f * zoom).coerceAtLeast(7f).sp,
                                            fontWeight = FontWeight.Bold,
                                            color = colors.textSecondary
                                        )
                                    }
                                }
                            } else if (corridorBottom) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .padding(bottom = (10f * zoom).dp, start = (14f * zoom).dp, end = (14f * zoom).dp)
                                        .fillMaxWidth()
                                        .height((22f * zoom).coerceAtLeast(12f).dp)
                                        .clip(RoundedCornerShape((8f * zoom).dp))
                                        .background(colors.cardTonal),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (zoom >= 0.6f) {
                                        Text(
                                            "KORYTARZ",
                                            fontSize = (9f * zoom).coerceAtLeast(7f).sp,
                                            fontWeight = FontWeight.Bold,
                                            color = colors.textSecondary
                                        )
                                    }
                                }
                            } else {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopCenter)
                                        .padding(top = (10f * zoom).dp, start = (14f * zoom).dp, end = (14f * zoom).dp)
                                        .fillMaxWidth()
                                        .height((22f * zoom).coerceAtLeast(12f).dp)
                                        .clip(RoundedCornerShape((8f * zoom).dp))
                                        .background(colors.cardTonal),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (zoom >= 0.6f) {
                                        Text(
                                            "KORYTARZ",
                                            fontSize = (9f * zoom).coerceAtLeast(7f).sp,
                                            fontWeight = FontWeight.Bold,
                                            color = colors.textSecondary
                                        )
                                    }
                                }
                            }

                            // Vestibule / Entrance bands for gaps >= 95.dp
                            vestibuleRanges.forEach { (gxStart, gxEnd) ->
                                val vx = gxStart * zoom
                                val vw = max(18f * zoom, (gxEnd - gxStart) * zoom)
                                Box(
                                    modifier = Modifier
                                        .offset(x = vx.dp, y = (16f * zoom).dp)
                                        .width(vw.dp)
                                        .height((hullH - 32f * zoom).coerceAtLeast(40f).dp)
                                        .clip(RoundedCornerShape((8f * zoom).dp))
                                        .background(colors.cardTonal.copy(alpha = 0.55f))
                                        .border(1.dp, colors.hairline.copy(alpha = 0.7f), RoundedCornerShape((8f * zoom).dp)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (zoom >= 0.65f) {
                                        Text(
                                            text = "Wejście",
                                            fontSize = (9f * zoom).coerceAtLeast(7f).sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = colors.textSecondary
                                        )
                                    }
                                }
                            }

                            // Compartment boxes (for compartment cars)
                            if (!isOpen) {
                                mapped.groupBy { it.seat.compartment }.forEach { (comp, group) ->
                                    if (comp != null && group.size >= 2) {
                                        val gx1 = group.minOf { it.px } - 6f * zoom
                                        val gy1 = group.minOf { it.py } - 18f * zoom
                                        val gx2 = group.maxOf { it.px } + seatW + 6f * zoom
                                        val gy2 = group.maxOf { it.py } + seatH + 6f * zoom
                                        val (freeCnt, totCnt) = compStats[comp] ?: (0 to group.size)
                                        val isEmpty = freeCnt == totCnt
                                        Box(
                                            modifier = Modifier
                                                .offset(x = gx1.dp, y = gy1.dp)
                                                .width((gx2 - gx1).dp)
                                                .height((gy2 - gy1).dp)
                                                .clip(RoundedCornerShape((10f * zoom).dp))
                                                .background(
                                                    if (isEmpty) colors.seatEmerald.copy(alpha = 0.08f)
                                                    else colors.cardTonal.copy(alpha = 0.35f)
                                                )
                                                .border(
                                                    width = if (isEmpty) 1.5.dp else 1.dp,
                                                    color = if (isEmpty) colors.seatEmerald else colors.hairline,
                                                    shape = RoundedCornerShape((10f * zoom).dp)
                                                )
                                        ) {
                                            if (zoom >= 0.55f) {
                                                Row(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .padding(horizontal = (6f * zoom).dp, vertical = 2.dp),
                                                    horizontalArrangement = Arrangement.SpaceBetween
                                                ) {
                                                    Text(
                                                        "P.$comp",
                                                        fontSize = (9f * zoom).coerceAtLeast(7f).sp,
                                                        fontWeight = FontWeight.Bold,
                                                        color = if (isEmpty) colors.seatEmerald else colors.textSecondary
                                                    )
                                                    Text(
                                                        if (isEmpty) "Pusty" else "$freeCnt/$totCnt",
                                                        fontSize = (9f * zoom).coerceAtLeast(7f).sp,
                                                        fontWeight = FontWeight.Bold,
                                                        color = if (isEmpty) colors.seatEmerald else colors.textSecondary
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            // Seats
                            val activeCarInt = activeKey.toIntOrNull()
                            val isActiveCarExcluded = activeCarInt != null && activeCarInt in excludedCarriages
                            mapped.forEach { ms ->
                                val uid = "${activeKey}_${ms.seat.seatNo}"
                                val isExcluded = isActiveCarExcluded || uid in excludedSeats
                                val state = seatState(uid)
                                val selSet = selectedSeatSegs[uid]
                                val isSelected = !isExcluded && selSet != null && (selectedSegIdx == null || selectedSegIdx in selSet)
                                val isSpecial = ms.seat.tags.any { GrmParser.isRestrictedTag(it) }
                                val hasTable = GrmParser.TAG_TABLE in ms.seat.tags
                                val isSolo = !isExcluded && state == "full" && neighborsAllFree(activeKey, ms.seat)
                                val isInspected = inspectedSeatUid == uid

                                val bgColor = when {
                                    isExcluded -> colors.errorContainer.copy(alpha = 0.45f)
                                    isSelected -> colors.accent
                                    state == "full" && isSpecial -> colors.corridorAmber.copy(alpha = 0.2f)
                                    state == "full" -> colors.seatEmerald.copy(alpha = 0.18f)
                                    state == "partial" -> colors.corridorAmber.copy(alpha = 0.16f)
                                    else -> colors.cardTonal
                                }
                                val borderColor = when {
                                    isInspected -> colors.textPrimary
                                    isExcluded -> colors.errorRed.copy(alpha = 0.7f)
                                    isSelected -> colors.accent
                                    state == "full" && isSpecial -> colors.corridorAmber
                                    state == "full" -> colors.seatEmerald
                                    state == "partial" -> colors.corridorAmber
                                    else -> colors.hairline
                                }
                                val textColor = when {
                                    isExcluded -> colors.errorRed
                                    isSelected -> Color.White
                                    state == "full" && isSpecial -> colors.corridorAmber
                                    state == "full" -> colors.seatEmerald
                                    state == "partial" -> colors.corridorAmber
                                    else -> colors.textSecondary
                                }
                                val alphaVal = if ((state == "occupied" || isExcluded) && !isSelected && !isInspected) 0.48f else 1f
                                val cornerDp = (8f * zoom).coerceAtLeast(4f).dp

                                Box(
                                    modifier = Modifier
                                        .offset(x = ms.px.dp, y = ms.py.dp)
                                        .width(seatW.dp)
                                        .height(seatH.dp)
                                        .alpha(alphaVal)
                                        .clip(RoundedCornerShape(cornerDp))
                                        .background(bgColor)
                                        .border(if (isInspected || isSelected) 2.dp else 1.dp, borderColor, RoundedCornerShape(cornerDp)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    val seatFontSp = minOf(11f * zoom, seatH * 0.58f).coerceIn(6.2f, 11.5f)
                                    Text(
                                        text = ms.seat.seatNo,
                                        style = TextStyle(
                                            fontSize = seatFontSp.sp,
                                            lineHeight = seatFontSp.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = textColor,
                                            textDecoration = if (isExcluded) TextDecoration.LineThrough else TextDecoration.None,
                                            platformStyle = PlatformTextStyle(includeFontPadding = false)
                                        ),
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                    if (isSolo && !isSelected) {
                                        Box(
                                            modifier = Modifier
                                                .align(Alignment.TopEnd)
                                                .padding((3f * zoom).coerceAtLeast(1.5f).dp)
                                                .size((6f * zoom).coerceAtLeast(3.5f).dp)
                                                .clip(CircleShape)
                                                .background(colors.seatEmerald)
                                        )
                                    }
                                    if (isSpecial) {
                                        Box(
                                            modifier = Modifier
                                                .align(Alignment.TopStart)
                                                .padding((3f * zoom).coerceAtLeast(1.5f).dp)
                                                .size((5f * zoom).coerceAtLeast(3f).dp)
                                                .clip(RoundedCornerShape(1.5.dp))
                                                .background(if (isSelected) Color.White else colors.corridorAmber)
                                        )
                                    }
                                    if (hasTable) {
                                        Box(
                                            modifier = Modifier
                                                .align(Alignment.BottomCenter)
                                                .padding(bottom = (1.5f * zoom).coerceAtLeast(1f).dp)
                                                .width((14f * zoom).coerceAtLeast(6f).dp)
                                                .height((2.5f * zoom).coerceAtLeast(1.8f).dp)
                                                .clip(RoundedCornerShape(1.dp))
                                                .background(if (isSelected) Color.White.copy(alpha = 0.85f) else colors.brandNavy.copy(alpha = 0.72f))
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Seat Inspector Card
            val inspectedEntry = inspectedSeatUid?.let { uid ->
                val sNo = uid.substringAfter("_")
                seats.firstOrNull { it.seatNo == sNo }
            }
            Surface(
                color = colors.cardTonal,
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, colors.hairline),
                modifier = Modifier.fillMaxWidth()
            ) {
                if (inspectedEntry == null) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = "Kliknij dowolny fotel na schemacie, aby sprawdzić tagi miejsca (okno, korytarz, stolik), status miejsca obok i obłożenie przedziału.",
                            fontSize = 12.sp,
                            color = colors.textSecondary
                        )
                        if (layout.source == "synthesized") {
                            Text(
                                text = "Układ poglądowy (brak pełnego schematu e-IC) — miejsca zajęte mogą nie być widoczne.",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                color = colors.corridorAmber
                            )
                        }
                    }
                } else {
                    val uid = "${activeKey}_${inspectedEntry.seatNo}"
                    val arr = availByUid[uid]
                    val nbrs = inspectedEntry.neighbors
                    val freeNbrSegs = if (nbrs.isEmpty()) 0 else {
                        (0 until segments.size).count { sIdx ->
                            nbrs.all { n -> availByUid["${activeKey}_$n"]?.getOrNull(sIdx) == true }
                        }
                    }
                    val nbrText = when {
                        nbrs.isEmpty() -> "Brak danych o miejscu obok"
                        freeNbrSegs == segments.size && segments.isNotEmpty() ->
                            "Miejsce obok (${nbrs.joinToString(", ") { "m. $it" }}) wolne na całej trasie ($freeNbrSegs/${segments.size})"
                        freeNbrSegs > 0 ->
                            "Miejsce obok (${nbrs.joinToString(", ") { "m. $it" }}) wolne na $freeNbrSegs/${segments.size} odc."
                        else ->
                            "Miejsce obok (${nbrs.joinToString(", ") { "m. $it" }}) zajęte"
                    }
                    val compText = if (!isOpen && inspectedEntry.compartment != null) {
                        val (fc, tc) = compStats[inspectedEntry.compartment] ?: (0 to 0)
                        if (tc > 0) "Przedział ${inspectedEntry.compartment}: $fc/$tc wolnych${if (fc == tc) " (pusty)" else ""}" else null
                    } else null

                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Wagon $activeKey · Miejsce ${inspectedEntry.seatNo}",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = colors.textPrimary
                                )
                                if (compText != null) {
                                    Text(
                                        text = compText,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = colors.seatEmerald
                                    )
                                }
                            }
                            Surface(
                                onClick = {
                                    copySeatToClipboard(context, "Wagon $activeKey, miejsce ${inspectedEntry.seatNo}")
                                },
                                color = colors.card,
                                shape = RoundedCornerShape(9.dp),
                                border = BorderStroke(1.dp, colors.hairline)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.ContentCopy,
                                        contentDescription = "Kopiuj numer wagonu i miejsca",
                                        tint = colors.brandNavy,
                                        modifier = Modifier.size(13.dp)
                                    )
                                    Text(
                                        text = "Kopiuj",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = colors.brandNavy
                                    )
                                }
                            }
                        }
                        if (inspectedEntry.tags.isNotEmpty()) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                inspectedEntry.tags.distinct().forEach { tag ->
                                    val restricted = GrmParser.isRestrictedTag(tag)
                                    Surface(
                                        color = if (restricted) colors.corridorAmberContainer else colors.card,
                                        shape = RoundedCornerShape(8.dp),
                                        border = BorderStroke(
                                            1.dp,
                                            if (restricted) colors.corridorAmber.copy(alpha = 0.5f) else colors.hairline
                                        )
                                    ) {
                                        Text(
                                            text = GrmParser.formatSeatTagPl(tag),
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = if (restricted) colors.corridorAmber else colors.textPrimary,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                        )
                                    }
                                }
                            }
                        }
                        Text(
                            text = nbrText,
                            fontSize = 12.sp,
                            color = if (freeNbrSegs == segments.size && nbrs.isNotEmpty()) colors.seatEmerald else colors.textSecondary
                        )
                        val activeCarNo = activeKey.toIntOrNull()
                        val seatIsExcluded = uid in excludedSeats
                        val carIsExcluded = activeCarNo != null && activeCarNo in excludedCarriages
                        if (onExcludeSeat != null || (onExcludeCarriage != null && activeCarNo != null)) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                if (onExcludeSeat != null) {
                                    Surface(
                                        onClick = { onExcludeSeat(uid) },
                                        enabled = !seatIsExcluded,
                                        color = if (seatIsExcluded) colors.errorContainer else colors.card,
                                        shape = RoundedCornerShape(9.dp),
                                        border = BorderStroke(
                                            1.dp,
                                            if (seatIsExcluded) colors.errorRed else colors.corridorAmber.copy(alpha = 0.65f)
                                        )
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Block,
                                                contentDescription = null,
                                                tint = if (seatIsExcluded) colors.errorRed else colors.corridorAmber,
                                                modifier = Modifier.size(13.dp)
                                            )
                                            Text(
                                                text = if (seatIsExcluded) "Miejsce wykluczone" else "Zajęte (wyklucz fotel)",
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = if (seatIsExcluded) colors.errorRed else colors.corridorAmber
                                            )
                                        }
                                    }
                                }
                                if (onExcludeCarriage != null && activeCarNo != null) {
                                    Surface(
                                        onClick = { onExcludeCarriage(activeCarNo) },
                                        enabled = !carIsExcluded,
                                        color = if (carIsExcluded) colors.errorContainer else colors.card,
                                        shape = RoundedCornerShape(9.dp),
                                        border = BorderStroke(
                                            1.dp,
                                            if (carIsExcluded) colors.errorRed else colors.errorRed.copy(alpha = 0.6f)
                                        )
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.Block,
                                                contentDescription = null,
                                                tint = colors.errorRed,
                                                modifier = Modifier.size(13.dp)
                                            )
                                            Text(
                                                text = if (carIsExcluded) "Wagon $activeKey wykluczony" else "Brak wagonu $activeKey",
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = colors.errorRed
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        if (layout.source == "synthesized") {
                            Text(
                                text = "Układ poglądowy (brak pełnego schematu e-IC) — miejsca zajęte mogą nie być widoczne.",
                                fontSize = 11.sp,
                                color = colors.corridorAmber
                            )
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            segments.forEachIndexed { idx, seg ->
                                val free = arr?.getOrNull(idx) == true
                                Surface(
                                    onClick = { selectedSegIdx = idx },
                                    color = if (free) colors.seatEmerald.copy(alpha = 0.14f) else colors.card,
                                    shape = RoundedCornerShape(8.dp),
                                    border = BorderStroke(1.dp, if (free) colors.seatEmerald else colors.hairline)
                                ) {
                                    Text(
                                        text = "${seg.fromStation} -> ${seg.toStation}: ${if (free) "Wolne" else "Zajęte"}",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (free) colors.seatEmerald else colors.textSecondary,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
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

@Composable
private fun WagonLegendDot(color: Color, label: String) {
    val colors = LocalRailColors.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(color)
        )
        Text(text = label, fontSize = 11.sp, color = colors.textSecondary)
    }
}
