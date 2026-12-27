package pl.siadaicie.app.optimizer

import pl.siadaicie.app.domain.FullTrainAvailabilityMap
import pl.siadaicie.app.domain.RouteHelpers
import pl.siadaicie.app.domain.SeatFilterPrefs
import pl.siadaicie.app.domain.StationInfo
import pl.siadaicie.app.domain.WagonLayout
import pl.siadaicie.app.domain.WagonSeatLayout
import pl.siadaicie.app.scraper.GrmParser
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

enum class OptimizationProfile(val label: String) {
    BALANCED("Zbalansowany"),
    MINIMAL_WALKING("Minimalne chodzenie"),
    MINIMAL_TRANSFERS("Minimum przesiadek"),
    MAX_PRIVACY("Więcej przestrzeni")
}

enum class GroupMode(val label: String) {
    TOGETHER("Razem (obok siebie)"),
    SPLIT_ALLOWED("Jak najdłużej (można osobno)")
}

data class SeatMeta(
    val seatUid: String,
    val carriageNo: Int,
    val seatNo: String,
    val compartmentNo: Int? = null,
    val seatTags: List<String> = emptyList()
)

data class AvailabilityBlock(
    val blockId: String,
    val seat: SeatMeta,
    val startSeg: Int,
    val endSeg: Int,
    val durationMin: Int,
    val isStanding: Boolean = false
)

data class PathStep(
    val seatUid: String,
    val carriageNo: Int,
    val seatNo: String,
    val fromStationIdx: Int,
    val toStationIdx: Int,
    val fromStationName: String,
    val toStationName: String,
    val durationMin: Int,
    val isStanding: Boolean = false,
    val transferInstruction: String? = null,
    val compartment: Int? = null,
    val seatTags: List<String> = emptyList(),
    val alternativeSeatsInSameCarriage: List<String> = emptyList(),
    val bookingUrl: String? = null,
    val standingStatus: String? = null,
    val availableSpecialTags: List<String> = emptyList(),
    val adjacentFreeRatio: Double? = null,
    val compartmentFreeRatio: Double? = null,
    val privacyLabel: String? = null,
    val passengerIndex: Int = 1,
    val groupSeats: List<String> = emptyList(),
    val groupSeatUids: List<String> = emptyList(),
    val proximityLabel: String? = null,
    val departureTime: String = "",
    val arrivalTime: String = "",
    val pricePln: Double? = null
)

data class OptimizationStrategy(
    val rank: Int,
    val title: String,
    val totalScore: Double,
    val transfersCount: Int,
    val totalStandingMin: Int,
    val carriagesUsed: List<Int>,
    val steps: List<PathStep>,
    val ticketsToBuy: List<String>,
    val purchaseInstructions: List<String>,
    val passengerCount: Int = 1,
    val groupMode: GroupMode = GroupMode.TOGETHER,
    val groupSummary: String? = null
)

data class OptimizerConfig(
    val profile: OptimizationProfile = OptimizationProfile.BALANCED,
    val seatFilters: SeatFilterPrefs = SeatFilterPrefs(),
    val wDuration: Double = 1000.0,
    val wFinalBonus: Double = 250.0,
    val pBaseTransfer: Double = 1000.0,
    val pStandingPerMin: Double = 25.0,
    val wWarsCrossingPenalty: Double = 80.0,
    val wPrivacyCompartment: Double = 260.0,
    val wPrivacyAdjacent: Double = 110.0,
    val warsCarriageNo: Int? = null,
    val disconnectedCarriages: List<Pair<Int, Int>> = emptyList(),
    val excludedCarriages: Set<Int> = emptySet(),
    val excludedSeats: Set<String> = emptySet()
)

data class MatrixData(
    val availabilityMatrix: Map<String, List<Int>>,
    val seatsMeta: Map<String, SeatMeta>,
    val stationNames: List<String>,
    val segmentDurations: List<Int>
)

object SeatOptimizer {

    fun parseProfile(raw: String?): OptimizationProfile {
        if (raw.isNullOrBlank()) return OptimizationProfile.BALANCED
        return try {
            OptimizationProfile.valueOf(raw.trim().uppercase())
        } catch (_: IllegalArgumentException) {
            OptimizationProfile.BALANCED
        }
    }

    fun getProfileMultipliers(profile: OptimizationProfile): Pair<Double, Double> {
        return when (profile) {
            OptimizationProfile.BALANCED -> 1.0 to 1.0
            OptimizationProfile.MINIMAL_WALKING -> 4.0 to 1.0
            OptimizationProfile.MINIMAL_TRANSFERS -> 0.5 to 3.0
            OptimizationProfile.MAX_PRIVACY -> 1.0 to 1.0
        }
    }

    fun formatTransfersPl(count: Int): String {
        if (count <= 0) return "bez przesiadek"
        if (count == 1) return "1 przesiadka"
        val mod10 = count % 10
        val mod100 = count % 100
        if (mod10 in 2..4 && mod100 !in 12..14) {
            return "$count przesiadki"
        }
        return "$count przesiadek"
    }

    fun mergeConsecutiveStandingBlocks(path: List<AvailabilityBlock>): List<AvailabilityBlock> {
        val merged = ArrayList<AvailabilityBlock>(path.size)
        for (block in path) {
            val prev = merged.lastOrNull()
            if (block.isStanding && prev != null && prev.isStanding && prev.endSeg == block.startSeg) {
                merged[merged.lastIndex] = AvailabilityBlock(
                    blockId = "STANDING_${prev.startSeg}_${block.endSeg}",
                    seat = prev.seat,
                    startSeg = prev.startSeg,
                    endSeg = block.endSeg,
                    durationMin = prev.durationMin + block.durationMin,
                    isStanding = true
                )
            } else {
                merged.add(block)
            }
        }
        return merged
    }

    private fun findWagonLayout(wagonLayouts: Map<String, WagonLayout>, carriageNo: Int): WagonLayout? {
        if (wagonLayouts.isEmpty()) return null
        return wagonLayouts[carriageNo.toString()]
            ?: wagonLayouts.values.firstOrNull { it.carriageNo == carriageNo }
    }

    private fun layoutHasValidCoordinates(layout: WagonLayout): Boolean {
        if (layout.seats.size < 2) return false
        val minX = layout.seats.minOf { it.x }
        val maxX = layout.seats.maxOf { it.x }
        val minY = layout.seats.minOf { it.y }
        val maxY = layout.seats.maxOf { it.y }
        return (maxX - minX) > 1.0 || (maxY - minY) > 1.0
    }

    private data class CachedLayoutIndex(
        val seatByNo: Map<String, WagonSeatLayout>,
        val neighborsByNo: Map<String, Set<String>>,
        val hasValidCoords: Boolean,
        val dMin: Double
    )

    private fun buildSingleLayoutIndex(layout: WagonLayout): CachedLayoutIndex {
        val byNo = HashMap<String, WagonSeatLayout>(layout.seats.size * 2)
        val nbrByNo = HashMap<String, Set<String>>(layout.seats.size * 2)
        for (s in layout.seats) {
            byNo[s.seatNo] = s
            nbrByNo[s.seatNo] = if (s.neighbors.isEmpty()) emptySet() else s.neighbors.toHashSet()
        }
        val validCoords = layoutHasValidCoordinates(layout)
        val dMin = if (validCoords) computeLayoutDMin(layout) else 32.0
        return CachedLayoutIndex(byNo, nbrByNo, validCoords, dMin)
    }

    private fun buildLayoutIndexMap(wagonLayouts: Map<String, WagonLayout>): Map<Int, CachedLayoutIndex> {
        if (wagonLayouts.isEmpty()) return emptyMap()
        val out = HashMap<Int, CachedLayoutIndex>(wagonLayouts.size * 2)
        for ((cKey, lay) in wagonLayouts) {
            val cNo = if (lay.carriageNo > 0) lay.carriageNo else (cKey.toIntOrNull() ?: continue)
            out[cNo] = buildSingleLayoutIndex(lay)
        }
        return out
    }

    private fun buildCarriageOrderPos(carriageOrder: List<Int>): Map<Int, Int> {
        if (carriageOrder.isEmpty()) return emptyMap()
        val out = HashMap<Int, Int>(carriageOrder.size * 2)
        for (i in carriageOrder.indices) {
            out.putIfAbsent(carriageOrder[i], i)
        }
        return out
    }

    private fun computeLayoutDMin(layout: WagonLayout): Double {
        val seats = layout.seats
        if (seats.size < 2) return 32.0
        val nnDists = ArrayList<Double>(seats.size)
        for (i in seats.indices) {
            var best = Double.POSITIVE_INFINITY
            for (j in seats.indices) {
                if (i == j) continue
                val d = hypot(seats[i].x - seats[j].x, seats[i].y - seats[j].y)
                if (d > 5.0 && d < best) best = d
            }
            if (best.isFinite()) nnDists.add(best)
        }
        if (nnDists.isEmpty()) return 32.0
        nnDists.sort()
        return nnDists[nnDists.size / 2]
    }

    private fun fallbackCompartmentNo(seatNo: String): Int? {
        val sInt = seatNo.toIntOrNull() ?: return null
        return if (sInt >= 10) sInt / 10 else 1
    }

    private fun physicalCarriageDistance(cA: Int, cB: Int, carriageOrder: List<Int>): Int {
        if (carriageOrder.isNotEmpty()) {
            val idxA = carriageOrder.indexOf(cA)
            val idxB = carriageOrder.indexOf(cB)
            if (idxA >= 0 && idxB >= 0) return abs(idxA - idxB)
        }
        return abs(cA - cB)
    }

    fun calculateTransferPenalty(
        seatA: SeatMeta,
        seatB: SeatMeta,
        isStandingB: Boolean,
        config: OptimizerConfig,
        wagonLayouts: Map<String, WagonLayout> = emptyMap(),
        carriageOrder: List<Int> = emptyList()
    ): Double {
        val layoutIndexMap = if (wagonLayouts.isNotEmpty() && seatA.carriageNo == seatB.carriageNo) {
            val lay = findWagonLayout(wagonLayouts, seatA.carriageNo)
            if (lay != null) mapOf(seatA.carriageNo to buildSingleLayoutIndex(lay)) else emptyMap()
        } else {
            emptyMap()
        }
        val carOrderPos = if (carriageOrder.isNotEmpty()) buildCarriageOrderPos(carriageOrder) else emptyMap()
        return calculateTransferPenaltyIndexed(
            seatA = seatA,
            seatB = seatB,
            isStandingB = isStandingB,
            config = config,
            layoutIndexMap = layoutIndexMap,
            carriageOrderPos = carOrderPos
        )
    }

    private fun isDirectPkpNeighborPair(
        seatA: SeatMeta,
        seatB: SeatMeta,
        compA: Int?,
        compB: Int?
    ): Boolean {
        if (compA == null || compA != compB) return false
        val intA = seatA.seatNo.toIntOrNull()
        val intB = seatB.seatNo.toIntOrNull()
        val slots = mutableListOf(1, 2, 3, 4, 5, 6)
        if ((intA != null && intA % 10 in setOf(7, 8)) || (intB != null && intB % 10 in setOf(7, 8))) {
            slots.add(7)
            slots.add(8)
        }
        val compSlots = if (compA >= 1 && ((intA != null && intA >= 10) || (intB != null && intB >= 10))) {
            slots.map { (compA * 10 + it).toString() }
        } else {
            listOf(seatA.seatNo, seatB.seatNo).distinct()
        }
        return seatB.seatNo in GrmParser.pkpCompartmentNeighbors(seatA.seatNo, compSlots) ||
            seatA.seatNo in GrmParser.pkpCompartmentNeighbors(seatB.seatNo, compSlots)
    }

