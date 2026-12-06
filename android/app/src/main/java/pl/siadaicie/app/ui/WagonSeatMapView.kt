package pl.siadaicie.app.ui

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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pl.siadaicie.app.domain.FullTrainAvailabilityMap
import pl.siadaicie.app.domain.WagonLayout
import pl.siadaicie.app.domain.WagonSeatLayout
import pl.siadaicie.app.optimizer.OptimizationStrategy
import pl.siadaicie.app.scraper.GrmParser
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WagonSeatMapView(
    map: FullTrainAvailabilityMap,
    selectedStrategy: OptimizationStrategy?,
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

    var selectedCarriage by remember(orderedCarriages, strategyCarriages) {
        mutableStateOf(strategyCarriages.firstOrNull { it in resolvedLayouts } ?: orderedCarriages.firstOrNull())
    }
    var selectedSegIdx by remember(segments.size) { mutableStateOf<Int?>(null) } // null = Cała trasa
    var inspectedSeatUid by remember(selectedCarriage) { mutableStateOf<String?>(null) }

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
        // Carriage selector strip in real train order
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            orderedCarriages.forEach { cKey ->
                val lay = resolvedLayouts[cKey] ?: return@forEach
                val isOpen = lay.layoutType == "open"
                val freeCnt = lay.seats.count { seatState("${cKey}_${it.seatNo}") == "full" }
                val isActive = cKey == selectedCarriage
                val inStrat = cKey in strategyCarriages
                Surface(
                    onClick = {
                        selectedCarriage = cKey
                        inspectedSeatUid = null
                    },
                    color = if (isActive) colors.accent.copy(alpha = 0.14f) else colors.cardTonal,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(
                        width = if (isActive) 1.5.dp else 1.dp,
                        color = if (isActive) colors.accent else colors.hairline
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
                                text = "Wag. $cKey ($freeCnt)",
                                fontSize = 12.sp,
                                fontWeight = if (isActive) FontWeight.Bold else FontWeight.SemiBold,
                                color = if (isActive) colors.accent else colors.textPrimary
                            )
                        }
                        Text(
                            text = if (isOpen) "Bezprzedziałowy" else "Przedziałowy",
                            fontSize = 10.sp,
                            color = colors.textSecondary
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
            WagonLegendDot(colors.seatEmerald, "Wolne / pusto obok")
            WagonLegendDot(colors.corridorAmber, "Częściowo / Specjalne")
            WagonLegendDot(colors.textSecondary.copy(alpha = 0.4f), "Zajęte")
        }

        // Horizontal wagon hull
        val activeKey = selectedCarriage!!
        val layout = resolvedLayouts[activeKey]!!
        val seats = layout.seats
        val isOpen = layout.layoutType == "open"

        if (seats.isNotEmpty()) {
            val seatW = 40f
            val seatH = 34f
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
                val scaledGap = ((layout.corridor.y2 - layout.corridor.y1) * scale - seatH).toFloat()
                if (scaledGap < 36f) extraMiddleAisle = 36f - scaledGap
                (layout.corridor.y1 + layout.corridor.y2) / 2.0
            } else null

            val padLeft = 24f
            val padRight = 24f
            val padTop = if (corridorTop) 48f else if (!isOpen) 40f else 26f
            val padBottom = if (corridorBottom) 48f else 26f

            data class MappedSeat(val seat: WagonSeatLayout, val px: Float, val py: Float)
            val mapped = seats.map { s ->
                val yBoost = if (middleSplitY != null && s.y > middleSplitY) extraMiddleAisle else 0f
                MappedSeat(
                    seat = s,
                    px = padLeft + ((s.x - minX) * scale).toFloat(),
                    py = padTop + ((s.y - minY) * scale).toFloat() + yBoost
                )
            }

            val hullW = max(240f, padLeft + ((maxX - minX) * scale).toFloat() + seatW + padRight)
            val hullH = max(185f, padTop + ((maxY - minY) * scale).toFloat() + extraMiddleAisle + seatH + padBottom)

            val compStats = remember(mapped, selectedSegIdx, availByUid) {
                val stats = HashMap<Int, Pair<Int, Int>>() // comp -> (free, total)
                if (!isOpen) {
                    mapped.groupBy { it.seat.compartment }.forEach { (comp, group) ->
                        if (comp != null && group.size >= 2) {
                            val free = group.count { seatState("${activeKey}_${it.seat.seatNo}") == "full" }
                            stats[comp] = free to group.size
                        }
                    }
                }
                stats
            }

            Surface(
                color = colors.canvas,
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, colors.hairline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Box(
                    modifier = Modifier
                        .horizontalScroll(rememberScrollState())
                        .padding(12.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .width(hullW.dp)
                            .height(hullH.dp)
                            .clip(RoundedCornerShape(22.dp))
                            .background(colors.card)
                            .border(1.5.dp, colors.hairline, RoundedCornerShape(22.dp))
                    ) {
                        // Outer window label
                        if (isOpen) {
                            Text(
                                text = "OKNA",
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold,
                                color = colors.textSecondary,
                                modifier = Modifier.align(Alignment.TopCenter).padding(top = 4.dp)
                            )
                            Text(
                                text = "OKNA",
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold,
                                color = colors.textSecondary,
                                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 4.dp)
                            )
                        } else if (corridorBottom) {
                            Text(
                                text = "OKNA",
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold,
                                color = colors.textSecondary,
                                modifier = Modifier.align(Alignment.TopCenter).padding(top = 4.dp)
                            )
                        } else {
                            Text(
                                text = "OKNA",
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold,
                                color = colors.textSecondary,
                                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 4.dp)
                            )
                        }

                        // Corridor band
                        if (isOpen && layout.corridor.y1 != null && layout.corridor.y2 != null) {
                            val cy1 = padTop + ((layout.corridor.y1 - minY) * scale).toFloat() + seatH + 3f
                            val cy2 = padTop + ((layout.corridor.y2 - minY) * scale).toFloat() + extraMiddleAisle - 3f
                            val ch = max(18f, cy2 - cy1)
                            Box(
                                modifier = Modifier
                                    .offset(x = 14.dp, y = cy1.dp)
                                    .width((hullW - 28f).dp)
                                    .height(ch.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(colors.cardTonal),
                                contentAlignment = Alignment.Center
                            ) {
                                Text("KORYTARZ", fontSize = 9.sp, fontWeight = FontWeight.Bold, color = colors.textSecondary)
                            }
                        } else if (corridorBottom) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(bottom = 10.dp, start = 14.dp, end = 14.dp)
                                    .fillMaxWidth()
                                    .height(22.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(colors.cardTonal),
                                contentAlignment = Alignment.Center
                            ) {
                                Text("KORYTARZ", fontSize = 9.sp, fontWeight = FontWeight.Bold, color = colors.textSecondary)
                            }
                        } else {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .padding(top = 10.dp, start = 14.dp, end = 14.dp)
                                    .fillMaxWidth()
                                    .height(22.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(colors.cardTonal),
                                contentAlignment = Alignment.Center
                            ) {
                                Text("KORYTARZ", fontSize = 9.sp, fontWeight = FontWeight.Bold, color = colors.textSecondary)
                            }
                        }

                        // Compartment boxes (for compartment cars)
                        if (!isOpen) {
                            mapped.groupBy { it.seat.compartment }.forEach { (comp, group) ->
                                if (comp != null && group.size >= 2) {
                                    val gx1 = group.minOf { it.px } - 6f
                                    val gy1 = group.minOf { it.py } - 18f
                                    val gx2 = group.maxOf { it.px } + seatW + 6f
                                    val gy2 = group.maxOf { it.py } + seatH + 6f
                                    val (freeCnt, totCnt) = compStats[comp] ?: (0 to group.size)
                                    val isEmpty = freeCnt == totCnt
                                    Box(
                                        modifier = Modifier
                                            .offset(x = gx1.dp, y = gy1.dp)
                                            .width((gx2 - gx1).dp)
                                            .height((gy2 - gy1).dp)
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(if (isEmpty) colors.seatEmerald.copy(alpha = 0.08f) else colors.cardTonal.copy(alpha = 0.35f))
                                            .border(
                                                width = if (isEmpty) 1.5.dp else 1.dp,
                                                color = if (isEmpty) colors.seatEmerald else colors.hairline,
                                                shape = RoundedCornerShape(10.dp)
                                            )
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Text("P.$comp", fontSize = 9.sp, fontWeight = FontWeight.Bold, color = if (isEmpty) colors.seatEmerald else colors.textSecondary)
                                            Text(if (isEmpty) "Pusty" else "$freeCnt/$totCnt", fontSize = 9.sp, fontWeight = FontWeight.Bold, color = if (isEmpty) colors.seatEmerald else colors.textSecondary)
                                        }
                                    }
                                }
                            }
                        }

                        // Seats
                        mapped.forEach { ms ->
                            val uid = "${activeKey}_${ms.seat.seatNo}"
                            val state = seatState(uid)
                            val selSet = selectedSeatSegs[uid]
                            val isSelected = selSet != null && (selectedSegIdx == null || selectedSegIdx in selSet)
                            val isSpecial = ms.seat.tags.any { GrmParser.isRestrictedTag(it) }
                            val isSolo = state == "full" && neighborsAllFree(activeKey, ms.seat)
                            val isInspected = inspectedSeatUid == uid

                            val bgColor = when {
                                isSelected -> colors.accent
                                state == "full" && isSpecial -> colors.corridorAmber.copy(alpha = 0.2f)
                                state == "full" -> colors.seatEmerald.copy(alpha = 0.18f)
                                state == "partial" -> colors.corridorAmber.copy(alpha = 0.16f)
                                else -> colors.cardTonal
                            }
                            val borderColor = when {
                                isInspected -> colors.textPrimary
                                isSelected -> colors.accent
                                state == "full" && isSpecial -> colors.corridorAmber
                                state == "full" -> colors.seatEmerald
                                state == "partial" -> colors.corridorAmber
                                else -> colors.hairline
                            }
                            val textColor = when {
                                isSelected -> Color.White
                                state == "full" && isSpecial -> colors.corridorAmber
                                state == "full" -> colors.seatEmerald
                                state == "partial" -> colors.corridorAmber
                                else -> colors.textSecondary
                            }
                            val alphaVal = if (state == "occupied" && !isSelected && !isInspected) 0.42f else 1f

                            Box(
                                modifier = Modifier
                                    .offset(x = ms.px.dp, y = ms.py.dp)
                                    .width(seatW.dp)
                                    .height(seatH.dp)
                                    .alpha(alphaVal)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(bgColor)
                                    .border(if (isInspected || isSelected) 2.dp else 1.dp, borderColor, RoundedCornerShape(8.dp))
                                    .clickable {
                                        inspectedSeatUid = if (inspectedSeatUid == uid) null else uid
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = ms.seat.seatNo,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = textColor
                                )
                                if (isSolo && !isSelected) {
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.TopEnd)
                                            .padding(3.dp)
                                            .size(6.dp)
                                            .clip(CircleShape)
                                            .background(colors.seatEmerald)
                                    )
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
                    Text(
                        text = "Kliknij dowolny fotel na schemacie, aby sprawdzić status miejsca obok, obłożenie przedziału i dostępność odcinek po odcinku.",
                        fontSize = 12.sp,
                        color = colors.textSecondary,
                        modifier = Modifier.padding(12.dp)
                    )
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
                        Text(
                            text = nbrText,
                            fontSize = 12.sp,
                            color = if (freeNbrSegs == segments.size && nbrs.isNotEmpty()) colors.seatEmerald else colors.textSecondary
                        )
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
