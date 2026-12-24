package pl.siadaicie.app.optimizer

import pl.siadaicie.app.domain.FullTrainAvailabilityMap
import pl.siadaicie.app.domain.SeatFilterPrefs
import pl.siadaicie.app.domain.StationInfo
import pl.siadaicie.app.domain.WagonLayout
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
    val proximityLabel: String? = null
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
    val disconnectedCarriages: List<Pair<Int, Int>> = emptyList()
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
        val useOrder = carriageOrder.isNotEmpty() && cA in carriageOrder && cB in carriageOrder
        val idxA = if (useOrder) carriageOrder.indexOf(cA) else -1
        val idxB = if (useOrder) carriageOrder.indexOf(cB) else -1
        val deltaC = if (useOrder) abs(idxA - idxB) else abs(cA - cB)

        for ((d1, d2) in config.disconnectedCarriages) {
            if (useOrder && d1 in carriageOrder && d2 in carriageOrder) {
                val i1 = carriageOrder.indexOf(d1)
                val i2 = carriageOrder.indexOf(d2)
                val lowI = min(i1, i2)
                val highI = max(i1, i2)
                if (min(idxA, idxB) <= lowI && max(idxA, idxB) >= highI) {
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
            val layout = findWagonLayout(wagonLayouts, cA)
            val layoutSeatA = layout?.seats?.firstOrNull { it.seatNo == seatA.seatNo }
            val layoutSeatB = layout?.seats?.firstOrNull { it.seatNo == seatB.seatNo }
            val compA = layoutSeatA?.compartment ?: seatA.compartmentNo ?: fallbackCompartmentNo(seatA.seatNo)
            val compB = layoutSeatB?.compartment ?: seatB.compartmentNo ?: fallbackCompartmentNo(seatB.seatNo)

            val isDirectLayoutNeighbor = (layoutSeatA != null && seatB.seatNo in layoutSeatA.neighbors) ||
                (layoutSeatB != null && seatA.seatNo in layoutSeatB.neighbors)

            val isDirectPkpNeighbor = if (layout == null || (layoutSeatA == null && layoutSeatB == null)) {
                if (compA != null && compA == compB) {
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
                    seatB.seatNo in GrmParser.pkpCompartmentNeighbors(seatA.seatNo, compSlots) ||
                        seatA.seatNo in GrmParser.pkpCompartmentNeighbors(seatB.seatNo, compSlots)
                } else {
                    false
                }
            } else {
                false
            }

            val hasValidCoords = layout != null &&
                layoutSeatA != null &&
                layoutSeatB != null &&
                layoutHasValidCoordinates(layout)
            val dMin = if (hasValidCoords) computeLayoutDMin(layout!!) else 32.0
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
            val crossedWars = if (carriageOrder.isNotEmpty()) {
                val iA = carriageOrder.indexOf(cA)
                val iB = carriageOrder.indexOf(cB)
                val iW = carriageOrder.indexOf(wars)
                if (iA >= 0 && iB >= 0 && iW >= 0) {
                    min(iA, iB) < iW && iW < max(iA, iB)
                } else {
                    min(cA, cB) < wars && wars < max(cA, cB)
                }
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
        val numSegments = segmentDurations.size
        if (numSegments == 0) return null
        val totalTripMin = segmentDurations.sum()
        val (_, transferMult) = getProfileMultipliers(config.profile)

        val activeBlocks = blocks.filter { b ->
            b.isStanding ||
                (b.seat.seatUid !in excludedPrimarySeats && b.seat.carriageNo !in excludedCarriages)
        }

        // When MINIMAL_TRANSFERS is active (and we are not in the seated-or-standing fallback pass),
        // prefer a 100% seated path whenever one exists so transferMult never pushes the user onto the corridor.
        if (config.profile == OptimizationProfile.MINIMAL_TRANSFERS && !requireAtLeastOneSeat) {
            val seatedOnlyBlocks = activeBlocks.filter { !it.isStanding }
            if (seatedOnlyBlocks.isNotEmpty()) {
                val seatedRes = findOptimalPath(
                    blocks = seatedOnlyBlocks,
                    segmentDurations = segmentDurations,
                    config = config,
                    excludedPrimarySeats = excludedPrimarySeats,
                    excludedCarriages = excludedCarriages,
                    requireAtLeastOneSeat = true,
                    privacyCtx = privacyCtx,
                    wagonLayouts = wagonLayouts,
                    carriageOrder = carriageOrder
                )
                if (seatedRes != null) return seatedRes
            }
        }

        val blocksByStart = Array(numSegments) { ArrayList<AvailabilityBlock>() }
        val blockMap = HashMap<String, AvailabilityBlock>(activeBlocks.size)
        for (b in activeBlocks) {
            if (b.startSeg in 0 until numSegments) {
                blocksByStart[b.startSeg].add(b)
                blockMap[b.blockId] = b
            }
        }

        val dp = HashMap<String, Pair<Double, String?>>(activeBlocks.size)
        val dpSeated = HashMap<String, Pair<Double, String?>>(activeBlocks.size)

        for (sIdx in (numSegments - 1) downTo 0) {
            for (b in blocksByStart[sIdx]) {
                val bScore = scoreSingleBlock(b, totalTripMin, numSegments, config, segmentDurations, privacyCtx)
                if (b.endSeg == numSegments) {
                    dp[b.blockId] = bScore to null
                    if (!b.isStanding) {
                        dpSeated[b.blockId] = bScore to null
                    }
                    continue
                }

                var bestNextVal = -1e12
                var bestNextId: String? = null
                var bestSeatedNextVal = -1e12
                var bestSeatedNextId: String? = null
                for (nextB in blocksByStart[b.endSeg]) {
                    if (!b.isStanding && b.seat.seatUid == nextB.seat.seatUid) continue
                    var penalty = calculateTransferPenalty(
                        b.seat,
                        nextB.seat,
                        nextB.isStanding,
                        config,
                        wagonLayouts = wagonLayouts,
                        carriageOrder = carriageOrder
                    )
                    if (requireAtLeastOneSeat && (b.isStanding != nextB.isStanding)) {
                        penalty = config.pBaseTransfer * transferMult * 0.35 + 100.0
                    }

                    val nextDp = dp[nextB.blockId]
                    if (nextDp != null) {
                        val candidateVal = bScore - penalty + nextDp.first
                        if (candidateVal > bestNextVal) {
                            bestNextVal = candidateVal
                            bestNextId = nextB.blockId
                        }
                    }

                    val seatedNextVal = if (!b.isStanding) dp[nextB.blockId]?.first else dpSeated[nextB.blockId]?.first
                    if (seatedNextVal != null) {
                        val candidateSeated = bScore - penalty + seatedNextVal
                        if (candidateSeated > bestSeatedNextVal) {
                            bestSeatedNextVal = candidateSeated
                            bestSeatedNextId = nextB.blockId
                        }
                    }
                }
                if (bestNextId != null) {
                    dp[b.blockId] = bestNextVal to bestNextId
                }
                if (bestSeatedNextId != null) {
                    dpSeated[b.blockId] = bestSeatedNextVal to bestSeatedNextId
                }
            }
        }

        val startMap = if (requireAtLeastOneSeat) dpSeated else dp
        var bestTotalScore = -1e12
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
            val nextPair = if (requireAtLeastOneSeat && !seenSeat) dpSeated[currId] else dp[currId]
            currId = nextPair?.second
        }
        return bestTotalScore to path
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
        carriageOrder: List<Int> = emptyList()
    ): List<OptimizationStrategy> {
        val hasAnyAllowedSeat = availabilityMatrix.keys.any { uid ->
            val m = seatsMeta[uid]
            m != null && GrmParser.isSeatAllowed(m.seatTags, config.seatFilters)
        }
        if (availabilityMatrix.isNotEmpty() && !hasAnyAllowedSeat) {
            return emptyList()
        }

        val isAutoMode = seatsMeta.values.any { it.seatNo.startsWith("AUTO") }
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
                segmentStandingStatuses = segmentStandingStatuses
            )
        }
        val privacyCtx = buildPrivacyContext(availabilityMatrix, seatsMeta, wagonLayouts, segmentDurations.size)
        val isPrivacyProfile = config.profile == OptimizationProfile.MAX_PRIVACY
        val strategies = ArrayList<OptimizationStrategy>()
        val excludedSeats = HashSet<String>()
        val excludedCarriages = HashSet<Int>()
        val seenSignatures = HashSet<List<Triple<String, Int, Int>>>()
        var prevHadStanding = false

        for (rank in 1..topK) {
            var res: Pair<Double, List<AvailabilityBlock>>? = null
            if (excludedCarriages.isNotEmpty()) {
                val prunedDiv = pruneEquivalentSeats(
                    availabilityMatrix,
                    seatsMeta,
                    excludedSeats,
                    excludedCarriages,
                    config.seatFilters,
                    privacyCtx = privacyCtx,
                    preservePrivacyDistinct = isPrivacyProfile,
                    wagonLayouts = wagonLayouts
                )
                if (prunedDiv.isNotEmpty()) {
                    val blocksDiv = generateCandidateBlocks(prunedDiv, seatsMeta, segmentDurations)
                    var candidate = findOptimalPath(
                        blocksDiv,
                        segmentDurations,
                        config,
                        requireAtLeastOneSeat = false,
                        privacyCtx = privacyCtx,
                        wagonLayouts = wagonLayouts,
                        carriageOrder = carriageOrder
                    )
                    if (candidate != null &&
                        prevHadStanding &&
                        candidate.second.all { it.isStanding } &&
                        blocksDiv.any { !it.isStanding }
                    ) {
                        candidate = findOptimalPath(
                            blocksDiv,
                            segmentDurations,
                            config,
                            requireAtLeastOneSeat = true,
                            privacyCtx = privacyCtx,
                            wagonLayouts = wagonLayouts,
                            carriageOrder = carriageOrder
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
                    emptySet(),
                    config.seatFilters,
                    privacyCtx = privacyCtx,
                    preservePrivacyDistinct = isPrivacyProfile,
                    wagonLayouts = wagonLayouts
                )
                if (pruned.isNotEmpty()) {
                    val blocks = generateCandidateBlocks(pruned, seatsMeta, segmentDurations)
                    res = findOptimalPath(
                        blocks,
                        segmentDurations,
                        config,
                        requireAtLeastOneSeat = false,
                        privacyCtx = privacyCtx,
                        wagonLayouts = wagonLayouts,
                        carriageOrder = carriageOrder
                    )
                    if (res != null &&
                        res.second.all { it.isStanding } &&
                        blocks.any { !it.isStanding }
                    ) {
                        val fallbackSeated = findOptimalPath(
                            blocks,
                            segmentDurations,
                            config,
                            requireAtLeastOneSeat = true,
                            privacyCtx = privacyCtx,
                            wagonLayouts = wagonLayouts,
                            carriageOrder = carriageOrder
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
                        if (oUid != b.seat.seatUid) {
                            val oMeta = seatsMeta[oUid]
                            if (oMeta != null &&
                                oMeta.carriageNo == b.seat.carriageNo &&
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
                        GrmParser.buildEicSearchUrl(fEva, tEva, sDate, depT, directOnly = true)
                    } else null
                } else null

                var stepStandingStatus = if (b.isStanding) {
                    worstStandingStatus(segmentStandingStatuses, b.startSeg, b.endSeg)
                } else null
                val stepSpecialTags = LinkedHashSet<String>()
                if (b.isStanding) {
                    for (segIdx in b.startSeg until b.endSeg) {
                        for ((uid, vec) in availabilityMatrix) {
                            if (vec.getOrNull(segIdx) == 1) {
                                val m = seatsMeta[uid] ?: continue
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
                }
                if (b.isStanding && stepStandingStatus == null) {
                    val allSegsHaveFilteredSpecialSeats = (b.startSeg until b.endSeg).all { segIdx ->
                        availabilityMatrix.any { (uid, vec) ->
                            vec.getOrNull(segIdx) == 1 &&
                                seatsMeta[uid]?.let { m ->
                                    !GrmParser.isSeatAllowed(m.seatTags, config.seatFilters)
                                } == true
                        }
                    }
                    if (allSegsHaveFilteredSpecialSeats) {
                        stepStandingStatus = "SPECIAL_ONLY"
                    }
                }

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
                        availableSpecialTags = stepSpecialTags.toList(),
                        adjacentFreeRatio = pm.adjRatio,
                        compartmentFreeRatio = pm.compRatio,
                        privacyLabel = pm.label
                    )
                )
            }

            val nonStandingBlocks = path.filter { !it.isStanding }
            if (nonStandingBlocks.isNotEmpty()) {
                val longestBlock = nonStandingBlocks.maxBy { it.durationMin }
                excludedSeats.add(longestBlock.seat.seatUid)
                if (carriagesUsed.size == 1) {
                    excludedCarriages.add(carriagesUsed[0])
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
        currentStrategies: List<OptimizationStrategy>
    ): String? {
        if (seatFilters.allowBike || map.noSeatmapMode) return null
        val matrix = availabilityMapToMatrix(map)
        if (matrix.availabilityMatrix.isEmpty()) return null
        val hasBikeSeats = matrix.seatsMeta.values.any { GrmParser.TAG_BIKE in it.seatTags }
        if (!hasBikeSeats) return null

        val bikeStrategies = solveTopStrategies(
            availabilityMatrix = matrix.availabilityMatrix,
            seatsMeta = matrix.seatsMeta,
            stationNames = matrix.stationNames,
            segmentDurations = matrix.segmentDurations,
            config = OptimizerConfig(
                profile = profile,
                seatFilters = seatFilters.copy(allowBike = true)
            ),
            topK = 1,
            wagonLayouts = map.wagonLayouts,
            carriageOrder = map.carriageOrder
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
        segmentStandingStatuses: List<String?> = emptyList()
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
                    GrmParser.buildEicSearchUrl(fEva, tEva, sDate, depT, directOnly = true)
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
                        standingStatus = gapStatus
                    )
                )
                purchaseInstructions.add(
                    "Odcinek $fromName -> $toName: brak miejsc ogólnodostępnych — przesiadka / miejsca specjalne lub korytarz ($durMin min)"
                )
            } else {
                seatedLegsCount++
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
                        bookingUrl = bookingUrl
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
                purchaseInstructions = purchaseInstructions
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
        groupMode: GroupMode = GroupMode.TOGETHER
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
                carriageOrder = carriageOrder
            )
        }

        val numSegments = segmentDurations.size
        val totalTripMin = max(1, segmentDurations.sum())
        val nbrMap = buildNeighborUidMap(seatsMeta, wagonLayouts)

        fun buildBookingUrl(startSeg: Int, fromName: String, toName: String): String? {
            if (defaultTravelDate.isBlank()) return null
            val fEva = stationEvas[fromName].orEmpty()
            val tEva = stationEvas[toName].orEmpty()
            if (fEva.isEmpty() || tEva.isEmpty()) return null
            val depT = departureTimes.getOrNull(startSeg)?.takeIf { it.isNotBlank() } ?: "08:00"
            val sDate = segmentDates.getOrNull(startSeg)?.takeIf { it.isNotBlank() } ?: defaultTravelDate
            return GrmParser.buildEicSearchUrl(fEva, tEva, sDate, depT, directOnly = true)
        }

        if (groupMode == GroupMode.SPLIT_ALLOWED) {
            val strategies = ArrayList<OptimizationStrategy>()
            val bannedFirstSeats = HashSet<String>()
            for (rank in 1..topK) {
                val remMatrix = LinkedHashMap<String, MutableList<Int>>()
                for ((uid, vec) in availabilityMatrix) {
                    if (uid !in bannedFirstSeats) remMatrix[uid] = vec.toMutableList()
                }
                val allSteps = ArrayList<PathStep>()
                val carsUsed = ArrayList<Int>()
                val tickets = ArrayList<String>()
                val instructions = ArrayList<String>()
                var totTransfers = 0
                var totStanding = 0
                var totScore = 0.0
                var firstPrimary: String? = null
                var okAll = true

                for (pIdx in 1..k) {
                    val pruned = pruneEquivalentSeats(
                        remMatrix,
                        seatsMeta,
                        emptySet(),
                        emptySet(),
                        config.seatFilters,
                        wagonLayouts = wagonLayouts
                    )
                    val blocks = generateCandidateBlocks(pruned, seatsMeta, segmentDurations)
                    var res = findOptimalPath(
                        blocks,
                        segmentDurations,
                        config,
                        requireAtLeastOneSeat = false,
                        wagonLayouts = wagonLayouts,
                        carriageOrder = carriageOrder
                    )
                    if (res != null && res.second.all { it.isStanding } && blocks.any { !it.isStanding }) {
                        res = findOptimalPath(
                            blocks,
                            segmentDurations,
                            config,
                            requireAtLeastOneSeat = true,
                            wagonLayouts = wagonLayouts,
                            carriageOrder = carriageOrder
                        )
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
                    for (b in pPath) {
                        val fromName = stationNames[b.startSeg]
                        val toName = stationNames[b.endSeg]
                        if (!b.isStanding) {
                            if (b.seat.carriageNo !in carsUsed) carsUsed.add(b.seat.carriageNo)
                            for (sK in b.startSeg until b.endSeg) {
                                remMatrix[b.seat.seatUid]?.let { if (sK < it.size) it[sK] = 0 }
                            }
                        }
                        val sInt = b.seat.seatNo.toIntOrNull()
                        val compNo = b.seat.compartmentNo ?: if (sInt != null) { if (sInt >= 10) sInt / 10 else 1 } else null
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
                                compartment = compNo,
                                seatTags = b.seat.seatTags,
                                bookingUrl = buildBookingUrl(b.startSeg, fromName, toName),
                                passengerIndex = pIdx,
                                groupSeats = if (b.isStanding) emptyList() else listOf(b.seat.seatNo),
                                groupSeatUids = if (b.isStanding) emptyList() else listOf(b.seat.seatUid)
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
                if (!okAll || allSteps.isEmpty()) break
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

        val allowedUids = availabilityMatrix.keys.filter { uid ->
            val m = seatsMeta[uid]
            m != null && GrmParser.isSeatAllowed(m.seatTags, config.seatFilters)
        }
        if (availabilityMatrix.isNotEmpty() && allowedUids.isEmpty()) return emptyList()

        val strategies = ArrayList<OptimizationStrategy>()
        val excludedUids = HashSet<String>()
        val seenSigs = HashSet<List<Triple<List<String>, Int, Int>>>()

        for (rank in 1..topK) {
            val gBlocks = ArrayList<GroupBlock>()
            for (i in 0 until numSegments) {
                var dur = 0
                for (j in (i + 1)..numSegments) {
                    dur += segmentDurations[j - 1]
                    val freeHere = allowedUids.filter { u ->
                        u !in excludedUids && (i until j).all { s -> availabilityMatrix[u]?.getOrNull(s) == 1 }
                    }
                    if (freeHere.size < k) continue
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
                return calculateTransferPenalty(la, lb, false, config, wagonLayouts, carriageOrder)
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
                val bUrl = buildBookingUrl(gb.startSeg, fromName, toName)
                if (gb.isStanding) {
                    standingMin += gb.durationMin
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
                            passengerIndex = 0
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
                    if (path[idx - 1].carriageNo == carNo) "Na stacji $fromName przesiądźcie się razem w wagonie $carNo na miejsca: $seatNoLabel."
                    else "Na stacji $fromName przejdźcie razem do wagonu $carNo na miejsca: $seatNoLabel."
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
                        proximityLabel = gb.proximityLabel
                    )
                )
                val proxSuffix = gb.proximityLabel?.let { " ($it)" }.orEmpty()
                tickets.add("Krok $ticketNr ($k bilety): $fromName -> $toName (Wagon $carNo, m. $seatNoLabel)$proxSuffix")
                instructions.add("Krok $ticketNr (${formatPassengersPl(k)} razem): $fromName -> $toName: Wagon $carNo, miejsca $seatNoLabel$proxSuffix")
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