    private fun calculateTransferPenaltyIndexed(
        seatA: SeatMeta,
        seatB: SeatMeta,
        isStandingB: Boolean,
        config: OptimizerConfig,
        layoutIndexMap: Map<Int, CachedLayoutIndex>,
        carriageOrderPos: Map<Int, Int>
    ): Double {
        val (distMult, transferMult) = getProfileMultipliers(config.profile)
        val baseTransfer = config.pBaseTransfer * transferMult

        if (seatA.seatUid == "STANDING" && (isStandingB || seatB.seatUid == "STANDING")) {
            return 0.0
        }
        if (isStandingB || seatA.seatUid == "STANDING" || seatB.seatUid == "STANDING") {
            return baseTransfer + 100.0
        }
        if (seatA.seatUid == seatB.seatUid) {
            return 0.0
        }

        val cA = seatA.carriageNo
        val cB = seatB.carriageNo
        val idxA = carriageOrderPos[cA]
        val idxB = carriageOrderPos[cB]
        val useOrder = idxA != null && idxB != null
        val deltaC = if (useOrder) abs(idxA!! - idxB!!) else abs(cA - cB)

        for ((d1, d2) in config.disconnectedCarriages) {
            val i1 = if (useOrder) carriageOrderPos[d1] else null
            val i2 = if (useOrder) carriageOrderPos[d2] else null
            if (useOrder && i1 != null && i2 != null) {
                val lowI = min(i1, i2)
                val highI = max(i1, i2)
                if (min(idxA!!, idxB!!) <= lowI && max(idxA, idxB) >= highI) {
                    return baseTransfer + 600.0 * distMult
                }
            } else {
                val low = min(d1, d2)
                val high = max(d1, d2)
                if (min(cA, cB) <= low && max(cA, cB) >= high) {
                    return baseTransfer + 600.0 * distMult
                }
            }
        }

        val intA = seatA.seatNo.toIntOrNull()
        val intB = seatB.seatNo.toIntOrNull()

        if (deltaC == 0) {
            val layoutIdx = layoutIndexMap[cA]
            val layoutSeatA = layoutIdx?.seatByNo?.get(seatA.seatNo)
            val layoutSeatB = layoutIdx?.seatByNo?.get(seatB.seatNo)
            val compA = layoutSeatA?.compartment ?: seatA.compartmentNo ?: fallbackCompartmentNo(seatA.seatNo)
            val compB = layoutSeatB?.compartment ?: seatB.compartmentNo ?: fallbackCompartmentNo(seatB.seatNo)

            val isDirectLayoutNeighbor = (layoutSeatA != null && layoutIdx.neighborsByNo[seatA.seatNo]?.contains(seatB.seatNo) == true) ||
                (layoutSeatB != null && layoutIdx.neighborsByNo[seatB.seatNo]?.contains(seatA.seatNo) == true)

            val isDirectPkpNeighbor = if (layoutIdx == null || (layoutSeatA == null && layoutSeatB == null)) {
                isDirectPkpNeighborPair(seatA, seatB, compA, compB)
            } else {
                false
            }

            val hasValidCoords = layoutIdx != null &&
                layoutSeatA != null &&
                layoutSeatB != null &&
                layoutIdx.hasValidCoords
            val dMin = if (hasValidCoords) layoutIdx!!.dMin else 32.0
            val euclid = if (hasValidCoords) hypot(layoutSeatA!!.x - layoutSeatB!!.x, layoutSeatA.y - layoutSeatB.y) else Double.POSITIVE_INFINITY

            val distPenalty = when {
                isDirectLayoutNeighbor || isDirectPkpNeighbor -> {
                    val tie = if (intA != null && intB != null) 0.05 * min(20, abs(intA - intB)) else 0.0
                    4.0 + tie
                }
                (hasValidCoords && dMin > 1.0 && euclid / dMin <= 2.6) || (compA != null && compA == compB) -> {
                    val proximityMetric = if (hasValidCoords && dMin > 1.0) {
                        (euclid / dMin) * 3.5
                    } else if (intA != null && intB != null) {
                        abs(intA - intB).toDouble()
                    } else {
                        4.0
                    }
                    12.0 + min(12.0, proximityMetric)
                }
                else -> {
                    val compDelta = if (compA != null && compB != null) {
                        abs(compA - compB).toDouble()
                    } else if (intA != null && intB != null) {
                        abs(intA - intB) / 10.0
                    } else {
                        1.0
                    }
                    40.0 + min(25.0, compDelta * 5.0)
                }
            }
            return baseTransfer + distPenalty * distMult
        }

        var distPenalty = 100.0 * (deltaC * deltaC).toDouble()
        val wars = config.warsCarriageNo
        if (wars != null) {
            val iW = if (useOrder) carriageOrderPos[wars] else null
            val crossedWars = if (useOrder && iW != null) {
                min(idxA!!, idxB!!) < iW && iW < max(idxA, idxB)
            } else {
                min(cA, cB) < wars && wars < max(cA, cB)
            }
            if (crossedWars) {
                distPenalty += config.wWarsCrossingPenalty
            }
        }
        if (intA != null && intB != null) {
            distPenalty += 0.01 * min(100, abs(intA - intB))
        }
        return baseTransfer + distPenalty * distMult
    }

    data class PrivacyEntry(
        val adjFree: List<Boolean>,
        val compFree: List<Boolean>,
        val neighborUids: List<String>,
        val compUids: List<String>
    )

    private data class PrivacyMetrics(
        val adjRatio: Double?,
        val compRatio: Double?,
        val label: String?
    )

    private fun buildPrivacyContext(
        availabilityMatrix: Map<String, List<Int>>,
        seatsMeta: Map<String, SeatMeta>,
        wagonLayouts: Map<String, WagonLayout>,
        numSegments: Int
    ): Map<String, PrivacyEntry> {
        val layoutNeighbors = HashMap<String, List<String>>()
        val layoutCompMembers = HashMap<Pair<Int, Int>, MutableList<String>>()
        val layoutTypeByCar = HashMap<Int, String>()

        for ((cKey, lay) in wagonLayouts) {
            val cNo = if (lay.carriageNo > 0) lay.carriageNo else (cKey.toIntOrNull() ?: continue)
            layoutTypeByCar[cNo] = lay.layoutType
            for (s in lay.seats) {
                val uid = "${cNo}_${s.seatNo}"
                layoutNeighbors[uid] = s.neighbors.map { "${cNo}_$it" }
                val comp = s.compartment
                if (comp != null) {
                    layoutCompMembers.getOrPut(cNo to comp) { ArrayList() }.add(uid)
                }
            }
        }

        val fallbackCompSeats = HashMap<Pair<Int, Int>, MutableList<String>>()
        for ((_, meta) in seatsMeta) {
            val sInt = meta.seatNo.toIntOrNull()
            val comp = meta.compartmentNo ?: if (sInt != null) { if (sInt >= 10) sInt / 10 else 1 } else null
            if (comp != null) {
                fallbackCompSeats.getOrPut(meta.carriageNo to comp) { ArrayList() }.add(meta.seatNo)
            }
        }

        val out = HashMap<String, PrivacyEntry>(availabilityMatrix.size)
        for (uid in availabilityMatrix.keys) {
            val meta = seatsMeta[uid] ?: continue
            val cNo = meta.carriageNo
            val sInt = meta.seatNo.toIntOrNull()
            val comp = meta.compartmentNo ?: if (sInt != null) { if (sInt >= 10) sInt / 10 else 1 } else null

            val nbrUids = layoutNeighbors[uid] ?: if (comp != null) {
                val compNos = fallbackCompSeats[cNo to comp].orEmpty()
                val fullSlots = if (comp >= 1 && sInt != null && sInt >= 10) {
                    val base = comp * 10
                    (compNos + (1..6).map { (base + it).toString() }).distinct().sorted()
                } else compNos
                GrmParser.pkpCompartmentNeighbors(meta.seatNo, fullSlots).map { "${cNo}_$it" }
            } else emptyList()

            val lType = layoutTypeByCar[cNo] ?: "compartment"
            val compUids = if (lType == "compartment" && comp != null) {
                layoutCompMembers[cNo to comp] ?: if (comp >= 1 && sInt != null && sInt >= 10) {
                    val base = comp * 10
                    (1..6).map { "${cNo}_${base + it}" }
                } else emptyList()
            } else emptyList()

            val adjFree = (0 until numSegments).map { sIdx ->
                nbrUids.isNotEmpty() && nbrUids.all { nUid -> availabilityMatrix[nUid]?.getOrNull(sIdx) == 1 }
            }
            val compFree = (0 until numSegments).map { sIdx ->
                compUids.size >= 2 && compUids.all { cUid -> availabilityMatrix[cUid]?.getOrNull(sIdx) == 1 }
            }
            out[uid] = PrivacyEntry(adjFree, compFree, nbrUids, compUids)
        }
        return out
    }

    private fun computeBlockPrivacyMetrics(
        block: AvailabilityBlock,
        segmentDurations: List<Int>,
        privacyCtx: Map<String, PrivacyEntry>
    ): PrivacyMetrics {
        if (block.isStanding || privacyCtx.isEmpty()) return PrivacyMetrics(null, null, null)
        val entry = privacyCtx[block.seat.seatUid] ?: return PrivacyMetrics(null, null, null)
        var totalDur = 0
        var adjDur = 0
        var compDur = 0
        var segCnt = 0
        var adjSegs = 0
        var compSegs = 0
        for (k in block.startSeg until block.endSeg) {
            if (k >= segmentDurations.size) break
            val d = max(1, segmentDurations[k])
            totalDur += d
            segCnt++
            if (entry.adjFree.getOrNull(k) == true) {
                adjDur += d
                adjSegs++
            }
            if (entry.compFree.getOrNull(k) == true) {
                compDur += d
                compSegs++
            }
        }
        if (totalDur <= 0 || segCnt <= 0) return PrivacyMetrics(null, null, null)
        val adjRatio = if (entry.neighborUids.isNotEmpty()) adjDur.toDouble() / totalDur else null
        val compRatio = if (entry.compUids.size >= 2) compDur.toDouble() / totalDur else null
        val label = when {
            compRatio != null && compSegs == segCnt -> "Pusty przedział"
            compRatio != null && compSegs > 0 -> "Pusty przedział na $compSegs/$segCnt odc."
            adjRatio != null && adjSegs == segCnt -> "Wolne miejsce obok"
            adjRatio != null && adjSegs > 0 -> "Pusto obok na $adjSegs/$segCnt odc."
            else -> null
        }
        return PrivacyMetrics(adjRatio, compRatio, label)
    }

    private data class EquivalenceKey(
        val carriageNo: Int,
        val compartmentNo: Int?,
        val tier: Int,
        val vec: List<Int>,
        val adjFree: List<Boolean> = emptyList(),
        val compFree: List<Boolean> = emptyList()
    )

    fun pruneEquivalentSeats(
        availabilityMatrix: Map<String, List<Int>>,
        seatsMeta: Map<String, SeatMeta>,
        excludedSeats: Set<String>,
        excludedCarriages: Set<Int>,
        seatFilters: SeatFilterPrefs = SeatFilterPrefs(),
        privacyCtx: Map<String, PrivacyEntry> = emptyMap(),
        preservePrivacyDistinct: Boolean = false,
        wagonLayouts: Map<String, WagonLayout> = emptyMap()
    ): Map<String, List<Int>> {
        val candidateUids = ArrayList<String>()
        for (seatUid in availabilityMatrix.keys) {
            if (seatUid in excludedSeats) continue
            val meta = seatsMeta[seatUid] ?: continue
            if (meta.carriageNo in excludedCarriages) continue
            if (!GrmParser.isSeatAllowed(meta.seatTags, seatFilters)) continue
            candidateUids.add(seatUid)
        }
        if (candidateUids.isEmpty()) return emptyMap()

        // Build bidirectional neighbor lookup for handoff-boundary seat preservation
        val neighborLookup = HashMap<String, MutableSet<String>>()
        for ((cKey, lay) in wagonLayouts) {
            val cNo = if (lay.carriageNo > 0) lay.carriageNo else (cKey.toIntOrNull() ?: continue)
            for (s in lay.seats) {
                val u = "${cNo}_${s.seatNo}"
                for (n in s.neighbors) {
                    val v = "${cNo}_$n"
                    neighborLookup.getOrPut(u) { HashSet() }.add(v)
                    neighborLookup.getOrPut(v) { HashSet() }.add(u)
                }
            }
        }
        val seatsByComp = HashMap<Pair<Int, Int>, MutableList<String>>()
        for ((_, meta) in seatsMeta) {
            val comp = meta.compartmentNo ?: fallbackCompartmentNo(meta.seatNo)
            if (comp != null) {
                seatsByComp.getOrPut(meta.carriageNo to comp) { ArrayList() }.add(meta.seatNo)
            }
        }
        for (uid in candidateUids) {
            if (!neighborLookup[uid].isNullOrEmpty()) continue
            val meta = seatsMeta[uid] ?: continue
            val comp = meta.compartmentNo ?: fallbackCompartmentNo(meta.seatNo) ?: continue
            val sInt = meta.seatNo.toIntOrNull()
            val compNos = seatsByComp[meta.carriageNo to comp].orEmpty()
            val fullSlots = if (comp >= 1 && sInt != null && sInt >= 10) {
                val base = comp * 10
                (compNos + (1..6).map { (base + it).toString() }).distinct().sorted()
            } else {
                compNos
            }
            for (n in GrmParser.pkpCompartmentNeighbors(meta.seatNo, fullSlots)) {
                val v = "${meta.carriageNo}_$n"
                neighborLookup.getOrPut(uid) { HashSet() }.add(v)
                neighborLookup.getOrPut(v) { HashSet() }.add(uid)
            }
        }

        val allowedNonExcluded = candidateUids.toHashSet()
        val handoffBoundaryUids = HashSet<String>()
        for (uid in candidateUids) {
            val vecU = availabilityMatrix[uid] ?: continue
            val nbrs = neighborLookup[uid].orEmpty()
            val hasHandoffNeighbor = nbrs.any { v ->
                if (v !in allowedNonExcluded) return@any false
                val vecV = availabilityMatrix[v] ?: return@any false
                if (vecV == vecU) return@any false
                vecU.indices.any { idx -> vecU[idx] == 0 && vecV.getOrNull(idx) == 1 }
            }
            if (hasHandoffNeighbor) {
                handoffBoundaryUids.add(uid)
            }
        }

        val groups = LinkedHashMap<EquivalenceKey, MutableList<String>>()
        for (seatUid in candidateUids) {
            val vec = availabilityMatrix[seatUid] ?: continue
            val meta = seatsMeta[seatUid] ?: continue
            val tier = GrmParser.seatPriorityTier(meta.seatTags)
            val pEntry = if (preservePrivacyDistinct) privacyCtx[seatUid] else null
            val key = EquivalenceKey(
                meta.carriageNo,
                meta.compartmentNo,
                tier,
                vec,
                pEntry?.adjFree.orEmpty(),
                pEntry?.compFree.orEmpty()
            )
            groups.getOrPut(key) { ArrayList() }.add(seatUid)
        }

        val selectedUids = HashSet<String>()
        for ((_, members) in groups) {
            val sortedMembers = members.sortedWith(
                compareBy<String>(
                    { seatsMeta[it]?.seatNo?.toIntOrNull() ?: 999 },
                    { it }
                )
            )
            val kept = LinkedHashSet<String>()
            if (sortedMembers.isNotEmpty()) kept.add(sortedMembers.first())
            if (sortedMembers.size > 1) kept.add(sortedMembers.last())
            for (m in sortedMembers) {
                if (kept.size >= 6) break
                if (m in handoffBoundaryUids) kept.add(m)
            }
            selectedUids.addAll(kept)
        }

        val pruned = LinkedHashMap<String, List<Int>>(selectedUids.size)
        for ((seatUid, vec) in availabilityMatrix) {
            if (seatUid in selectedUids) {
                pruned[seatUid] = vec
            }
        }
        return pruned
    }

    fun generateCandidateBlocks(
        availabilityMatrix: Map<String, List<Int>>,
        seatsMeta: Map<String, SeatMeta>,
        segmentDurations: List<Int>
    ): List<AvailabilityBlock> {
        val numSegments = segmentDurations.size
        val blocks = ArrayList<AvailabilityBlock>()

        for ((seatUid, segVector) in availabilityMatrix) {
            val meta = seatsMeta[seatUid] ?: continue
            for (i in 0 until numSegments) {
                if (segVector[i] != 1) continue
                var currentDur = 0
                for (j in (i + 1)..numSegments) {
                    if (segVector[j - 1] != 1) break
                    currentDur += segmentDurations[j - 1]
                    blocks.add(
                        AvailabilityBlock(
                            blockId = "${seatUid}_${i}_$j",
                            seat = meta,
                            startSeg = i,
                            endSeg = j,
                            durationMin = currentDur,
                            isStanding = false
                        )
                    )
                }
            }
        }

        val standingMeta = SeatMeta(seatUid = "STANDING", carriageNo = 0, seatNo = "KORYTARZ")
        for (i in 0 until numSegments) {
            blocks.add(
                AvailabilityBlock(
                    blockId = "STANDING_${i}_${i + 1}",
                    seat = standingMeta,
                    startSeg = i,
                    endSeg = i + 1,
                    durationMin = segmentDurations[i],
                    isStanding = true
                )
            )
        }
        return blocks
    }

    fun scoreSingleBlock(
        block: AvailabilityBlock,
        totalTripMin: Int,
        numSegments: Int,
        config: OptimizerConfig,
        segmentDurations: List<Int> = emptyList(),
        privacyCtx: Map<String, PrivacyEntry> = emptyMap()
    ): Double {
        if (block.isStanding) {
            val (_, transferMult) = getProfileMultipliers(config.profile)
            return -config.pStandingPerMin * transferMult * block.durationMin
        }
        val ratio = block.durationMin.toDouble() / max(1.0, totalTripMin.toDouble())
        var score = config.wDuration * ratio.pow(1.6)
        if (block.endSeg == numSegments) {
            score += config.wFinalBonus * ratio
        }
        if (config.profile == OptimizationProfile.MAX_PRIVACY && privacyCtx.isNotEmpty() && segmentDurations.isNotEmpty()) {
            val pm = computeBlockPrivacyMetrics(block, segmentDurations, privacyCtx)
            var rawPrivacyBonus = 0.0
            if (pm.compRatio != null && pm.compRatio > 0.0) {
                rawPrivacyBonus += config.wPrivacyCompartment * ratio * pm.compRatio
            }
            if (pm.adjRatio != null && pm.adjRatio > 0.0) {
                rawPrivacyBonus += config.wPrivacyAdjacent * ratio * pm.adjRatio
            }
            val isPartialBlock = block.durationMin < totalTripMin
            score += if (isPartialBlock) min(25.0, rawPrivacyBonus) else rawPrivacyBonus
        }
        score -= GrmParser.seatTierPenalty(block.seat.seatTags)
        return score
    }

    private data class SeatBestEntry(
        val value: Double,
        val blockId: String,
        val seat: SeatMeta
    )

    private data class CarriageBestGroup(
        val carriageNo: Int,
        val maxVal: Double,
        val entries: List<SeatBestEntry>
    )

    private fun buildDirectNeighborUids(
        seatsByCar: Map<Int, List<SeatMeta>>,
        layoutIndexMap: Map<Int, CachedLayoutIndex>
    ): Pair<Map<String, Set<String>>, Set<Int>> {
        val directNbrs = HashMap<String, MutableSet<String>>()
        val tier1BoundedCars = HashSet<Int>()
        for ((cNo, carMetas) in seatsByCar) {
            val uidsBySeatNo = HashMap<String, MutableList<String>>(carMetas.size * 2)
            for (m in carMetas) {
                uidsBySeatNo.getOrPut(m.seatNo) { ArrayList(1) }.add(m.seatUid)
            }
            val layoutIdx = layoutIndexMap[cNo]
            val layoutSeats = layoutIdx?.seatByNo
            val missingByComp = HashMap<Int, MutableList<SeatMeta>>()

            for (m in carMetas) {
                val layoutSeat = layoutSeats?.get(m.seatNo)
                if (layoutSeat != null) {
                    val nbrNos = layoutIdx.neighborsByNo[m.seatNo].orEmpty()
                    for (nNo in nbrNos) {
                        val targetUids = uidsBySeatNo[nNo] ?: continue
                        for (nUid in targetUids) {
                            if (nUid != m.seatUid) {
                                directNbrs.getOrPut(m.seatUid) { HashSet() }.add(nUid)
                                directNbrs.getOrPut(nUid) { HashSet() }.add(m.seatUid)
                            }
                        }
                    }
                } else {
                    val comp = m.compartmentNo ?: fallbackCompartmentNo(m.seatNo)
                    if (comp != null) {
                        missingByComp.getOrPut(comp) { ArrayList() }.add(m)
                    }
                }
            }

            // Exact pairwise PKP compartment fallback for pairs where neither seat exists in wagonLayouts
            for ((comp, compMetas) in missingByComp) {
                val cnt = compMetas.size
                if (cnt < 2) continue
                if (cnt > 16) {
                    tier1BoundedCars.add(cNo)
                    continue
                }
                for (i in 0 until cnt) {
                    val mI = compMetas[i]
                    for (j in (i + 1) until cnt) {
                        val mJ = compMetas[j]
                        if (mI.seatUid == mJ.seatUid) continue
                        if (isDirectPkpNeighborPair(mI, mJ, comp, comp)) {
                            directNbrs.getOrPut(mI.seatUid) { HashSet() }.add(mJ.seatUid)
                            directNbrs.getOrPut(mJ.seatUid) { HashSet() }.add(mI.seatUid)
                        }
                    }
                }
            }
        }
        return directNbrs to tier1BoundedCars
    }

    private fun runFactoredDagDp(
        activeBlocks: List<AvailabilityBlock>,
        numSegments: Int,
        config: OptimizerConfig,
        requireAtLeastOneSeat: Boolean,
        layoutIndexMap: Map<Int, CachedLayoutIndex>,
        carriageOrderPos: Map<Int, Int>,
        scoreFn: (AvailabilityBlock) -> Double
    ): Pair<Double, List<AvailabilityBlock>>? {
        if (numSegments <= 0 || activeBlocks.isEmpty()) return null

        val (distMult, transferMult) = getProfileMultipliers(config.profile)
        val baseTransfer = config.pBaseTransfer * transferMult
        val standSeatPen = if (requireAtLeastOneSeat) {
            config.pBaseTransfer * transferMult * 0.35 + 100.0
        } else {
            baseTransfer + 100.0
        }
        val sameCarNonNbrMinPen = baseTransfer + 12.0 * distMult
        val sameCarTier1MinPen = baseTransfer + 4.0 * distMult

        val crossCarLbCache = HashMap<Long, Double>()
        fun crossCarMinPen(cA: Int, cB: Int): Double {
            val key = (cA.toLong() shl 32) xor (cB.toLong() and 0xffffffffL)
            crossCarLbCache[key]?.let { return it }
            val idxA = carriageOrderPos[cA]
            val idxB = carriageOrderPos[cB]
            val useOrder = idxA != null && idxB != null
            val deltaC = if (useOrder) abs(idxA!! - idxB!!) else abs(cA - cB)

            for ((d1, d2) in config.disconnectedCarriages) {
                val i1 = if (useOrder) carriageOrderPos[d1] else null
                val i2 = if (useOrder) carriageOrderPos[d2] else null
                if (useOrder && i1 != null && i2 != null) {
                    if (min(idxA!!, idxB!!) <= min(i1, i2) && max(idxA, idxB) >= max(i1, i2)) {
                        val v = baseTransfer + 600.0 * distMult
                        crossCarLbCache[key] = v
                        return v
                    }
                } else {
                    if (min(cA, cB) <= min(d1, d2) && max(cA, cB) >= max(d1, d2)) {
                        val v = baseTransfer + 600.0 * distMult
                        crossCarLbCache[key] = v
                        return v
                    }
                }
            }

            var distPen = 100.0 * (deltaC * deltaC).toDouble()
            val wars = config.warsCarriageNo
            if (wars != null) {
                val iW = if (useOrder) carriageOrderPos[wars] else null
                val crossedWars = if (useOrder && iW != null) {
                    min(idxA!!, idxB!!) < iW && iW < max(idxA, idxB)
                } else {
                    min(cA, cB) < wars && wars < max(cA, cB)
                }
                if (crossedWars) distPen += config.wWarsCrossingPenalty
            }
            val v = baseTransfer + distPen * distMult
            crossCarLbCache[key] = v
            return v
        }

        val blocksByStart = Array(numSegments) { ArrayList<AvailabilityBlock>() }
        val blockMap = HashMap<String, AvailabilityBlock>(activeBlocks.size * 2)
        val uniqueSeatsByCar = HashMap<Int, HashMap<String, SeatMeta>>()
        for (b in activeBlocks) {
            if (b.startSeg in 0 until numSegments) {
                blocksByStart[b.startSeg].add(b)
                blockMap[b.blockId] = b
                if (!b.isStanding) {
                    uniqueSeatsByCar.getOrPut(b.seat.carriageNo) { HashMap() }[b.seat.seatUid] = b.seat
                }
            }
        }

        val seatsByCar = HashMap<Int, List<SeatMeta>>(uniqueSeatsByCar.size * 2)
        for ((cNo, seatMap) in uniqueSeatsByCar) {
            seatsByCar[cNo] = seatMap.values.toList()
        }
        val (directNbrs, tier1BoundedCars) = buildDirectNeighborUids(seatsByCar, layoutIndexMap)

        val dp = HashMap<String, Pair<Double, String?>>(activeBlocks.size * 2)
        val dpSeated = if (requireAtLeastOneSeat) HashMap<String, Pair<Double, String?>>(activeBlocks.size * 2) else null

        val bestStandingDp = arrayOfNulls<Pair<Double, String>>(numSegments + 1)
        val bestStandingDpSeated = arrayOfNulls<Pair<Double, String>>(numSegments + 1)
        val bestGlobalSeated = arrayOfNulls<Pair<Double, String>>(numSegments + 1)
        val bestFromByUid = Array<Map<String, SeatBestEntry>>(numSegments + 1) { emptyMap() }
        val carGroups = Array<List<CarriageBestGroup>>(numSegments + 1) { emptyList() }
        val carGroupsMap = Array<Map<Int, CarriageBestGroup>>(numSegments + 1) { emptyMap() }
        val bestContCache = Array(numSegments + 1) { HashMap<String, Pair<Double, String>?>() }

        fun getSeatedContinuation(endSeg: Int, seatU: SeatMeta): Pair<Double, String>? {
            val cacheE = bestContCache[endSeg]
            val uidU = seatU.seatUid
            if (cacheE.containsKey(uidU)) return cacheE[uidU]

            var bestVal = Double.NEGATIVE_INFINITY
            var bestId: String? = null

            val stEntry = bestStandingDp[endSeg]
            if (stEntry != null) {
                val cand = stEntry.first - standSeatPen
                if (cand > bestVal) {
                    bestVal = cand
                    bestId = stEntry.second
                }
            }

            val cU = seatU.carriageNo
            val byUidE = bestFromByUid[endSeg]

            // 1. Check Tier-1 direct neighbors in same carriage first to tighten bound immediately
            val nbrSet = directNbrs[uidU]
            if (nbrSet != null) {
                for (nUid in nbrSet) {
                    val nEntry = byUidE[nUid] ?: continue
                    val pen = calculateTransferPenaltyIndexed(
                        seatA = seatU,
                        seatB = nEntry.seat,
                        isStandingB = false,
                        config = config,
                        layoutIndexMap = layoutIndexMap,
                        carriageOrderPos = carriageOrderPos
                    )
                    val cand = nEntry.value - pen
                    if (cand > bestVal) {
                        bestVal = cand
                        bestId = nEntry.blockId
                    }
                }
            }

            // 2. Check remaining seats in same carriage using exact lower bound (Tier-2 12.0, or Tier-1 4.0 for large fallback comps)
            val sameCarGrp = carGroupsMap[endSeg][cU]
            val sameCarLb = if (cU in tier1BoundedCars) sameCarTier1MinPen else sameCarNonNbrMinPen
            if (sameCarGrp != null && (bestId == null || (sameCarGrp.maxVal - sameCarLb) >= bestVal - 1e-9)) {
                for (entry in sameCarGrp.entries) {
                    if (bestId != null && (entry.value - sameCarLb) < bestVal - 1e-9) break
                    val eUid = entry.seat.seatUid
                    if (eUid == uidU || (nbrSet != null && eUid in nbrSet)) continue
                    val pen = calculateTransferPenaltyIndexed(
                        seatA = seatU,
                        seatB = entry.seat,
                        isStandingB = false,
                        config = config,
                        layoutIndexMap = layoutIndexMap,
                        carriageOrderPos = carriageOrderPos
                    )
                    val cand = entry.value - pen
                    if (cand > bestVal) {
                        bestVal = cand
                        bestId = entry.blockId
                    }
                }
            }

            // 3. Check other carriages using exact cross-carriage lower bound
            for (grp in carGroups[endSeg]) {
                if (grp.carriageNo == cU) continue
                val minPen = crossCarMinPen(cU, grp.carriageNo)
                if (bestId != null && (grp.maxVal - minPen) < bestVal - 1e-9) continue
                for (entry in grp.entries) {
                    if (bestId != null && (entry.value - minPen) < bestVal - 1e-9) break
                    val pen = calculateTransferPenaltyIndexed(
                        seatA = seatU,
                        seatB = entry.seat,
                        isStandingB = false,
                        config = config,
                        layoutIndexMap = layoutIndexMap,
                        carriageOrderPos = carriageOrderPos
                    )
                    val cand = entry.value - pen
                    if (cand > bestVal) {
                        bestVal = cand
                        bestId = entry.blockId
                    }
                }
            }

            val res = if (bestId != null) bestVal to bestId else null
            cacheE[uidU] = res
            return res
        }

        for (sIdx in (numSegments - 1) downTo 0) {
            for (b in blocksByStart[sIdx]) {
                val bScore = scoreFn(b)
                if (b.endSeg == numSegments) {
                    dp[b.blockId] = bScore to null
                    if (dpSeated != null && !b.isStanding) {
                        dpSeated[b.blockId] = bScore to null
                    }
                    continue
                }

                val eSeg = b.endSeg
                if (b.isStanding) {
                    var bestVal = Double.NEGATIVE_INFINITY
                    var bestId: String? = null
                    val stDp = bestStandingDp[eSeg]
                    if (stDp != null && stDp.first > bestVal) {
                        bestVal = stDp.first
                        bestId = stDp.second
                    }
                    val gs = bestGlobalSeated[eSeg]
                    if (gs != null) {
                        val cand = gs.first - standSeatPen
                        if (cand > bestVal) {
                            bestVal = cand
                            bestId = gs.second
                        }
                    }
                    if (bestId != null) {
                        dp[b.blockId] = (bScore + bestVal) to bestId
                    }

                    if (dpSeated != null) {
                        var bestSVal = Double.NEGATIVE_INFINITY
                        var bestSId: String? = null
                        val stSDp = bestStandingDpSeated[eSeg]
                        if (stSDp != null && stSDp.first > bestSVal) {
                            bestSVal = stSDp.first
                            bestSId = stSDp.second
                        }
                        if (gs != null) {
                            val cand = gs.first - standSeatPen
                            if (cand > bestSVal) {
                                bestSVal = cand
                                bestSId = gs.second
                            }
                        }
                        if (bestSId != null) {
                            dpSeated[b.blockId] = (bScore + bestSVal) to bestSId
                        }
                    }
                } else {
                    val cont = getSeatedContinuation(eSeg, b.seat)
                    if (cont != null) {
                        val tot = bScore + cont.first
                        dp[b.blockId] = tot to cont.second
                        if (dpSeated != null) {
                            dpSeated[b.blockId] = tot to cont.second
                        }
                    }
                }
            }

            // Build boundary lookup tables for sIdx (used as endSeg by earlier blocks)
            if (sIdx > 0) {
                val byUid = HashMap<String, SeatBestEntry>()
                var bestSt: Pair<Double, String>? = null
                var bestStS: Pair<Double, String>? = null
                var bestGs: Pair<Double, String>? = null

                for (b in blocksByStart[sIdx]) {
                    val dpEntry = dp[b.blockId]
                    if (dpEntry != null) {
                        val valB = dpEntry.first
                        if (b.isStanding) {
                            if (bestSt == null || valB > bestSt.first) {
                                bestSt = valB to b.blockId
                            }
                        } else {
                            if (bestGs == null || valB > bestGs.first) {
                                bestGs = valB to b.blockId
                            }
                            val prevU = byUid[b.seat.seatUid]
                            if (prevU == null || valB > prevU.value) {
                                byUid[b.seat.seatUid] = SeatBestEntry(valB, b.blockId, b.seat)
                            }
                        }
                    }
                    if (dpSeated != null && b.isStanding) {
                        val dpsEntry = dpSeated[b.blockId]
                        if (dpsEntry != null && (bestStS == null || dpsEntry.first > bestStS.first)) {
                            bestStS = dpsEntry.first to b.blockId
                        }
                    }
                }

                bestStandingDp[sIdx] = bestSt
                bestStandingDpSeated[sIdx] = bestStS
                bestGlobalSeated[sIdx] = bestGs
                bestFromByUid[sIdx] = byUid

                val byCar = HashMap<Int, ArrayList<SeatBestEntry>>()
                for (item in byUid.values) {
                    byCar.getOrPut(item.seat.carriageNo) { ArrayList() }.add(item)
                }
                val grpList = ArrayList<CarriageBestGroup>(byCar.size)
                val grpMap = HashMap<Int, CarriageBestGroup>(byCar.size * 2)
                for ((cNo, items) in byCar) {
                    items.sortByDescending { it.value }
                    val grp = CarriageBestGroup(cNo, items[0].value, items)
                    grpList.add(grp)
                    grpMap[cNo] = grp
                }
                grpList.sortByDescending { it.maxVal }
                carGroups[sIdx] = grpList
                carGroupsMap[sIdx] = grpMap
            }
        }

        val startMap = dpSeated ?: dp
        var bestTotalScore = Double.NEGATIVE_INFINITY
        var bestStartId: String? = null
        for (b in blocksByStart[0]) {
            val res = startMap[b.blockId] ?: continue
            if (res.first > bestTotalScore) {
                bestTotalScore = res.first
                bestStartId = b.blockId
            }
        }
        if (bestStartId == null) return null

        val path = ArrayList<AvailabilityBlock>()
        var currId: String? = bestStartId
        var seenSeat = false
        while (currId != null) {
            val block = blockMap[currId] ?: break
            path.add(block)
            if (!block.isStanding) seenSeat = true
            val nextPair = if (dpSeated != null && !seenSeat) dpSeated[currId] else dp[currId]
            currId = nextPair?.second
        }
        return bestTotalScore to path
    }

    fun findOptimalPath(
        blocks: List<AvailabilityBlock>,
        segmentDurations: List<Int>,
        config: OptimizerConfig,
        excludedPrimarySeats: Set<String> = emptySet(),
        excludedCarriages: Set<Int> = emptySet(),
        requireAtLeastOneSeat: Boolean = false,
        privacyCtx: Map<String, PrivacyEntry> = emptyMap(),
        wagonLayouts: Map<String, WagonLayout> = emptyMap(),
        carriageOrder: List<Int> = emptyList()
    ): Pair<Double, List<AvailabilityBlock>>? {
        return findOptimalPathIndexed(
            blocks = blocks,
            segmentDurations = segmentDurations,
            config = config,
            excludedPrimarySeats = excludedPrimarySeats,
            excludedCarriages = excludedCarriages,
            requireAtLeastOneSeat = requireAtLeastOneSeat,
            privacyCtx = privacyCtx,
            layoutIndexMap = buildLayoutIndexMap(wagonLayouts),
            carriageOrderPos = buildCarriageOrderPos(carriageOrder)
        )
    }

    private fun findOptimalPathIndexed(
        blocks: List<AvailabilityBlock>,
        segmentDurations: List<Int>,
        config: OptimizerConfig,
        excludedPrimarySeats: Set<String> = emptySet(),
        excludedCarriages: Set<Int> = emptySet(),
        requireAtLeastOneSeat: Boolean = false,
        privacyCtx: Map<String, PrivacyEntry> = emptyMap(),
        layoutIndexMap: Map<Int, CachedLayoutIndex> = emptyMap(),
        carriageOrderPos: Map<Int, Int> = emptyMap()
    ): Pair<Double, List<AvailabilityBlock>>? {
        val numSegments = segmentDurations.size
        if (numSegments == 0) return null
        val totalTripMin = segmentDurations.sum()

        val activeBlocks = blocks.filter { b ->
            b.isStanding ||
                (b.seat.seatUid !in excludedPrimarySeats && b.seat.carriageNo !in excludedCarriages)
        }

        // When MINIMAL_TRANSFERS is active (and we are not in the seated-or-standing fallback pass),
        // prefer a 100% seated path whenever one exists so transferMult never pushes the user onto the corridor.
        if (config.profile == OptimizationProfile.MINIMAL_TRANSFERS && !requireAtLeastOneSeat) {
            val seatedOnlyBlocks = activeBlocks.filter { !it.isStanding }
            if (seatedOnlyBlocks.isNotEmpty()) {
                val seatedRes = findOptimalPathIndexed(
                    blocks = seatedOnlyBlocks,
                    segmentDurations = segmentDurations,
                    config = config,
                    excludedPrimarySeats = excludedPrimarySeats,
                    excludedCarriages = excludedCarriages,
                    requireAtLeastOneSeat = true,
                    privacyCtx = privacyCtx,
                    layoutIndexMap = layoutIndexMap,
                    carriageOrderPos = carriageOrderPos
                )
                if (seatedRes != null) return seatedRes
            }
        }

        return runFactoredDagDp(
            activeBlocks = activeBlocks,
            numSegments = numSegments,
            config = config,
            requireAtLeastOneSeat = requireAtLeastOneSeat,
            layoutIndexMap = layoutIndexMap,
            carriageOrderPos = carriageOrderPos,
            scoreFn = { b -> scoreSingleBlock(b, totalTripMin, numSegments, config, segmentDurations, privacyCtx) }
        )
    }

    fun availabilityMapToMatrix(availMap: FullTrainAvailabilityMap): MatrixData {
        val segs = availMap.segments
        if (segs.isEmpty()) return MatrixData(emptyMap(), emptyMap(), emptyList(), emptyList())

        val stationNames = ArrayList<String>(segs.size + 1)
        stationNames.add(segs[0].fromStation)
        for (s in segs) stationNames.add(s.toStation)

        val segmentDurations = segs.map { seg ->
            if (seg.durationMin > 0) seg.durationMin.coerceAtLeast(5) else 30
        }

        val allSeats = HashSet<Pair<String, String>>()
        for (seg in segs) {
            for ((cNo, seats) in seg.carriages) {
                for (sNo in seats) {
                    allSeats.add(cNo to sNo)
                }
            }
        }

        val sortedSeats = allSeats.sortedWith(
            compareBy<Pair<String, String>>(
                { it.first.toIntOrNull() ?: 99 },
                { it.second.toIntOrNull() ?: 999 }
            )
        )

        val layoutCompMap = HashMap<Pair<Int, String>, Int>()
        for ((cKey, lay) in availMap.wagonLayouts) {
            val layCar = if (lay.carriageNo > 0) lay.carriageNo else (cKey.toIntOrNull() ?: continue)
            for (s in lay.seats) {
                val comp = s.compartment
                if (comp != null) {
                    layoutCompMap[layCar to s.seatNo] = comp
                }
            }
        }

        val availMatrix = LinkedHashMap<String, List<Int>>(sortedSeats.size)
        val seatsMeta = LinkedHashMap<String, SeatMeta>(sortedSeats.size)

        for ((cNo, sNo) in sortedSeats) {
            val seatUid = "${cNo}_$sNo"
            val isAuto = sNo.startsWith("AUTO")
            val sInt = if (isAuto) 1 else (sNo.toIntOrNull() ?: 1)
            val cInt = if (isAuto) 0 else (cNo.toIntOrNull() ?: 1)
            val comp = if (isAuto) null else (layoutCompMap[cInt to sNo] ?: (if (sInt >= 10) sInt / 10 else 1))
            val mergedTags = LinkedHashSet<String>()
            val vec = segs.map { seg ->
                val freeInC = seg.carriages[cNo].orEmpty()
                if (sNo in freeInC) {
                    seg.seatTags[seatUid]?.let { mergedTags.addAll(it) }
                    1
                } else {
                    0
                }
            }
            seatsMeta[seatUid] = SeatMeta(seatUid, cInt, sNo, comp, mergedTags.toList())
            availMatrix[seatUid] = vec
        }

        return MatrixData(availMatrix, seatsMeta, stationNames, segmentDurations)
    }

    private fun resolveStepTimes(
        startSeg: Int,
        endSeg: Int,
        durationMin: Int,
        departureTimes: List<String>,
        arrivalTimes: List<String>
    ): Pair<String, String> {
        val dep = departureTimes.getOrNull(startSeg)?.trim().orEmpty()
        val arrRaw = if (endSeg > 0) arrivalTimes.getOrNull(endSeg - 1)?.trim().orEmpty() else ""
        val arr = when {
            arrRaw.isNotEmpty() -> arrRaw
            dep.isNotEmpty() -> RouteHelpers.addMinutesToTime(dep, durationMin)
            else -> ""
        }
        return dep to arr
    }

    private fun computeStandingMetadata(
        startSeg: Int,
        endSeg: Int,
        availabilityMatrix: Map<String, List<Int>>,
        seatsMeta: Map<String, SeatMeta>,
        config: OptimizerConfig,
        segmentStandingStatuses: List<String?>
    ): Pair<String?, List<String>> {
        var stepStandingStatus = worstStandingStatus(segmentStandingStatuses, startSeg, endSeg)
        val stepSpecialTags = LinkedHashSet<String>()
        for (segIdx in startSeg until endSeg) {
            for ((uid, vec) in availabilityMatrix) {
                if (vec.getOrNull(segIdx) == 1) {
                    val m = seatsMeta[uid] ?: continue
                    if (uid in config.excludedSeats || m.carriageNo in config.excludedCarriages) continue
                    if (!GrmParser.isSeatAllowed(m.seatTags, config.seatFilters)) {
                        for (t in m.seatTags) {
                            if (GrmParser.isRestrictedTag(t)) {
                                stepSpecialTags.add(GrmParser.formatSeatTagPl(t))
                            }
                        }
                    }
                }
            }
        }
        if (stepStandingStatus == null) {
            val allSegsHaveFilteredSpecialSeats = (startSeg until endSeg).all { segIdx ->
                availabilityMatrix.any { (uid, vec) ->
                    vec.getOrNull(segIdx) == 1 &&
                        seatsMeta[uid]?.let { m ->
                            uid !in config.excludedSeats &&
                                m.carriageNo !in config.excludedCarriages &&
                                !GrmParser.isSeatAllowed(m.seatTags, config.seatFilters)
                        } == true
                }
            }
            if (allSegsHaveFilteredSpecialSeats) {
                stepStandingStatus = "SPECIAL_ONLY"
            }
        }
        return stepStandingStatus to stepSpecialTags.toList()
    }

    fun solveTopStrategies(
        availabilityMatrix: Map<String, List<Int>>,
        seatsMeta: Map<String, SeatMeta>,
        stationNames: List<String>,
        segmentDurations: List<Int>,
        config: OptimizerConfig = OptimizerConfig(),
        topK: Int = 3,
        stationEvas: Map<String, String> = emptyMap(),
        departureTimes: List<String> = emptyList(),
        segmentDates: List<String> = emptyList(),
        defaultTravelDate: String = "",
        segmentStandingStatuses: List<String?> = emptyList(),
        wagonLayouts: Map<String, WagonLayout> = emptyMap(),
        carriageOrder: List<Int> = emptyList(),
        arrivalTimes: List<String> = emptyList(),
        segmentPrices: List<Double?> = emptyList(),
        passengerCount: Int = 1
    ): List<OptimizationStrategy> {
        val isAutoMode = seatsMeta.values.any { it.seatNo.startsWith("AUTO") }
        val hasAnyAllowedSeat = availabilityMatrix.keys.any { uid ->
            val m = seatsMeta[uid]
            m != null &&
                (isAutoMode || (uid !in config.excludedSeats && m.carriageNo !in config.excludedCarriages)) &&
                GrmParser.isSeatAllowed(m.seatTags, config.seatFilters)
        }
        if (availabilityMatrix.isNotEmpty() && !hasAnyAllowedSeat) {
            return emptyList()
        }

        if (isAutoMode) {
            return solveAutoModeStrategy(
                availabilityMatrix = availabilityMatrix,
                seatsMeta = seatsMeta,
                stationNames = stationNames,
                segmentDurations = segmentDurations,
                stationEvas = stationEvas,
                departureTimes = departureTimes,
                segmentDates = segmentDates,
                defaultTravelDate = defaultTravelDate,
                segmentStandingStatuses = segmentStandingStatuses,
                arrivalTimes = arrivalTimes,
                segmentPrices = segmentPrices,
                passengerCount = passengerCount
            )
        }
        val privacyCtx = buildPrivacyContext(availabilityMatrix, seatsMeta, wagonLayouts, segmentDurations.size)
        val layoutIndexMap = buildLayoutIndexMap(wagonLayouts)
        val carriageOrderPos = buildCarriageOrderPos(carriageOrder)
        val isPrivacyProfile = config.profile == OptimizationProfile.MAX_PRIVACY
        val strategies = ArrayList<OptimizationStrategy>()
        val excludedSeats = HashSet<String>(config.excludedSeats)
        val divExcludedCarriages = HashSet<Int>()
        val baseExcludedCarriages = config.excludedCarriages
        val seenSignatures = HashSet<List<Triple<String, Int, Int>>>()
        var prevHadStanding = false

        for (rank in 1..topK) {
            var res: Pair<Double, List<AvailabilityBlock>>? = null
            if (divExcludedCarriages.isNotEmpty()) {
                val combinedExcludedCars = baseExcludedCarriages + divExcludedCarriages
                val prunedDiv = pruneEquivalentSeats(
                    availabilityMatrix,
                    seatsMeta,
                    excludedSeats,
                    combinedExcludedCars,
                    config.seatFilters,
                    privacyCtx = privacyCtx,
                    preservePrivacyDistinct = isPrivacyProfile,
                    wagonLayouts = wagonLayouts
                )
                if (prunedDiv.isNotEmpty()) {
                    val blocksDiv = generateCandidateBlocks(prunedDiv, seatsMeta, segmentDurations)
                    var candidate = findOptimalPathIndexed(
                        blocksDiv,
                        segmentDurations,
                        config,
                        excludedPrimarySeats = excludedSeats,
                        excludedCarriages = combinedExcludedCars,
                        requireAtLeastOneSeat = false,
                        privacyCtx = privacyCtx,
                        layoutIndexMap = layoutIndexMap,
                        carriageOrderPos = carriageOrderPos
                    )
                    if (candidate != null &&
                        prevHadStanding &&
                        candidate.second.all { it.isStanding } &&
                        blocksDiv.any { !it.isStanding }
                    ) {
                        candidate = findOptimalPathIndexed(
                            blocksDiv,
                            segmentDurations,
                            config,
                            excludedPrimarySeats = excludedSeats,
                            excludedCarriages = combinedExcludedCars,
                            requireAtLeastOneSeat = true,
                            privacyCtx = privacyCtx,
                            layoutIndexMap = layoutIndexMap,
                            carriageOrderPos = carriageOrderPos
                        )
                    }
                    if (candidate != null &&
                        candidate.second.any { !it.isStanding } &&
                        (prevHadStanding || candidate.second.none { it.isStanding })
                    ) {
                        res = candidate
                    }
                }
            }

            if (res == null) {
                val pruned = pruneEquivalentSeats(
                    availabilityMatrix,
                    seatsMeta,
                    excludedSeats,
                    baseExcludedCarriages,
                    config.seatFilters,
                    privacyCtx = privacyCtx,
                    preservePrivacyDistinct = isPrivacyProfile,
                    wagonLayouts = wagonLayouts
                )
                if (pruned.isNotEmpty()) {
                    val blocks = generateCandidateBlocks(pruned, seatsMeta, segmentDurations)
                    res = findOptimalPathIndexed(
                        blocks,
                        segmentDurations,
                        config,
                        excludedPrimarySeats = excludedSeats,
                        excludedCarriages = baseExcludedCarriages,
                        requireAtLeastOneSeat = false,
                        privacyCtx = privacyCtx,
                        layoutIndexMap = layoutIndexMap,
                        carriageOrderPos = carriageOrderPos
                    )
                    if (res != null &&
                        res.second.all { it.isStanding } &&
                        blocks.any { !it.isStanding }
                    ) {
                        val fallbackSeated = findOptimalPathIndexed(
                            blocks,
                            segmentDurations,
                            config,
                            excludedPrimarySeats = excludedSeats,
                            excludedCarriages = baseExcludedCarriages,
                            requireAtLeastOneSeat = true,
                            privacyCtx = privacyCtx,
                            layoutIndexMap = layoutIndexMap,
                            carriageOrderPos = carriageOrderPos
                        )
                        if (fallbackSeated != null) res = fallbackSeated
                    }
                }
            }
            if (res == null) break

            val totalScore = res.first
            val path = mergeConsecutiveStandingBlocks(res.second)
            val sig = path.map { Triple(it.seat.seatUid, it.startSeg, it.endSeg) }
            if (!seenSignatures.add(sig)) break

            val steps = ArrayList<PathStep>(path.size)
            val carriagesUsed = ArrayList<Int>()
            var standingMin = 0

            for (idx in path.indices) {
                val b = path[idx]
                val isAutoStep = !b.isStanding && b.seat.seatNo.startsWith("AUTO")
                if (b.isStanding) {
                    standingMin += b.durationMin
                } else if (!isAutoStep && b.seat.carriageNo !in carriagesUsed) {
                    carriagesUsed.add(b.seat.carriageNo)
                }

                val instruction = if (idx > 0) {
                    val prevB = path[idx - 1]
                    val prevIsAuto = !prevB.isStanding && prevB.seat.seatNo.startsWith("AUTO")
                    val stName = stationNames[b.startSeg]
                    when {
                        b.isStanding && prevIsAuto ->
                            "Na stacji $stName kończy się odcinek z miejscem siedzącym (korytarz / przesiadka na ${b.durationMin} min)."
                        b.isStanding ->
                            "Na stacji $stName zwolnij miejsce ${prevB.seat.seatNo} (przejdź na korytarz na ${b.durationMin} min)."
                        isAutoStep && prevB.isStanding ->
                            "Od stacji $stName masz gwarantowane miejsce siedzące (przydział automatyczny e-IC)."
                        isAutoStep ->
                            "Na stacji $stName przesiadka na nowy bilet (kolejne miejsce przydzieli system e-IC)."
                        prevB.isStanding ->
                            "Na stacji $stName zajmij miejsce ${b.seat.seatNo} w wagonie ${b.seat.carriageNo}."
                        prevB.seat.carriageNo == b.seat.carriageNo ->
                            "Na stacji $stName przesiądź się w tym samym wagonie (${b.seat.carriageNo}) z miejsca ${prevB.seat.seatNo} na miejsce ${b.seat.seatNo}."
                        else ->
                            "Na stacji $stName przejdź z wagonu ${prevB.seat.carriageNo} (m. ${prevB.seat.seatNo}) do wagonu ${b.seat.carriageNo} na miejsce ${b.seat.seatNo}."
                    }
                } else null

                val altSeatMetas = ArrayList<SeatMeta>()
                if (!b.isStanding && !isAutoStep) {
                    for ((oUid, oVec) in availabilityMatrix) {
                        if (oUid != b.seat.seatUid && oUid !in config.excludedSeats) {
                            val oMeta = seatsMeta[oUid]
                            if (oMeta != null &&
                                oMeta.carriageNo == b.seat.carriageNo &&
                                oMeta.carriageNo !in config.excludedCarriages &&
                                GrmParser.isSeatAllowed(oMeta.seatTags, config.seatFilters)
                            ) {
                                if ((b.startSeg until b.endSeg).all { k -> oVec[k] == 1 }) {
                                    altSeatMetas.add(oMeta)
                                }
                            }
                        }
                    }
                }
                val sortedAlts = altSeatMetas
                    .sortedWith(
                        compareBy<SeatMeta>(
                            { GrmParser.seatPriorityTier(it.seatTags) },
                            { it.seatNo.toIntOrNull() ?: 999 }
                        )
                    )
                    .map { it.seatNo }

                val sInt = if (isAutoStep) null else b.seat.seatNo.toIntOrNull()
                val compNo = if (isAutoStep) null else (b.seat.compartmentNo ?: if (sInt != null) { if (sInt >= 10) sInt / 10 else 1 } else null)

                val fromName = stationNames[b.startSeg]
                val toName = stationNames[b.endSeg]
                val bookingUrl = if (defaultTravelDate.isNotBlank()) {
                    val fEva = stationEvas[fromName].orEmpty()
                    val tEva = stationEvas[toName].orEmpty()
                    if (fEva.isNotEmpty() && tEva.isNotEmpty()) {
                        val depT = departureTimes.getOrNull(b.startSeg)?.takeIf { it.isNotBlank() } ?: "08:00"
                        val sDate = segmentDates.getOrNull(b.startSeg)?.takeIf { it.isNotBlank() } ?: defaultTravelDate
                        GrmParser.buildEicSearchUrl(fEva, tEva, sDate, depT, directOnly = true, passengerCount = passengerCount)
                    } else null
                } else null

                val (stepStandingStatus, stepSpecialTags) = if (b.isStanding) {
                    computeStandingMetadata(b.startSeg, b.endSeg, availabilityMatrix, seatsMeta, config, segmentStandingStatuses)
                } else {
                    null to emptyList()
                }
                val (stepDep, stepArr) = resolveStepTimes(b.startSeg, b.endSeg, b.durationMin, departureTimes, arrivalTimes)

                val pm = computeBlockPrivacyMetrics(b, segmentDurations, privacyCtx)
                steps.add(
                    PathStep(
                        seatUid = b.seat.seatUid,
                        carriageNo = b.seat.carriageNo,
                        seatNo = b.seat.seatNo,
                        fromStationIdx = b.startSeg,
                        toStationIdx = b.endSeg,
                        fromStationName = fromName,
                        toStationName = toName,
                        durationMin = b.durationMin,
                        isStanding = b.isStanding,
                        transferInstruction = instruction,
                        compartment = compNo,
                        seatTags = b.seat.seatTags,
                        alternativeSeatsInSameCarriage = sortedAlts,
                        bookingUrl = bookingUrl,
                        standingStatus = stepStandingStatus,
                        availableSpecialTags = stepSpecialTags,
                        adjacentFreeRatio = pm.adjRatio,
                        compartmentFreeRatio = pm.compRatio,
                        privacyLabel = pm.label,
                        departureTime = stepDep,
                        arrivalTime = stepArr
                    )
                )
            }

            val nonStandingBlocks = path.filter { !it.isStanding }
            if (nonStandingBlocks.isNotEmpty()) {
                val longestBlock = nonStandingBlocks.maxBy { it.durationMin }
                excludedSeats.add(longestBlock.seat.seatUid)
                if (carriagesUsed.size == 1) {
                    divExcludedCarriages.add(carriagesUsed[0])
                }
            } else {
                break
            }
            if (standingMin > 0) {
                prevHadStanding = true
            }

            val transfersCount = max(0, nonStandingBlocks.size - 1)
            val title = when {
                isAutoMode && transfersCount == 0 && standingMin == 0 ->
                    "100% Trasy z miejscem siedzącym (przydział e-IC)"
                isAutoMode && standingMin > 0 && transfersCount == 0 ->
                    "1 odcinek siedzący + bez gwarancji ($standingMin min)"
                isAutoMode && standingMin > 0 ->
                    "Odcinki siedzące (${formatTransfersPl(transfersCount)}, korytarz $standingMin min)"
                isAutoMode ->
                    "Podział biletów na siedząco (${formatTransfersPl(transfersCount)})"
                transfersCount == 0 && standingMin == 0 ->
                    "100% trasy bez przesiadek"
                carriagesUsed.size == 1 && standingMin == 0 ->
                    "Przesiadka w tym samym wagonie (Wagon ${carriagesUsed[0]}, ${formatTransfersPl(transfersCount)})"
                standingMin > 0 && transfersCount == 0 ->
                    "1 miejsce siedzące + korytarz ($standingMin min)"
                standingMin > 0 ->
                    "Optymalna kombinacja (${formatTransfersPl(transfersCount)}, korytarz $standingMin min)"
                else ->
                    "Optymalna kombinacja (${formatTransfersPl(transfersCount)})"
            }

            val ticketsToBuy = ArrayList<String>()
            val purchaseInstructions = ArrayList<String>()
            var ticketNr = 1
            for (s in steps) {
                if (!s.isStanding && s.seatNo.startsWith("AUTO")) {
                    ticketsToBuy.add("Bilet $ticketNr: ${s.fromStationName} -> ${s.toStationName} (miejsce siedzące, przydział e-IC)")
                    purchaseInstructions.add(
                        "Krok $ticketNr: Kup bilet na odcinek ${s.fromStationName} -> ${s.toStationName} — system e-IC przydzieli miejsce siedzące automatycznie"
                    )
                    ticketNr++
                } else if (!s.isStanding) {
                    ticketsToBuy.add("Bilet $ticketNr: ${s.fromStationName} -> ${s.toStationName} (Wagon ${s.carriageNo}, Miejsce ${s.seatNo})")
                    var instr = "Krok $ticketNr: Kup bilet na odcinek ${s.fromStationName} -> ${s.toStationName}: wybierz Wagon ${s.carriageNo}, Miejsce ${s.seatNo}"
                    if (s.alternativeSeatsInSameCarriage.isNotEmpty()) {
                        instr += " (lub inne wolne w tym wagonie: ${s.alternativeSeatsInSameCarriage.take(3).joinToString(", ") { "m$it" }})"
                    }
                    purchaseInstructions.add(instr)
                    ticketNr++
                } else {
                    purchaseInstructions.add("Odcinek ${s.fromStationName} -> ${s.toStationName}: brak miejsc siedzących - przejście na korytarz (${s.durationMin} min)")
                }
            }

            strategies.add(
                OptimizationStrategy(
                    rank = rank,
                    title = title,
                    totalScore = (totalScore * 100.0).toLong() / 100.0,
                    transfersCount = transfersCount,
                    totalStandingMin = standingMin,
                    carriagesUsed = carriagesUsed,
                    steps = steps,
                    ticketsToBuy = ticketsToBuy,
                    purchaseInstructions = purchaseInstructions
                )
            )
        }
        return strategies
    }

    /**
     * Suggests enabling the `Rower` filter (strictly only BIKE seats, never other special categories)
     * when `seatFilters.allowBike` is disabled and enabling it strictly improves the journey
     * (e.g. eliminates standing time or reduces transfers/tickets).
     */
    fun computeBikeSuggestion(
        map: FullTrainAvailabilityMap,
        profile: OptimizationProfile,
        seatFilters: SeatFilterPrefs,
        currentStrategies: List<OptimizationStrategy>,
        passengerCount: Int = 1,
        groupMode: GroupMode = GroupMode.TOGETHER,
        excludedCarriages: Set<Int> = emptySet(),
        excludedSeats: Set<String> = emptySet()
    ): String? {
        if (seatFilters.allowBike || map.noSeatmapMode) return null
        val matrix = availabilityMapToMatrix(map)
        if (matrix.availabilityMatrix.isEmpty()) return null
        val hasBikeSeats = matrix.seatsMeta.values.any { meta ->
            meta.seatUid !in excludedSeats &&
                meta.carriageNo !in excludedCarriages &&
                GrmParser.TAG_BIKE in meta.seatTags
        }
        if (!hasBikeSeats) return null

        val bikeStrategies = solveGroupStrategies(
            availabilityMatrix = matrix.availabilityMatrix,
            seatsMeta = matrix.seatsMeta,
            stationNames = matrix.stationNames,
            segmentDurations = matrix.segmentDurations,
            config = OptimizerConfig(
                profile = profile,
                seatFilters = seatFilters.copy(allowBike = true),
                warsCarriageNo = map.warsCarriageNo,
                disconnectedCarriages = map.disconnectedCarriages,
                excludedCarriages = excludedCarriages,
                excludedSeats = excludedSeats
            ),
            topK = 1,
            wagonLayouts = map.wagonLayouts,
            carriageOrder = map.carriageOrder,
            passengerCount = passengerCount.coerceIn(1, 8),
            groupMode = groupMode
        )
        val bestBike = bikeStrategies.firstOrNull() ?: return null
        val bestCur = currentStrategies.firstOrNull()

        val isStrictlyBetter = bestCur == null ||
            bestBike.totalStandingMin < bestCur.totalStandingMin ||
            (bestBike.totalStandingMin == bestCur.totalStandingMin && bestBike.transfersCount < bestCur.transfersCount)
        if (!isStrictlyBetter) return null

        return when {
            bestBike.transfersCount == 0 && bestBike.totalStandingMin == 0 ->
                "Z miejscem rowerowym pojedziesz 100% trasy na siedząco bez przesiadek."
            bestCur != null && bestBike.totalStandingMin < bestCur.totalStandingMin ->
                "Z miejscem rowerowym skrócisz stanie z ${bestCur.totalStandingMin} min do ${bestBike.totalStandingMin} min (${formatTransfersPl(bestBike.transfersCount)})."
            else ->
                "Z miejscem rowerowym masz wygodniejszy wariant: ${formatTransfersPl(bestBike.transfersCount)}, stanie ${bestBike.totalStandingMin} min."
        }
    }

    private fun worstStandingStatus(
        statuses: List<String?>,
        startSeg: Int,
        endSeg: Int
    ): String? {
        if (statuses.isEmpty()) return null
        val priority = mapOf("OVERBOOKED" to 3, "SPECIAL_ONLY" to 2, "AVAILABLE" to 1)
        var best: String? = null
        var bestPrio = 0
        for (i in startSeg until endSeg) {
            val st = statuses.getOrNull(i) ?: continue
            val p = priority[st] ?: 0
            if (p > bestPrio) {
                bestPrio = p
                best = st
            }
        }
        return best
    }

    /**
     * Reconstructs the exact linear leg strategy for Non-GRM trains (`AUTO_*` markers)
     * without applying carriage-transfer penalties that would drop shorter seated legs.
     */
    private fun solveAutoModeStrategy(
        availabilityMatrix: Map<String, List<Int>>,
        seatsMeta: Map<String, SeatMeta>,
        stationNames: List<String>,
        segmentDurations: List<Int>,
        stationEvas: Map<String, String>,
        departureTimes: List<String>,
        segmentDates: List<String>,
        defaultTravelDate: String,
        segmentStandingStatuses: List<String?> = emptyList(),
        arrivalTimes: List<String> = emptyList(),
        segmentPrices: List<Double?> = emptyList(),
        passengerCount: Int = 1
    ): List<OptimizationStrategy> {
        val numSegs = segmentDurations.size
        if (numSegs == 0) return emptyList()

        val segOwner = arrayOfNulls<SeatMeta>(numSegs)
        for (i in 0 until numSegs) {
            for ((uid, vec) in availabilityMatrix) {
                if (i < vec.size && vec[i] == 1) {
                    segOwner[i] = seatsMeta[uid]
                    break
                }
            }
        }

        val steps = ArrayList<PathStep>()
        val ticketsToBuy = ArrayList<String>()
        val purchaseInstructions = ArrayList<String>()
        var standingMin = 0
        var seatedLegsCount = 0
        var ticketNr = 1

        var segIdx = 0
        while (segIdx < numSegs) {
            val owner = segOwner[segIdx]
            var endIdx = segIdx + 1
            while (endIdx < numSegs && segOwner[endIdx]?.seatUid == owner?.seatUid) {
                endIdx++
            }
            val durMin = (segIdx until endIdx).sumOf { segmentDurations[it] }
            val fromName = stationNames.getOrElse(segIdx) { "" }
            val toName = stationNames.getOrElse(endIdx) { "" }
            val bookingUrl = if (defaultTravelDate.isNotBlank()) {
                val fEva = stationEvas[fromName].orEmpty()
                val tEva = stationEvas[toName].orEmpty()
                if (fEva.isNotEmpty() && tEva.isNotEmpty()) {
                    val depT = departureTimes.getOrNull(segIdx)?.takeIf { it.isNotBlank() } ?: "08:00"
                    val sDate = segmentDates.getOrNull(segIdx)?.takeIf { it.isNotBlank() } ?: defaultTravelDate
                    GrmParser.buildEicSearchUrl(fEva, tEva, sDate, depT, directOnly = true, passengerCount = passengerCount)
                } else null
            } else null

            val isStanding = owner == null
            val transferInstruction = if (steps.isNotEmpty()) {
                val prevStanding = steps.last().isStanding
                when {
                    isStanding ->
                        "Na stacji $fromName kończy się odcinek z miejscem siedzącym (korytarz / przesiadka na $durMin min)."
                    prevStanding ->
                        "Od stacji $fromName masz gwarantowane miejsce siedzące (przydział automatyczny e-IC)."
                    else ->
                        "Na stacji $fromName przesiadka na nowy bilet (kolejne miejsce przydzieli system e-IC)."
                }
            } else null
            val (stepDep, stepArr) = resolveStepTimes(segIdx, endIdx, durMin, departureTimes, arrivalTimes)

            if (isStanding) {
                standingMin += durMin
                val gapStatus = worstStandingStatus(segmentStandingStatuses, segIdx, endIdx)
                steps.add(
                    PathStep(
                        seatUid = "STANDING",
                        carriageNo = 0,
                        seatNo = "KORYTARZ",
                        fromStationIdx = segIdx,
                        toStationIdx = endIdx,
                        fromStationName = fromName,
                        toStationName = toName,
                        durationMin = durMin,
                        isStanding = true,
                        transferInstruction = transferInstruction,
                        bookingUrl = bookingUrl,
                        standingStatus = gapStatus,
                        departureTime = stepDep,
                        arrivalTime = stepArr
                    )
                )
                purchaseInstructions.add(
                    "Odcinek $fromName -> $toName: brak miejsc ogólnodostępnych — przesiadka / miejsca specjalne lub korytarz ($durMin min)"
                )
            } else {
                seatedLegsCount++
                val stepPrice = (segIdx until endIdx).firstNotNullOfOrNull { segmentPrices.getOrNull(it) }
                steps.add(
                    PathStep(
                        seatUid = owner!!.seatUid,
                        carriageNo = 0,
                        seatNo = owner.seatNo,
                        fromStationIdx = segIdx,
                        toStationIdx = endIdx,
                        fromStationName = fromName,
                        toStationName = toName,
                        durationMin = durMin,
                        isStanding = false,
                        transferInstruction = transferInstruction,
                        bookingUrl = bookingUrl,
                        departureTime = stepDep,
                        arrivalTime = stepArr,
                        pricePln = stepPrice
                    )
                )
                ticketsToBuy.add("Bilet $ticketNr: $fromName -> $toName (miejsce siedzące, przydział e-IC)")
                purchaseInstructions.add(
                    "Krok $ticketNr: Kup bilet na odcinek $fromName -> $toName — system e-IC przydzieli miejsce siedzące automatycznie"
                )
                ticketNr++
            }
            segIdx = endIdx
        }

        if (seatedLegsCount == 0) return emptyList()
        val transfersCount = max(0, seatedLegsCount - 1)
        val title = when {
            transfersCount == 0 && standingMin == 0 ->
                "100% Trasy z miejscem siedzącym (przydział e-IC)"
            standingMin > 0 && transfersCount == 0 ->
                "1 odcinek siedzący + bez gwarancji ($standingMin min)"
            standingMin > 0 ->
                "Odcinki siedzące (${formatTransfersPl(transfersCount)}, korytarz $standingMin min)"
            else ->
                "Podział biletów na siedząco (${formatTransfersPl(transfersCount)})"
        }

        return listOf(
            OptimizationStrategy(
                rank = 1,
                title = title,
                totalScore = 1000.0 - standingMin * 25.0 - transfersCount * 100.0,
                transfersCount = transfersCount,
                totalStandingMin = standingMin,
                carriagesUsed = emptyList(),
                steps = steps,
                ticketsToBuy = ticketsToBuy,
                purchaseInstructions = purchaseInstructions,
                passengerCount = passengerCount.coerceIn(1, 8)
            )
        )
    }

    private fun formatPassengersPl(count: Int): String {
        if (count == 1) return "1 osoba"
        val mod10 = count % 10
        val mod100 = count % 100
        return if (mod10 in 2..4 && mod100 !in 12..14) "$count osoby" else "$count osób"
    }

    private fun buildNeighborUidMap(
        seatsMeta: Map<String, SeatMeta>,
        wagonLayouts: Map<String, WagonLayout>
    ): Map<String, Set<String>> {
        val out = HashMap<String, Set<String>>()
        for ((cKey, lay) in wagonLayouts) {
            val cNo = if (lay.carriageNo > 0) lay.carriageNo else (cKey.toIntOrNull() ?: continue)
            for (s in lay.seats) {
                out["${cNo}_${s.seatNo}"] = s.neighbors.map { "${cNo}_$it" }.toSet()
            }
        }
        val byComp = HashMap<Pair<Int, Int>, MutableList<String>>()
        for ((_, meta) in seatsMeta) {
            val sInt = meta.seatNo.toIntOrNull()
            val comp = meta.compartmentNo ?: if (sInt != null) { if (sInt >= 10) sInt / 10 else 1 } else null
            if (comp != null) byComp.getOrPut(meta.carriageNo to comp) { ArrayList() }.add(meta.seatNo)
        }
        for ((uid, meta) in seatsMeta) {
            if (uid in out) continue
            val sInt = meta.seatNo.toIntOrNull()
            val comp = meta.compartmentNo ?: if (sInt != null) { if (sInt >= 10) sInt / 10 else 1 } else null
            out[uid] = if (comp != null) {
                GrmParser.pkpCompartmentNeighbors(meta.seatNo, byComp[meta.carriageNo to comp].orEmpty())
                    .map { "${meta.carriageNo}_$it" }.toSet()
            } else emptySet()
        }
        return out
    }

    private data class GroupCluster(
        val uids: List<String>,
        val tier: Int,
        val bonus: Double,
        val label: String
    )

    private fun evaluateClusterProximity(
        uids: List<String>,
        seatsMeta: Map<String, SeatMeta>,
        nbrMap: Map<String, Set<String>>,
        carriageOrder: List<Int> = emptyList()
    ): GroupCluster {
        val metas = uids.mapNotNull { seatsMeta[it] }
        val cars = metas.map { it.carriageNo }.toSet()
        val comps = metas.map { m ->
            val n = m.seatNo.toIntOrNull()
            m.compartmentNo ?: if (n != null && n >= 10) n / 10 else 1
        }.toSet()
        val uidSet = uids.toSet()

        if (cars.size == 1) {
            val connected = uids.count { u -> (nbrMap[u].orEmpty() intersect uidSet).isNotEmpty() }
            if (uids.size == 2 && connected == 2) return GroupCluster(uids, 0, 1650.0, "Obok siebie")
            if (uids.size >= 3 && connected >= uids.size - 1 && comps.size <= 2) {
                return if (comps.size == 1) GroupCluster(uids, 0, 1650.0, "Obok siebie (1 przedział)")
                else GroupCluster(uids, 0, 1500.0, "Obok siebie")
            }
            if (comps.size == 1) return GroupCluster(uids, 1, 1350.0, "Ten sam przedział")
            return GroupCluster(uids, 2, 900.0, "Ten sam wagon")
        }
        val span = if (carriageOrder.isNotEmpty() && cars.all { it in carriageOrder }) {
            val indices = cars.map { carriageOrder.indexOf(it) }
            (indices.maxOrNull() ?: 0) - (indices.minOrNull() ?: 0)
        } else {
            (cars.maxOrNull() ?: 0) - (cars.minOrNull() ?: 0)
        }
        return if (span <= 1) GroupCluster(uids, 3, 120.0, "Sąsiednie wagony")
        else GroupCluster(uids, 3, -400.0, "Różne wagony")
    }

    private fun pickBestClusterInPool(
        poolUids: List<String>,
        k: Int,
        seatsMeta: Map<String, SeatMeta>,
        nbrMap: Map<String, Set<String>>,
        carriageOrder: List<Int> = emptyList()
    ): GroupCluster? {
        if (poolUids.size < k) return null
        val ordered = poolUids.sortedWith(
            compareBy<String>(
                { GrmParser.seatPriorityTier(seatsMeta[it]?.seatTags.orEmpty()) },
                { seatsMeta[it]?.carriageNo ?: 99 },
                { seatsMeta[it]?.seatNo?.toIntOrNull() ?: 999 }
            )
        )
        val seeds = ArrayList<String>(16)
        val seenComp = HashSet<Pair<Int, Int>>()
        for (u in ordered) {
            val m = seatsMeta[u] ?: continue
            val n = m.seatNo.toIntOrNull()
            val comp = m.compartmentNo ?: if (n != null && n >= 10) n / 10 else 1
            if (seenComp.add(m.carriageNo to comp) || seeds.size < 4) seeds.add(u)
            if (seeds.size >= 16) break
        }
        var bestCl: GroupCluster? = null
        var bestScore = Double.NEGATIVE_INFINITY
        for (seed in seeds) {
            val chosen = mutableListOf(seed)
            val chosenSet = mutableSetOf(seed)
            val sm = seatsMeta[seed] ?: continue
            val sn = sm.seatNo.toIntOrNull() ?: 0
            val sComp = sm.compartmentNo ?: if (sn >= 10) sn / 10 else 1
            while (chosen.size < k) {
                var bestCand: String? = null
                var bestRank = Long.MAX_VALUE
                for (cand in ordered) {
                    if (cand in chosenSet) continue
                    val cm = seatsMeta[cand] ?: continue
                    val cn = cm.seatNo.toIntOrNull() ?: 999
                    val cComp = cm.compartmentNo ?: if (cn >= 10) cn / 10 else 1
                    val isNbr = if ((nbrMap[cand].orEmpty() intersect chosenSet).isNotEmpty()) 0L else 1L
                    val sameComp = if (cm.carriageNo == sm.carriageNo && cComp == sComp) 0L else 1L
                    val carDiff = physicalCarriageDistance(cm.carriageNo, sm.carriageNo, carriageOrder).toLong()
                    val tierPen = GrmParser.seatPriorityTier(cm.seatTags).toLong()
                    val rankVal = isNbr * 1_000_000L + sameComp * 100_000L + (carDiff * 100L + tierPen * 10L) * 1_000L + abs(cn - sn).toLong()
                    if (rankVal < bestRank) {
                        bestRank = rankVal
                        bestCand = cand
                    }
                }
                if (bestCand == null) break
                chosen.add(bestCand)
                chosenSet.add(bestCand)
            }
            if (chosen.size < k) continue
            chosen.sortWith(compareBy<String>({ seatsMeta[it]?.carriageNo ?: 99 }, { seatsMeta[it]?.seatNo?.toIntOrNull() ?: 999 }))
            val cl = evaluateClusterProximity(chosen, seatsMeta, nbrMap, carriageOrder)
            val avgPen = chosen.sumOf { GrmParser.seatTierPenalty(seatsMeta[it]?.seatTags.orEmpty()) } / k
            val sc = -cl.tier * 10_000.0 + cl.bonus - avgPen
            if (sc > bestScore) {
                bestScore = sc
                bestCl = cl
            }
        }
        return bestCl
    }

    fun solveGroupStrategies(
        availabilityMatrix: Map<String, List<Int>>,
        seatsMeta: Map<String, SeatMeta>,
        stationNames: List<String>,
        segmentDurations: List<Int>,
        config: OptimizerConfig = OptimizerConfig(),
        topK: Int = 3,
        stationEvas: Map<String, String> = emptyMap(),
        departureTimes: List<String> = emptyList(),
        segmentDates: List<String> = emptyList(),
        defaultTravelDate: String = "",
        segmentStandingStatuses: List<String?> = emptyList(),
        wagonLayouts: Map<String, WagonLayout> = emptyMap(),
        carriageOrder: List<Int> = emptyList(),
        passengerCount: Int = 1,
        groupMode: GroupMode = GroupMode.TOGETHER,
        arrivalTimes: List<String> = emptyList(),
        segmentPrices: List<Double?> = emptyList()
    ): List<OptimizationStrategy> {
        val k = passengerCount.coerceIn(1, 8)
        if (k == 1 || seatsMeta.values.any { it.seatNo.startsWith("AUTO") }) {
            return solveTopStrategies(
                availabilityMatrix = availabilityMatrix,
                seatsMeta = seatsMeta,
                stationNames = stationNames,
                segmentDurations = segmentDurations,
                config = config,
                topK = topK,
                stationEvas = stationEvas,
                departureTimes = departureTimes,
                segmentDates = segmentDates,
                defaultTravelDate = defaultTravelDate,
                segmentStandingStatuses = segmentStandingStatuses,
                wagonLayouts = wagonLayouts,
                carriageOrder = carriageOrder,
                arrivalTimes = arrivalTimes,
                segmentPrices = segmentPrices,
                passengerCount = k
            )
        }

        val numSegments = segmentDurations.size
        if (numSegments == 0) return emptyList()
        val totalTripMin = max(1, segmentDurations.sum())
        val nbrMap = buildNeighborUidMap(seatsMeta, wagonLayouts)
        val layoutIndexMap = buildLayoutIndexMap(wagonLayouts)
        val carriageOrderPos = buildCarriageOrderPos(carriageOrder)

        val allowedUids = availabilityMatrix.keys.filter { uid ->
            val m = seatsMeta[uid]
            m != null &&
                uid !in config.excludedSeats &&
                m.carriageNo !in config.excludedCarriages &&
                GrmParser.isSeatAllowed(m.seatTags, config.seatFilters)
        }
        if (availabilityMatrix.isNotEmpty() && allowedUids.isEmpty()) return emptyList()

        fun buildBookingUrl(startSeg: Int, fromName: String, toName: String, pax: Int): String? {
            if (defaultTravelDate.isBlank()) return null
            val fEva = stationEvas[fromName].orEmpty()
            val tEva = stationEvas[toName].orEmpty()
            if (fEva.isEmpty() || tEva.isEmpty()) return null
            val depT = departureTimes.getOrNull(startSeg)?.takeIf { it.isNotBlank() } ?: "08:00"
            val sDate = segmentDates.getOrNull(startSeg)?.takeIf { it.isNotBlank() } ?: defaultTravelDate
            return GrmParser.buildEicSearchUrl(fEva, tEva, sDate, depT, directOnly = true, passengerCount = pax)
        }

        if (groupMode == GroupMode.SPLIT_ALLOWED) {
            fun solveSplitPassenger(
                blocks: List<AvailabilityBlock>,
                pIdx: Int,
                anchorBySeg: Array<MutableList<String>>,
                requireAtLeastOneSeat: Boolean
            ): Pair<Double, List<AvailabilityBlock>>? {
                if (config.profile == OptimizationProfile.MINIMAL_TRANSFERS && !requireAtLeastOneSeat) {
                    val seatedOnly = blocks.filter { !it.isStanding }
                    if (seatedOnly.isNotEmpty()) {
                        val seatedRes = solveSplitPassenger(seatedOnly, pIdx, anchorBySeg, requireAtLeastOneSeat = true)
                        if (seatedRes != null) return seatedRes
                    }
                }

                fun scorePBlock(b: AvailabilityBlock): Double {
                    val baseScore = scoreSingleBlock(b, totalTripMin, numSegments, config, segmentDurations)
                    if (b.isStanding || pIdx == 1) return baseScore
                    var proxBonus = 0.0
                    val bNbrs = nbrMap[b.seat.seatUid].orEmpty()
                    val bComp = b.seat.compartmentNo ?: fallbackCompartmentNo(b.seat.seatNo)
                    val segCnt = max(1, b.endSeg - b.startSeg).toDouble()
                    for (sK in b.startSeg until b.endSeg) {
                        val anchors = anchorBySeg[sK]
                        if (anchors.isEmpty()) continue
                        if (anchors.any { it in bNbrs }) {
                            proxBonus += 90.0 / segCnt
                        } else if (anchors.any { aUid ->
                                val am = seatsMeta[aUid]
                                am != null && am.carriageNo == b.seat.carriageNo &&
                                    (am.compartmentNo ?: fallbackCompartmentNo(am.seatNo)) == bComp
                            }
                        ) {
                            proxBonus += 60.0 / segCnt
                        } else if (anchors.any { aUid -> seatsMeta[aUid]?.carriageNo == b.seat.carriageNo }) {
                            proxBonus += 30.0 / segCnt
                        }
                    }
                    return baseScore + proxBonus
                }

                return runFactoredDagDp(
                    activeBlocks = blocks,
                    numSegments = numSegments,
                    config = config,
                    requireAtLeastOneSeat = requireAtLeastOneSeat,
                    layoutIndexMap = layoutIndexMap,
                    carriageOrderPos = carriageOrderPos,
                    scoreFn = ::scorePBlock
                )
            }

            val strategies = ArrayList<OptimizationStrategy>()
            val bannedFirstSeats = HashSet<String>()
            val seenSigs = HashSet<List<Triple<Int, String, Pair<Int, Int>>>>()
            for (rank in 1..topK) {
                val remMatrix = LinkedHashMap<String, MutableList<Int>>()
                for (uid in allowedUids) {
                    if (uid !in bannedFirstSeats) {
                        availabilityMatrix[uid]?.let { remMatrix[uid] = it.toMutableList() }
                    }
                }
                val allSteps = ArrayList<PathStep>()
                val carsUsed = ArrayList<Int>()
                val tickets = ArrayList<String>()
                val instructions = ArrayList<String>()
                val anchorBySeg = Array<MutableList<String>>(numSegments) { ArrayList() }
                var totTransfers = 0
                var totStanding = 0
                var totScore = 0.0
                var firstPrimary: String? = null
                var okAll = true

                for (pIdx in 1..k) {
                    val pruned = pruneEquivalentSeats(
                        remMatrix,
                        seatsMeta,
                        config.excludedSeats,
                        config.excludedCarriages,
                        config.seatFilters,
                        preservePrivacyDistinct = (pIdx > 1),
                        wagonLayouts = wagonLayouts
                    )
                    val blocks = generateCandidateBlocks(pruned, seatsMeta, segmentDurations)
                    var res = solveSplitPassenger(blocks, pIdx, anchorBySeg, requireAtLeastOneSeat = false)
                    if (res != null && res.second.all { it.isStanding } && blocks.any { !it.isStanding }) {
                        res = solveSplitPassenger(blocks, pIdx, anchorBySeg, requireAtLeastOneSeat = true) ?: res
                    }
                    if (res == null) {
                        okAll = false
                        break
                    }
                    totScore += res.first
                    val pPath = mergeConsecutiveStandingBlocks(res.second)
                    val pSeated = pPath.filter { !it.isStanding }
                    totTransfers += max(0, pSeated.size - 1)
                    totStanding += pPath.filter { it.isStanding }.sumOf { it.durationMin }
                    if (pIdx == 1 && pSeated.isNotEmpty()) {
                        firstPrimary = pSeated.maxByOrNull { it.durationMin }?.seat?.seatUid
                    }
                    for (bIdx in pPath.indices) {
                        val b = pPath[bIdx]
                        val fromName = stationNames[b.startSeg]
                        val toName = stationNames[b.endSeg]
                        if (!b.isStanding) {
                            if (b.seat.carriageNo !in carsUsed) carsUsed.add(b.seat.carriageNo)
                            for (sK in b.startSeg until b.endSeg) {
                                remMatrix[b.seat.seatUid]?.let { if (sK < it.size) it[sK] = 0 }
                                anchorBySeg[sK].add(b.seat.seatUid)
                            }
                        }
                        val sInt = b.seat.seatNo.toIntOrNull()
                        val compNo = b.seat.compartmentNo ?: if (sInt != null) { if (sInt >= 10) sInt / 10 else 1 } else null
                        val transferInstr = if (bIdx > 0) {
                            val prevB = pPath[bIdx - 1]
                            when {
                                b.isStanding ->
                                    "Na stacji $fromName zwolnij miejsce ${prevB.seat.seatNo} (korytarz na ${b.durationMin} min)."
                                prevB.isStanding ->
                                    "Na stacji $fromName zajmij miejsce ${b.seat.seatNo} w wagonie ${b.seat.carriageNo}."
                                prevB.seat.carriageNo == b.seat.carriageNo ->
                                    "Na stacji $fromName przesiądź się w wagonie ${b.seat.carriageNo} z miejsca ${prevB.seat.seatNo} na ${b.seat.seatNo}."
                                else ->
                                    "Na stacji $fromName przejdź z wagonu ${prevB.seat.carriageNo} (m. ${prevB.seat.seatNo}) do wagonu ${b.seat.carriageNo} na miejsce ${b.seat.seatNo}."
                            }
                        } else null
                        val (stepStandingStatus, stepSpecialTags) = if (b.isStanding) {
                            computeStandingMetadata(b.startSeg, b.endSeg, availabilityMatrix, seatsMeta, config, segmentStandingStatuses)
                        } else {
                            null to emptyList()
                        }
                        val (stepDep, stepArr) = resolveStepTimes(b.startSeg, b.endSeg, b.durationMin, departureTimes, arrivalTimes)
                        allSteps.add(
                            PathStep(
                                seatUid = b.seat.seatUid,
                                carriageNo = b.seat.carriageNo,
                                seatNo = b.seat.seatNo,
                                fromStationIdx = b.startSeg,
                                toStationIdx = b.endSeg,
                                fromStationName = fromName,
                                toStationName = toName,
                                durationMin = b.durationMin,
                                isStanding = b.isStanding,
                                transferInstruction = transferInstr,
                                compartment = compNo,
                                seatTags = b.seat.seatTags,
                                bookingUrl = buildBookingUrl(b.startSeg, fromName, toName, pax = 1),
                                standingStatus = stepStandingStatus,
                                availableSpecialTags = stepSpecialTags,
                                passengerIndex = pIdx,
                                groupSeats = if (b.isStanding) emptyList() else listOf(b.seat.seatNo),
                                groupSeatUids = if (b.isStanding) emptyList() else listOf(b.seat.seatUid),
                                departureTime = stepDep,
                                arrivalTime = stepArr
                            )
                        )
                        if (!b.isStanding) {
                            tickets.add("Osoba $pIdx: $fromName -> $toName (Wagon ${b.seat.carriageNo}, m. ${b.seat.seatNo})")
                            instructions.add("Osoba $pIdx: $fromName -> $toName: Wagon ${b.seat.carriageNo}, m. ${b.seat.seatNo}")
                        } else {
                            instructions.add("Osoba $pIdx: $fromName -> $toName: korytarz (${b.durationMin} min)")
                        }
                    }
                }
                if (!okAll || allSteps.isEmpty() || allSteps.all { it.isStanding }) break
                val sig = allSteps.map { Triple(it.passengerIndex, it.seatUid, it.fromStationIdx to it.toStationIdx) }
                if (!seenSigs.add(sig)) break
                if (firstPrimary != null) bannedFirstSeats.add(firstPrimary)
                val title = when {
                    totTransfers == 0 && totStanding == 0 -> "${formatPassengersPl(k)} · bez przesiadek (indywidualnie)"
                    totStanding == 0 -> "${formatPassengersPl(k)} · łącznie ${formatTransfersPl(totTransfers)}"
                    else -> "${formatPassengersPl(k)} · ${formatTransfersPl(totTransfers)}, korytarz $totStanding min"
                }
                strategies.add(
                    OptimizationStrategy(
                        rank = rank,
                        title = title,
                        totalScore = kotlin.math.round((totScore / k) * 100.0) / 100.0,
                        transfersCount = totTransfers,
                        totalStandingMin = totStanding,
                        carriagesUsed = carsUsed,
                        steps = allSteps,
                        ticketsToBuy = tickets,
                        purchaseInstructions = instructions,
                        passengerCount = k,
                        groupMode = GroupMode.SPLIT_ALLOWED,
                        groupSummary = "${formatPassengersPl(k)} · najdłuższe fotele (można osobno)"
                    )
                )
            }
            return strategies
        }

        // TOGETHER mode: DAG over compact K-seat group blocks
        data class GroupBlock(
            val id: String,
            val uids: List<String>,
            val carriageNo: Int,
            val startSeg: Int,
            val endSeg: Int,
            val durationMin: Int,
            val isStanding: Boolean,
            val bonus: Double,
            val proximityLabel: String?
        )

        val strategies = ArrayList<OptimizationStrategy>()
        val excludedUids = HashSet<String>(config.excludedSeats)
        val seenSigs = HashSet<List<Triple<List<String>, Int, Int>>>()

        for (rank in 1..topK) {
            val gBlocks = ArrayList<GroupBlock>()
            val activeUids = allowedUids.filter { it !in excludedUids }
            for (i in 0 until numSegments) {
                var dur = 0
                var freeHere = activeUids.filter { u -> availabilityMatrix[u]?.getOrNull(i) == 1 }
                for (j in (i + 1)..numSegments) {
                    if (j > i + 1) {
                        val segIdx = j - 1
                        freeHere = freeHere.filter { u -> availabilityMatrix[u]?.getOrNull(segIdx) == 1 }
                    }
                    dur += segmentDurations[j - 1]
                    if (freeHere.size < k) break
                    val byCar = freeHere.groupBy { seatsMeta[it]?.carriageNo ?: 0 }
                    var foundSameCar = false
                    for ((cNo, cUids) in byCar.toSortedMap()) {
                        if (cUids.size >= k) {
                            val cl = pickBestClusterInPool(cUids, k, seatsMeta, nbrMap, carriageOrder) ?: continue
                            foundSameCar = true
                            gBlocks.add(GroupBlock("G_${cNo}_${cl.uids.joinToString("_")}_${i}_$j", cl.uids, cNo, i, j, dur, false, cl.bonus, cl.label))
                        }
                    }
                    if (!foundSameCar) {
                        val cl = pickBestClusterInPool(freeHere, k, seatsMeta, nbrMap, carriageOrder)
                        if (cl != null) {
                            val leadCar = seatsMeta[cl.uids.first()]?.carriageNo ?: 0
                            gBlocks.add(GroupBlock("GM_${cl.uids.joinToString("_")}_${i}_$j", cl.uids, leadCar, i, j, dur, false, cl.bonus, cl.label))
                        }
                    }
                }
            }
            if (gBlocks.isEmpty()) break
            for (i in 0 until numSegments) {
                gBlocks.add(GroupBlock("GSTAND_${i}_${i + 1}", emptyList(), 0, i, i + 1, segmentDurations[i], true, 0.0, null))
            }

            val byStart = Array(numSegments) { ArrayList<GroupBlock>() }
            val bmap = HashMap<String, GroupBlock>(gBlocks.size)
            for (gb in gBlocks) {
                byStart[gb.startSeg].add(gb)
                bmap[gb.id] = gb
            }

            fun scoreGb(gb: GroupBlock): Double {
                val (_, transferMult) = getProfileMultipliers(config.profile)
                if (gb.isStanding) return -config.pStandingPerMin * transferMult * gb.durationMin
                val ratio = gb.durationMin.toDouble() / totalTripMin.toDouble()
                var sc = config.wDuration * ratio.pow(1.6)
                if (gb.endSeg == numSegments) sc += config.wFinalBonus * ratio
                sc += gb.bonus * ratio
                val avgPen = gb.uids.sumOf { GrmParser.seatTierPenalty(seatsMeta[it]?.seatTags.orEmpty()) } / max(1, gb.uids.size)
                return sc - avgPen
            }

            fun transferPen(a: GroupBlock, b: GroupBlock): Double {
                val (_, transferMult) = getProfileMultipliers(config.profile)
                if (a.isStanding && b.isStanding) return 0.0
                if (a.isStanding || b.isStanding) return config.pBaseTransfer * transferMult + 100.0
                if (a.uids == b.uids) return 0.0
                val la = seatsMeta[a.uids.first()] ?: return config.pBaseTransfer
                val lb = seatsMeta[b.uids.first()] ?: return config.pBaseTransfer
                return calculateTransferPenaltyIndexed(la, lb, false, config, layoutIndexMap, carriageOrderPos)
            }

            val dp = HashMap<String, Pair<Double, String?>>(gBlocks.size)
            for (sIdx in (numSegments - 1) downTo 0) {
                for (gb in byStart[sIdx]) {
                    val sc = scoreGb(gb)
                    if (gb.endSeg == numSegments) {
                        dp[gb.id] = sc to null
                        continue
                    }
                    var bestV = -1e12
                    var bestN: String? = null
                    for (nxt in byStart[gb.endSeg]) {
                        if (!gb.isStanding && !nxt.isStanding && gb.uids == nxt.uids) continue
                        val nd = dp[nxt.id] ?: continue
                        val v = sc - transferPen(gb, nxt) + nd.first
                        if (v > bestV) {
                            bestV = v
                            bestN = nxt.id
                        }
                    }
                    if (bestN != null) dp[gb.id] = bestV to bestN
                }
            }

            var bestTotal = -1e12
            var bestSid: String? = null
            for (gb in byStart[0]) {
                val d = dp[gb.id] ?: continue
                if (d.first > bestTotal) {
                    bestTotal = d.first
                    bestSid = gb.id
                }
            }
            if (bestSid == null) break

            val rawPath = ArrayList<GroupBlock>()
            var cur: String? = bestSid
            while (cur != null) {
                val gb = bmap[cur] ?: break
                rawPath.add(gb)
                cur = dp[cur]?.second
            }
            val path = ArrayList<GroupBlock>()
            for (gb in rawPath) {
                val prev = path.lastOrNull()
                if (gb.isStanding && prev != null && prev.isStanding) {
                    path[path.lastIndex] = prev.copy(endSeg = gb.endSeg, durationMin = prev.durationMin + gb.durationMin)
                } else {
                    path.add(gb)
                }
            }

            val sig = path.map { Triple(it.uids, it.startSeg, it.endSeg) }
            if (!seenSigs.add(sig)) break

            val steps = ArrayList<PathStep>()
            val carsUsed = ArrayList<Int>()
            val tickets = ArrayList<String>()
            val instructions = ArrayList<String>()
            var standingMin = 0
            var ticketNr = 1

            for (idx in path.indices) {
                val gb = path[idx]
                val fromName = stationNames[gb.startSeg]
                val toName = stationNames[gb.endSeg]
                val bUrl = buildBookingUrl(gb.startSeg, fromName, toName, pax = k)
                val (stepDep, stepArr) = resolveStepTimes(gb.startSeg, gb.endSeg, gb.durationMin, departureTimes, arrivalTimes)
                if (gb.isStanding) {
                    standingMin += gb.durationMin
                    val (stepStandingStatus, stepSpecialTags) = computeStandingMetadata(
                        gb.startSeg, gb.endSeg, availabilityMatrix, seatsMeta, config, segmentStandingStatuses
                    )
                    steps.add(
                        PathStep(
                            seatUid = "STANDING",
                            carriageNo = 0,
                            seatNo = "KORYTARZ",
                            fromStationIdx = gb.startSeg,
                            toStationIdx = gb.endSeg,
                            fromStationName = fromName,
                            toStationName = toName,
                            durationMin = gb.durationMin,
                            isStanding = true,
                            bookingUrl = bUrl,
                            standingStatus = stepStandingStatus,
                            availableSpecialTags = stepSpecialTags,
                            passengerIndex = 0,
                            departureTime = stepDep,
                            arrivalTime = stepArr
                        )
                    )
                    instructions.add("Odcinek $fromName -> $toName: brak $k wolnych miejsc razem – korytarz (${gb.durationMin} min)")
                    continue
                }
                val metas = gb.uids.mapNotNull { seatsMeta[it] }
                val distinctCars = metas.map { it.carriageNo }.distinct().sorted()
                distinctCars.forEach { if (it !in carsUsed) carsUsed.add(it) }
                val carNo = distinctCars.firstOrNull() ?: gb.carriageNo
                val seatNoLabel = if (distinctCars.size == 1) {
                    metas.joinToString(", ") { it.seatNo }
                } else {
                    metas.joinToString(", ") { "W${it.carriageNo} m.${it.seatNo}" }
                }
                val mergedTags = metas.flatMap { it.seatTags }.distinct()
                val comps = metas.map { m ->
                    val n = m.seatNo.toIntOrNull()
                    m.compartmentNo ?: if (n != null && n >= 10) n / 10 else 1
                }.toSet()
                val compNo = if (comps.size == 1) comps.first() else null
                val transferInstr = if (idx > 0 && !path[idx - 1].isStanding) {
                    val prevCars = path[idx - 1].uids.mapNotNull { seatsMeta[it]?.carriageNo }.distinct().sorted()
                    when {
                        distinctCars.size == 1 && prevCars.size == 1 && prevCars[0] == carNo ->
                            "Na stacji $fromName przesiądźcie się razem w wagonie $carNo na miejsca: $seatNoLabel."
                        distinctCars.size == 1 ->
                            "Na stacji $fromName przejdźcie razem do wagonu $carNo na miejsca: $seatNoLabel."
                        else ->
                            "Na stacji $fromName przesiadka grupy na miejsca: $seatNoLabel."
                    }
                } else null

                steps.add(
                    PathStep(
                        seatUid = gb.uids.first(),
                        carriageNo = carNo,
                        seatNo = seatNoLabel,
                        fromStationIdx = gb.startSeg,
                        toStationIdx = gb.endSeg,
                        fromStationName = fromName,
                        toStationName = toName,
                        durationMin = gb.durationMin,
                        isStanding = false,
                        transferInstruction = transferInstr,
                        compartment = compNo,
                        seatTags = mergedTags,
                        bookingUrl = bUrl,
                        passengerIndex = 0,
                        groupSeats = metas.map { it.seatNo },
                        groupSeatUids = gb.uids,
                        proximityLabel = gb.proximityLabel,
                        departureTime = stepDep,
                        arrivalTime = stepArr
                    )
                )
                val proxSuffix = gb.proximityLabel?.let { " ($it)" }.orEmpty()
                if (distinctCars.size == 1) {
                    tickets.add("Krok $ticketNr ($k bilety): $fromName -> $toName (Wagon $carNo, m. $seatNoLabel)$proxSuffix")
                    instructions.add("Krok $ticketNr (${formatPassengersPl(k)} razem): $fromName -> $toName: Wagon $carNo, miejsca $seatNoLabel$proxSuffix")
                } else {
                    tickets.add("Krok $ticketNr ($k bilety): $fromName -> $toName ($seatNoLabel)$proxSuffix")
                    instructions.add("Krok $ticketNr (${formatPassengersPl(k)}): $fromName -> $toName: $seatNoLabel$proxSuffix")
                }
                ticketNr++
            }

            val seatedBlocks = path.filter { !it.isStanding }
            val transfersCount = max(0, seatedBlocks.size - 1)
            if (seatedBlocks.isNotEmpty()) {
                seatedBlocks.maxByOrNull { it.durationMin }?.uids?.forEach { excludedUids.add(it) }
            } else break

            val bestProx = seatedBlocks.firstOrNull()?.proximityLabel ?: "Korytarz"
            val title = when {
                transfersCount == 0 && standingMin == 0 -> "${formatPassengersPl(k)} razem · bez przesiadek"
                standingMin == 0 -> "${formatPassengersPl(k)} razem · ${formatTransfersPl(transfersCount)}"
                else -> "${formatPassengersPl(k)} razem · ${formatTransfersPl(transfersCount)}, korytarz $standingMin min"
            }

            strategies.add(
                OptimizationStrategy(
                    rank = rank,
                    title = title,
                    totalScore = kotlin.math.round(bestTotal * 100.0) / 100.0,
                    transfersCount = transfersCount,
                    totalStandingMin = standingMin,
                    carriagesUsed = carsUsed,
                    steps = steps,
                    ticketsToBuy = tickets,
                    purchaseInstructions = instructions,
                    passengerCount = k,
                    groupMode = GroupMode.TOGETHER,
                    groupSummary = "${formatPassengersPl(k)} · $bestProx"
                )
            )
        }
        return strategies
    }
}
