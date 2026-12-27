package pl.siadaicie.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.siadaicie.app.domain.FullTrainAvailabilityMap
import pl.siadaicie.app.domain.SeatFilterPrefs
import pl.siadaicie.app.domain.SegmentAvailabilityMap
import pl.siadaicie.app.domain.WagonCorridorInfo
import pl.siadaicie.app.domain.WagonLayout
import pl.siadaicie.app.domain.WagonSeatLayout
import pl.siadaicie.app.optimizer.OptimizationProfile
import pl.siadaicie.app.optimizer.OptimizerConfig
import pl.siadaicie.app.optimizer.SeatMeta
import pl.siadaicie.app.optimizer.SeatOptimizer
import pl.siadaicie.app.scraper.GrmParser

class SeatOptimizerTest {

    @Test
    fun formatTransfersPl_handlesAllCases() {
        assertEquals("bez przesiadek", SeatOptimizer.formatTransfersPl(0))
        assertEquals("1 przesiadka", SeatOptimizer.formatTransfersPl(1))
        assertEquals("2 przesiadki", SeatOptimizer.formatTransfersPl(2))
        assertEquals("3 przesiadki", SeatOptimizer.formatTransfersPl(3))
        assertEquals("4 przesiadki", SeatOptimizer.formatTransfersPl(4))
        assertEquals("5 przesiadek", SeatOptimizer.formatTransfersPl(5))
        assertEquals("11 przesiadek", SeatOptimizer.formatTransfersPl(11))
        assertEquals("12 przesiadek", SeatOptimizer.formatTransfersPl(12))
        assertEquals("14 przesiadek", SeatOptimizer.formatTransfersPl(14))
        assertEquals("22 przesiadki", SeatOptimizer.formatTransfersPl(22))
    }

    @Test
    fun consecutiveStandingSegmentsMergedAndStandingTransferCostIsZero() {
        val matrix = mapOf(
            "11_14" to listOf(1, 0, 0, 0),
            "12_36" to listOf(0, 0, 0, 1)
        )
        val meta = mapOf(
            "11_14" to SeatMeta("11_14", 11, "14", 1),
            "12_36" to SeatMeta("12_36", 12, "36", 3)
        )
        val stations = listOf("Poznań Główny", "Września", "Konin", "Koło", "Warszawa Centralna")
        val durations = listOf(44, 21, 21, 95)

        val penaltyStanding = SeatOptimizer.calculateTransferPenalty(
            SeatMeta("STANDING", 0, "KORYTARZ"),
            SeatMeta("STANDING", 0, "KORYTARZ"),
            isStandingB = true,
            config = OptimizerConfig(profile = OptimizationProfile.BALANCED)
        )
        assertEquals(0.0, penaltyStanding, 0.0001)

        val strategies = SeatOptimizer.solveTopStrategies(matrix, meta, stations, durations, topK = 1)
        assertTrue(strategies.isNotEmpty())
        val best = strategies.first()
        assertEquals(1, best.transfersCount)
        assertEquals(42, best.totalStandingMin)
        assertEquals(3, best.steps.size)
        assertEquals("Optymalna kombinacja (1 przesiadka, korytarz 42 min)", best.title)
        assertTrue(best.steps[1].isStanding)
        assertEquals("Września", best.steps[1].fromStationName)
        assertEquals("Koło", best.steps[1].toStationName)
        assertEquals(42, best.steps[1].durationMin)
    }

    @Test
    fun goldenShotNoTransferStrategyProducedWithBookingUrl() {
        val availMap = FullTrainAvailabilityMap(
            trainNumber = "IC 1644",
            travelDate = "2026-11-30",
            fastPathUsed = true,
            totalRouteSegments = 1,
            segments = listOf(
                SegmentAvailabilityMap(
                    segmentIndex = 0,
                    fromStation = "Warszawa Centralna",
                    toStation = "Wrocław Główny",
                    departureTime = "15:20",
                    durationMin = 240,
                    fromEva = "5100065",
                    toEva = "5100069",
                    segmentDate = "2026-11-30",
                    carriages = mapOf("3" to listOf("14", "18"))
                )
            )
        )
        val matrix = SeatOptimizer.availabilityMapToMatrix(availMap)
        val strategies = SeatOptimizer.solveTopStrategies(
            availabilityMatrix = matrix.availabilityMatrix,
            seatsMeta = matrix.seatsMeta,
            stationNames = matrix.stationNames,
            segmentDurations = matrix.segmentDurations,
            stationEvas = mapOf("Warszawa Centralna" to "5100065", "Wrocław Główny" to "5100069"),
            departureTimes = listOf("15:20"),
            segmentDates = listOf("2026-11-30"),
            defaultTravelDate = "2026-11-30"
        )
        assertTrue(strategies.isNotEmpty())
        assertEquals("100% trasy bez przesiadek", strategies[0].title)
        assertEquals(0, strategies[0].transfersCount)
        assertTrue(strategies[0].steps[0].bookingUrl?.contains("swyj=5100065") == true)
        assertTrue(strategies[0].steps[0].bookingUrl?.contains("time=15:10") == true)
    }

    @Test
    fun seatHierarchyAndFiltersRespectNormalQuietBikeSpecialWheelchair() {
        // Compartment 3: seats 31 (BIKE), 32 (WHEELCHAIR), 33 (ELDERLY), 34 (QUIET - equivalent availability)
        // Ensures equivalence pruning keeps tier 0 quiet/normal seat 34 rather than pruning it behind 31/32/33.
        val availMap = FullTrainAvailabilityMap(
            trainNumber = "IC 6122",
            travelDate = "2026-11-29",
            fastPathUsed = true,
            totalRouteSegments = 1,
            segments = listOf(
                SegmentAvailabilityMap(
                    segmentIndex = 0,
                    fromStation = "Wrocław Główny",
                    toStation = "Warszawa Centralna",
                    departureTime = "17:27",
                    durationMin = 261,
                    carriages = mapOf("7" to listOf("31", "32", "33", "34")),
                    seatTags = mapOf(
                        "7_31" to listOf(GrmParser.TAG_BIKE),
                        "7_32" to listOf(GrmParser.TAG_WHEELCHAIR),
                        "7_33" to listOf(GrmParser.TAG_ELDERLY),
                        "7_34" to listOf(GrmParser.TAG_QUIET)
                    )
                )
            )
        )
        val matrix = SeatOptimizer.availabilityMapToMatrix(availMap)

        // With all allowed, quiet/normal seat 34 must beat bike 31, elderly 33, wheelchair 32
        val allAllowed = SeatFilterPrefs(
            allowBike = true,
            allowPregnant = true,
            allowChild = true,
            allowElderly = true,
            allowPrmAssist = true,
            allowWheelchair = true
        )
        val sAll = SeatOptimizer.solveTopStrategies(
            matrix.availabilityMatrix,
            matrix.seatsMeta,
            matrix.stationNames,
            matrix.segmentDurations,
            config = OptimizerConfig(seatFilters = allAllowed)
        )
        assertEquals("34", sAll[0].steps[0].seatNo)

        // When only bike + elderly + wheelchair exist (no normal), bike (31) must beat elderly (33) and wheelchair (32)
        val noNormalMap = availMap.copy(
            segments = listOf(
                availMap.segments[0].copy(carriages = mapOf("7" to listOf("31", "32", "33")))
            )
        )
        val noNormalMatrix = SeatOptimizer.availabilityMapToMatrix(noNormalMap)
        val sBike = SeatOptimizer.solveTopStrategies(
            noNormalMatrix.availabilityMatrix,
            noNormalMatrix.seatsMeta,
            noNormalMatrix.stationNames,
            noNormalMatrix.segmentDurations,
            config = OptimizerConfig(seatFilters = allAllowed)
        )
        assertEquals("31", sBike[0].steps[0].seatNo)
        assertEquals(listOf(GrmParser.TAG_BIKE), sBike[0].steps[0].seatTags)

        // When default prefs active and only seat 33 (elderly) & 32 (wheelchair) are free -> empty strategies
        val restrictedOnlyMap = availMap.copy(
            segments = listOf(
                availMap.segments[0].copy(carriages = mapOf("7" to listOf("32", "33")))
            )
        )
        val restrictedMatrix = SeatOptimizer.availabilityMapToMatrix(restrictedOnlyMap)
        val sNone = SeatOptimizer.solveTopStrategies(
            restrictedMatrix.availabilityMatrix,
            restrictedMatrix.seatsMeta,
            restrictedMatrix.stationNames,
            restrictedMatrix.segmentDurations,
            config = OptimizerConfig(seatFilters = SeatFilterPrefs())
        )
        assertTrue(sNone.isEmpty())

        // Enabling allowElderly picks seat 33 over disabled wheelchair seat 32
        val sElderly = SeatOptimizer.solveTopStrategies(
            restrictedMatrix.availabilityMatrix,
            restrictedMatrix.seatsMeta,
            restrictedMatrix.stationNames,
            restrictedMatrix.segmentDurations,
            config = OptimizerConfig(seatFilters = SeatFilterPrefs(allowElderly = true))
        )
        assertEquals("33", sElderly[0].steps[0].seatNo)
        assertEquals(listOf(GrmParser.TAG_ELDERLY), sElderly[0].steps[0].seatTags)
    }

    @Test
    fun shortRoutePartialAvailabilityNeverReturnsEmptyStrategies() {
        val stations = listOf("Poznań Główny", "Swarzędz", "Września", "Słupca", "Konin")
        val durations = listOf(9, 21, 12, 14)
        val avail = mapOf(
            "12_13" to listOf(1, 0, 0, 0),
            "14_32" to listOf(0, 1, 1, 0)
        )
        val meta = mapOf(
            "12_13" to SeatMeta("12_13", 12, "13", 1),
            "14_32" to SeatMeta("14_32", 14, "32", 3)
        )
        val strategies = SeatOptimizer.solveTopStrategies(avail, meta, stations, durations)
        assertTrue(strategies.isNotEmpty())
        assertTrue(strategies.all { st -> st.steps.any { !it.isStanding } })
        val best = strategies[0]
        assertTrue(best.steps.any { it.seatUid == "14_32" })
        assertEquals(23, best.totalStandingMin)
    }

    @Test
    fun standingRouteDiversityPicksDistinctCarriages() {
        val stations = listOf("Poznań Główny", "Swarzędz", "Września", "Słupca", "Konin")
        val durations = listOf(9, 21, 12, 14)
        val avail = mapOf(
            "12_11" to listOf(1, 0, 0, 0),
            "14_32" to listOf(0, 1, 1, 0),
            "22_93" to listOf(1, 0, 0, 0)
        )
        val meta = mapOf(
            "12_11" to SeatMeta("12_11", 12, "11", 1),
            "14_32" to SeatMeta("14_32", 14, "32", 3),
            "22_93" to SeatMeta("22_93", 22, "93", 9)
        )
        val strategies = SeatOptimizer.solveTopStrategies(avail, meta, stations, durations, topK = 3)
        assertEquals(3, strategies.size)
        assertEquals(listOf(14, 12, 22), strategies.map { it.carriagesUsed[0] })
    }

    @Test
    fun minimalTransfersDoesNotAddMoreTransfersThanBalancedOnStandingRoute() {
        val stations = listOf("A", "B", "C", "D", "E", "F")
        val durations = listOf(35, 30, 40, 45, 50)
        val avail = mapOf(
            "10_11" to listOf(0, 1, 1, 0, 0),
            "10_12" to listOf(0, 0, 0, 1, 1),
            "11_21" to listOf(0, 0, 1, 1, 1)
        )
        val meta = mapOf(
            "10_11" to SeatMeta("10_11", 10, "11", 1),
            "10_12" to SeatMeta("10_12", 10, "12", 2),
            "11_21" to SeatMeta("11_21", 11, "21", 2)
        )
        val bal = SeatOptimizer.solveTopStrategies(
            avail, meta, stations, durations,
            config = OptimizerConfig(profile = OptimizationProfile.BALANCED)
        )
        val minTr = SeatOptimizer.solveTopStrategies(
            avail, meta, stations, durations,
            config = OptimizerConfig(profile = OptimizationProfile.MINIMAL_TRANSFERS)
        )
        assertTrue(bal.isNotEmpty() && minTr.isNotEmpty())
        assertTrue(minTr[0].transfersCount <= bal[0].transfersCount)
    }

    @Test
    fun standingStepIncludesBookingUrl() {
        val stations = listOf("Poznań Główny", "Swarzędz", "Słupca", "Konin")
        val durations = listOf(9, 33, 14)
        val avail = mapOf("14_32" to listOf(0, 1, 0))
        val meta = mapOf("14_32" to SeatMeta("14_32", 14, "32", 3))
        val strategies = SeatOptimizer.solveTopStrategies(
            availabilityMatrix = avail,
            seatsMeta = meta,
            stationNames = stations,
            segmentDurations = durations,
            stationEvas = mapOf(
                "Poznań Główny" to "5100081",
                "Swarzędz" to "5103667",
                "Słupca" to "5100359",
                "Konin" to "5100026"
            ),
            departureTimes = listOf("17:44", "17:53", "18:26"),
            segmentDates = listOf("2026-11-27", "2026-11-27", "2026-11-27"),
            defaultTravelDate = "2026-11-27"
        )
        assertTrue(strategies.isNotEmpty())
        val firstStanding = strategies[0].steps.first { it.isStanding }
        assertTrue(firstStanding.bookingUrl?.contains("swyj=5100081") == true)
        assertTrue(firstStanding.bookingUrl?.contains("sprzy=5103667") == true)
    }

    @Test
    fun bikeSuggestionTriggersOnlyWhenBikeDisabledAndStrictlyImprovesJourney() {
        val mapWithBike = FullTrainAvailabilityMap(
            trainNumber = "IC 6120",
            travelDate = "2026-11-27",
            segments = listOf(
                SegmentAvailabilityMap(
                    segmentIndex = 0,
                    fromStation = "Wrocław Główny",
                    toStation = "Oleśnica",
                    departureTime = "19:30",
                    durationMin = 25,
                    carriages = mapOf("7" to listOf("12")),
                    seatTags = mapOf("7_12" to listOf(GrmParser.TAG_BIKE))
                ),
                SegmentAvailabilityMap(
                    segmentIndex = 1,
                    fromStation = "Oleśnica",
                    toStation = "Warszawa Centralna",
                    departureTime = "19:55",
                    durationMin = 210,
                    carriages = mapOf("5" to listOf("44"), "7" to listOf("12")),
                    seatTags = mapOf("7_12" to listOf(GrmParser.TAG_BIKE))
                )
            )
        )
        val matrix = SeatOptimizer.availabilityMapToMatrix(mapWithBike)
        val noBikePrefs = SeatFilterPrefs(allowBike = false)
        val currentNoBike = SeatOptimizer.solveTopStrategies(
            matrix.availabilityMatrix,
            matrix.seatsMeta,
            matrix.stationNames,
            matrix.segmentDurations,
            config = OptimizerConfig(seatFilters = noBikePrefs)
        )
        assertEquals(25, currentNoBike[0].totalStandingMin)

        // When allowBike = false, suggests 100% seated without transfers
        val hint = SeatOptimizer.computeBikeSuggestion(
            mapWithBike,
            OptimizationProfile.BALANCED,
            noBikePrefs,
            currentNoBike
        )
        assertNotNull(hint)
        assertTrue(hint!!.contains("100%"))

        // When allowBike = true, never suggests
        assertNull(
            SeatOptimizer.computeBikeSuggestion(
                mapWithBike,
                OptimizationProfile.BALANCED,
                SeatFilterPrefs(allowBike = true),
                currentNoBike
            )
        )

        // When only ELDERLY / WHEELCHAIR exist (no BIKE), never suggests them
        val mapElderlyOnly = mapWithBike.copy(
            segments = mapWithBike.segments.map { seg ->
                seg.copy(seatTags = mapOf("7_12" to listOf(GrmParser.TAG_ELDERLY)))
            }
        )
        assertNull(
            SeatOptimizer.computeBikeSuggestion(
                mapElderlyOnly,
                OptimizationProfile.BALANCED,
                noBikePrefs,
                currentNoBike
            )
        )
    }

    @Test
    fun standingStepInfersSpecialOnlyWhenFilteredOutSpecialSeatsExist() {
        val map = FullTrainAvailabilityMap(
            trainNumber = "IC 1644",
            travelDate = "2026-11-27",
            segments = listOf(
                SegmentAvailabilityMap(
                    segmentIndex = 0,
                    fromStation = "Koluszki",
                    toStation = "Częstochowa Stradom",
                    departureTime = "16:15",
                    durationMin = 70,
                    carriages = mapOf("5" to listOf("44"))
                ),
                SegmentAvailabilityMap(
                    segmentIndex = 1,
                    fromStation = "Częstochowa Stradom",
                    toStation = "Opole Główne",
                    departureTime = "17:25",
                    durationMin = 55,
                    carriages = mapOf("7" to listOf("15")),
                    seatTags = mapOf("7_15" to listOf(GrmParser.TAG_ELDERLY))
                )
            )
        )
        val matrix = SeatOptimizer.availabilityMapToMatrix(map)

        // Default prefs exclude ELDERLY -> second segment becomes standing with SPECIAL_ONLY
        val resDefault = SeatOptimizer.solveTopStrategies(
            matrix.availabilityMatrix,
            matrix.seatsMeta,
            matrix.stationNames,
            matrix.segmentDurations,
            config = OptimizerConfig(seatFilters = SeatFilterPrefs())
        )
        assertEquals(2, resDefault[0].steps.size)
        assertTrue(resDefault[0].steps[1].isStanding)
        assertEquals("SPECIAL_ONLY", resDefault[0].steps[1].standingStatus)

        // Enabling allowElderly turns it into a seated step
        val resElderly = SeatOptimizer.solveTopStrategies(
            matrix.availabilityMatrix,
            matrix.seatsMeta,
            matrix.stationNames,
            matrix.segmentDurations,
            config = OptimizerConfig(seatFilters = SeatFilterPrefs(allowElderly = true))
        )
        assertEquals(2, resElderly[0].steps.size)
        assertTrue(!resElderly[0].steps[1].isStanding)
        assertEquals("15", resElderly[0].steps[1].seatNo)
    }

    @Test
    fun opoleLubliniecKoluszkiPrefersAdjacentSameCarriageSeatAcrossAllProfiles() {
        val stations = listOf("Opole Główne", "Lubliniec", "Koluszki")
        val durations = listOf(45, 95)
        val avail = mapOf(
            "11_89" to listOf(1, 0),
            "11_81" to listOf(0, 1),
            "11_85" to listOf(0, 1),
            "10_65" to listOf(0, 1)
        )
        val meta = mapOf(
            "11_89" to SeatMeta("11_89", 11, "89", 8),
            "11_81" to SeatMeta("11_81", 11, "81", 8),
            "11_85" to SeatMeta("11_85", 11, "85", 8),
            "10_65" to SeatMeta("10_65", 10, "65", 6)
        )
        for (profile in listOf(
            OptimizationProfile.BALANCED,
            OptimizationProfile.MINIMAL_WALKING,
            OptimizationProfile.MINIMAL_TRANSFERS
        )) {
            val strategies = SeatOptimizer.solveTopStrategies(
                availabilityMatrix = avail,
                seatsMeta = meta,
                stationNames = stations,
                segmentDurations = durations,
                config = OptimizerConfig(profile = profile),
                topK = 1
            )
            assertTrue("Expected strategy for $profile", strategies.isNotEmpty())
            val best = strategies.first()
            assertEquals("Profile $profile should use 2 seated steps", 2, best.steps.size)
            assertEquals("Profile $profile step 0", "11_89", best.steps[0].seatUid)
            assertEquals("Profile $profile step 1 should pick 11_85", "11_85", best.steps[1].seatUid)
        }

        val pairedLayout = mapOf(
            "11" to WagonLayout(
                carriageNo = 11,
                source = "grm_svg",
                layoutType = "open",
                corridor = WagonCorridorInfo("middle"),
                seats = listOf(
                    WagonSeatLayout("81", 40.0, 20.0, 8, neighbors = listOf("82")),
                    WagonSeatLayout("82", 40.0, 56.0, 8, neighbors = listOf("81")),
                    WagonSeatLayout("85", 84.0, 56.0, 8, neighbors = listOf("89")),
                    WagonSeatLayout("89", 84.0, 20.0, 8, neighbors = listOf("85"))
                )
            )
        )
        val maxPriv = SeatOptimizer.solveTopStrategies(
            availabilityMatrix = avail,
            seatsMeta = meta,
            stationNames = stations,
            segmentDurations = durations,
            config = OptimizerConfig(profile = OptimizationProfile.MAX_PRIVACY),
            wagonLayouts = pairedLayout,
            topK = 1
        )
        assertTrue(maxPriv.isNotEmpty())
        assertEquals("11_89", maxPriv.first().steps[0].seatUid)
        assertEquals("11_85", maxPriv.first().steps[1].seatUid)
    }

    @Test
    fun opoleLubliniecKoluszkiWithPruningPressureKeepsHandoffBoundarySeat() {
        val stations = listOf("Opole Główne", "Lubliniec", "Koluszki")
        val durations = listOf(45, 95)
        val avail = mapOf(
            "11_81" to listOf(0, 1),
            "11_82" to listOf(0, 1),
            "11_83" to listOf(0, 1),
            "11_85" to listOf(0, 1),
            "11_89" to listOf(1, 0)
        )
        val meta = avail.keys.associateWith { uid ->
            val no = uid.substringAfter("_")
            SeatMeta(uid, 11, no, 8)
        }
        val layout11 = WagonLayout(
            carriageNo = 11,
            source = "grm_svg",
            layoutType = "compartment",
            corridor = WagonCorridorInfo("bottom"),
            seats = listOf(
                WagonSeatLayout("81", 10.0, 10.0, 8, neighbors = listOf("82")),
                WagonSeatLayout("82", 10.0, 40.0, 8, neighbors = listOf("81")),
                WagonSeatLayout("83", 40.0, 10.0, 8, neighbors = listOf("85")),
                WagonSeatLayout("85", 40.0, 40.0, 8, neighbors = listOf("89")),
                WagonSeatLayout("89", 40.0, 70.0, 8, neighbors = listOf("85"))
            )
        )
        val strategies = SeatOptimizer.solveTopStrategies(
            availabilityMatrix = avail,
            seatsMeta = meta,
            stationNames = stations,
            segmentDurations = durations,
            config = OptimizerConfig(profile = OptimizationProfile.BALANCED),
            topK = 1,
            wagonLayouts = mapOf("11" to layout11)
        )
        assertTrue(strategies.isNotEmpty())
        assertEquals("11_89", strategies.first().steps[0].seatUid)
        assertEquals("11_85", strategies.first().steps[1].seatUid)
    }

    @Test
    fun carriageOrderPhysicalAdjacencyPreferred() {
        val stations = listOf("A", "B", "C")
        val durations = listOf(40, 80)
        val avail = mapOf(
            "11_21" to listOf(1, 0),
            "14_21" to listOf(0, 1),
            "10_21" to listOf(0, 1)
        )
        val meta = mapOf(
            "11_21" to SeatMeta("11_21", 11, "21", 2),
            "14_21" to SeatMeta("14_21", 14, "21", 2),
            "10_21" to SeatMeta("10_21", 10, "21", 2)
        )

        // Composition [14, 11, 10]: both 14 and 10 are distance 1 from 11;
        // Composition [14, 10, 11]: 10 is distance 1 from 11 while 14 is distance 2 -> prefers 10.
        // Composition [11, 14, 10]: 14 is distance 1 from 11 while 10 is distance 2 -> prefers 14!
        val order14Adjacent = SeatOptimizer.solveTopStrategies(
            availabilityMatrix = avail,
            seatsMeta = meta,
            stationNames = stations,
            segmentDurations = durations,
            topK = 1,
            carriageOrder = listOf(11, 14, 10)
        )
        assertTrue(order14Adjacent.isNotEmpty())
        assertEquals("14_21", order14Adjacent.first().steps[1].seatUid)

        val order10Adjacent = SeatOptimizer.solveTopStrategies(
            availabilityMatrix = avail,
            seatsMeta = meta,
            stationNames = stations,
            segmentDurations = durations,
            topK = 1,
            carriageOrder = listOf(14, 10, 11)
        )
        assertTrue(order10Adjacent.isNotEmpty())
        assertEquals("10_21", order10Adjacent.first().steps[1].seatUid)
    }

    @Test
    fun maxPrivacyDoesNotJumpCarriageOnPartialLegWhenSameCarriageSeatAvailable() {
        val stations = listOf("Opole Główne", "Lubliniec", "Koluszki")
        val durations = listOf(50, 50)
        val avail = mapOf(
            "11_89" to listOf(1, 0),
            "11_85" to listOf(0, 1),
            "10_61" to listOf(0, 1),
            "10_62" to listOf(0, 1),
            "10_63" to listOf(0, 1),
            "10_64" to listOf(0, 1),
            "10_65" to listOf(0, 1),
            "10_66" to listOf(0, 1)
        )
        val meta = avail.keys.associateWith { uid ->
            val parts = uid.split("_")
            SeatMeta(uid, parts[0].toInt(), parts[1], parts[1].toInt() / 10)
        }
        val strategies = SeatOptimizer.solveTopStrategies(
            availabilityMatrix = avail,
            seatsMeta = meta,
            stationNames = stations,
            segmentDurations = durations,
            config = OptimizerConfig(profile = OptimizationProfile.MAX_PRIVACY),
            topK = 1
        )
        assertTrue(strategies.isNotEmpty())
        val best = strategies.first()
        assertEquals("11_89", best.steps[0].seatUid)
        assertEquals("11_85", best.steps[1].seatUid)
    }

    @Test
    fun minimalTransfersNeverForcesStandingWhenAllLegsSeatedInSameCarriage() {
        val stations = listOf("A", "B", "C", "D")
        val avail = mapOf(
            "11_89" to listOf(1, 0, 0),
            "11_85" to listOf(0, 1, 0),
            "11_91" to listOf(0, 0, 1)
        )
        val meta = mapOf(
            "11_89" to SeatMeta("11_89", 11, "89", 8),
            "11_85" to SeatMeta("11_85", 11, "85", 8),
            "11_91" to SeatMeta("11_91", 11, "91", 9)
        )

        for (durations in listOf(listOf(60, 60, 60), listOf(40, 40, 40), listOf(10, 10, 10))) {
            val strategies = SeatOptimizer.solveTopStrategies(
                availabilityMatrix = avail,
                seatsMeta = meta,
                stationNames = stations,
                segmentDurations = durations,
                config = OptimizerConfig(profile = OptimizationProfile.MINIMAL_TRANSFERS),
                topK = 1
            )
            assertTrue("Expected strategy for durations=$durations", strategies.isNotEmpty())
            val best = strategies.first()
            assertEquals("Expected 0 standing min for durations=$durations", 0, best.totalStandingMin)
            assertEquals(listOf("11_89", "11_85", "11_91"), best.steps.map { it.seatUid })
        }
    }

    @Test
    fun sharedGoldenOptimizerCasesMatchBackend() {
        val candidates = listOf(
            java.io.File("../shared/golden_optimizer_cases.json"),
            java.io.File("../../shared/golden_optimizer_cases.json"),
            java.io.File("shared/golden_optimizer_cases.json")
        )
        val fixtureFile = candidates.firstOrNull { it.exists() }
            ?: error("Could not locate shared/golden_optimizer_cases.json from ${java.io.File(".").absolutePath}")
        val root = org.json.JSONObject(fixtureFile.readText(Charsets.UTF_8))
        val cases = root.getJSONArray("cases")
        assertTrue(cases.length() >= 4)

        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val name = c.getString("name")
            val stationsArr = c.getJSONArray("station_names")
            val stations = (0 until stationsArr.length()).map { stationsArr.getString(it) }
            val durArr = c.getJSONArray("segment_durations")
            val durations = (0 until durArr.length()).map { durArr.getInt(it) }
            val profile = OptimizationProfile.valueOf(c.getString("profile"))

            val availObj = c.getJSONObject("availability_matrix")
            val avail = LinkedHashMap<String, List<Int>>()
            val meta = LinkedHashMap<String, SeatMeta>()
            val keys = availObj.keys()
            while (keys.hasNext()) {
                val uid = keys.next()
                val arr = availObj.getJSONArray(uid)
                avail[uid] = (0 until arr.length()).map { arr.getInt(it) }
                val parts = uid.split("_")
                val cNo = parts[0].toInt()
                val sNo = parts[1]
                val comp = if (sNo.toInt() >= 10) sNo.toInt() / 10 else 1
                meta[uid] = SeatMeta(uid, cNo, sNo, comp)
            }

            val orderArr = c.optJSONArray("carriage_order")
            val carriageOrder = if (orderArr != null) {
                (0 until orderArr.length()).map { orderArr.getInt(it) }
            } else {
                emptyList()
            }

            val strategies = SeatOptimizer.solveTopStrategies(
                availabilityMatrix = avail,
                seatsMeta = meta,
                stationNames = stations,
                segmentDurations = durations,
                config = OptimizerConfig(profile = profile),
                carriageOrder = carriageOrder,
                topK = 1
            )
            assertTrue("Golden case $name returned no strategies", strategies.isNotEmpty())
            val best = strategies.first()
            val expectedArr = c.getJSONArray("expected_seat_uids")
            val expectedUids = (0 until expectedArr.length()).map { expectedArr.getString(it) }
            assertEquals("Golden case $name seat_uids", expectedUids, best.steps.map { it.seatUid })
            assertEquals("Golden case $name transfers", c.getInt("expected_transfers"), best.transfersCount)
            assertEquals("Golden case $name standing", c.getInt("expected_standing_min"), best.totalStandingMin)
        }
    }

    @Test
    fun offlineExclusionsEnforcedInSoloAndGroupModes() {
        val avail = mapOf(
            "8_55" to listOf(1, 1),
            "8_53" to listOf(1, 1),
            "5_21" to listOf(1, 1),
            "5_23" to listOf(1, 1)
        )
        val meta = avail.keys.associateWith { uid ->
            val parts = uid.split("_")
            SeatMeta(uid, parts[0].toInt(), parts[1], parts[1].toInt() / 10)
        }
        val stations = listOf("Koluszki", "Częstochowa", "Opole")
        val durations = listOf(60, 50)

        // Solo: exclude carriage 8 -> must pick carriage 5 and never list wagon 8 seats as alternatives
        val soloNoCar8 = SeatOptimizer.solveTopStrategies(
            availabilityMatrix = avail,
            seatsMeta = meta,
            stationNames = stations,
            segmentDurations = durations,
            config = OptimizerConfig(excludedCarriages = setOf(8)),
            departureTimes = listOf("14:20", "15:20"),
            arrivalTimes = listOf("15:20", "16:10")
        )
        assertTrue(soloNoCar8.isNotEmpty())
        assertTrue(soloNoCar8.all { strat -> strat.steps.none { it.carriageNo == 8 } })
        assertEquals("14:20", soloNoCar8.first().steps.first().departureTime)
        assertEquals("16:10", soloNoCar8.first().steps.first().arrivalTime)

        // Solo: exclude specific seat 5_21 + carriage 8 -> must pick 5_23
        val soloOnly523 = SeatOptimizer.solveTopStrategies(
            availabilityMatrix = avail,
            seatsMeta = meta,
            stationNames = stations,
            segmentDurations = durations,
            config = OptimizerConfig(excludedCarriages = setOf(8), excludedSeats = setOf("5_21"))
        )
        assertEquals(1, soloOnly523.size)
        assertEquals("5_23", soloOnly523.first().steps.first().seatUid)

        // Group TOGETHER: exclude carriage 8 -> must seat both passengers in carriage 5
        val groupTogether = SeatOptimizer.solveGroupStrategies(
            availabilityMatrix = avail,
            seatsMeta = meta,
            stationNames = stations,
            segmentDurations = durations,
            config = OptimizerConfig(excludedCarriages = setOf(8)),
            passengerCount = 2,
            groupMode = pl.siadaicie.app.optimizer.GroupMode.TOGETHER
        )
        assertTrue(groupTogether.isNotEmpty())
        assertTrue(groupTogether.first().steps.all { it.carriageNo == 5 })
        assertEquals(setOf("5_21", "5_23"), groupTogether.first().steps.first().groupSeatUids.toSet())

        // Group SPLIT_ALLOWED: exclude carriage 8 and seat 5_21 -> only 5_23 left, never allocates wagon 8 or 5_21
        val groupSplit = SeatOptimizer.solveGroupStrategies(
            availabilityMatrix = avail,
            seatsMeta = meta,
            stationNames = stations,
            segmentDurations = durations,
            config = OptimizerConfig(excludedCarriages = setOf(8), excludedSeats = setOf("5_21")),
            passengerCount = 2,
            groupMode = pl.siadaicie.app.optimizer.GroupMode.SPLIT_ALLOWED
        )
        assertTrue(groupSplit.isNotEmpty())
        val seatedUids = groupSplit.first().steps.filter { !it.isStanding }.map { it.seatUid }
        assertEquals(listOf("5_23"), seatedUids)
    }

    @Test
    fun computeBikeSuggestionRespectsPassengerCountAndGroupMode() {
        // Only ONE bike seat covers segment 0 -> helps solo (1 pax), does NOT help 2 pax TOGETHER!
        val mapOneBike = FullTrainAvailabilityMap(
            trainNumber = "IC 6120",
            travelDate = "2026-12-27",
            segments = listOf(
                SegmentAvailabilityMap(
                    segmentIndex = 0,
                    fromStation = "Wrocław Główny",
                    toStation = "Opole Główne",
                    departureTime = "10:00",
                    durationMin = 50,
                    carriages = mapOf("7" to listOf("12")),
                    seatTags = mapOf("7_12" to listOf(GrmParser.TAG_BIKE))
                ),
                SegmentAvailabilityMap(
                    segmentIndex = 1,
                    fromStation = "Opole Główne",
                    toStation = "Warszawa Centralna",
                    departureTime = "10:50",
                    durationMin = 150,
                    carriages = mapOf("5" to listOf("41", "43"), "7" to listOf("12")),
                    seatTags = mapOf("7_12" to listOf(GrmParser.TAG_BIKE))
                )
            )
        )
        val matrix = SeatOptimizer.availabilityMapToMatrix(mapOneBike)
        val curTwoTogether = SeatOptimizer.solveGroupStrategies(
            matrix.availabilityMatrix,
            matrix.seatsMeta,
            matrix.stationNames,
            matrix.segmentDurations,
            config = OptimizerConfig(seatFilters = SeatFilterPrefs(allowBike = false)),
            passengerCount = 2,
            groupMode = pl.siadaicie.app.optimizer.GroupMode.TOGETHER
        )
        // 1 bike seat cannot seat 2 people TOGETHER on segment 0 -> must NOT falsely suggest bike!
        assertNull(
            SeatOptimizer.computeBikeSuggestion(
                map = mapOneBike,
                profile = OptimizationProfile.BALANCED,
                seatFilters = SeatFilterPrefs(allowBike = false),
                currentStrategies = curTwoTogether,
                passengerCount = 2,
                groupMode = pl.siadaicie.app.optimizer.GroupMode.TOGETHER
            )
        )

        // Now with TWO bike seats covering both segments -> SHOULD suggest bike for 2 pax TOGETHER!
        val mapTwoBikes = mapOneBike.copy(
            segments = mapOneBike.segments.map { seg ->
                seg.copy(
                    carriages = seg.carriages + ("7" to listOf("12", "14")),
                    seatTags = seg.seatTags + ("7_12" to listOf(GrmParser.TAG_BIKE)) + ("7_14" to listOf(GrmParser.TAG_BIKE))
                )
            }
        )
        val hintTwo = SeatOptimizer.computeBikeSuggestion(
            map = mapTwoBikes,
            profile = OptimizationProfile.BALANCED,
            seatFilters = SeatFilterPrefs(allowBike = false),
            currentStrategies = curTwoTogether,
            passengerCount = 2,
            groupMode = pl.siadaicie.app.optimizer.GroupMode.TOGETHER
        )
        assertNotNull(hintTwo)
        assertTrue(hintTwo!!.contains("100%"))
    }

    @Test
    fun factoredDagDpMatchesBruteForceAndSolvesHighAvailability14SegTrainFast() {
        // 1. Exact equivalence vs naive brute-force DP across randomized scenarios & all 4 profiles
        fun bruteForceDp(
            blocks: List<pl.siadaicie.app.optimizer.AvailabilityBlock>,
            durations: List<Int>,
            config: OptimizerConfig,
            requireAtLeastOneSeat: Boolean,
            privacyCtx: Map<String, SeatOptimizer.PrivacyEntry>,
            wagonLayouts: Map<String, WagonLayout>,
            carriageOrder: List<Int>
        ): Double? {
            val n = durations.size
            val tot = durations.sum()
            val (_, tm) = SeatOptimizer.getProfileMultipliers(config.profile)
            if (config.profile == OptimizationProfile.MINIMAL_TRANSFERS && !requireAtLeastOneSeat) {
                val seated = blocks.filter { !it.isStanding }
                if (seated.isNotEmpty()) {
                    val r = bruteForceDp(seated, durations, config, true, privacyCtx, wagonLayouts, carriageOrder)
                    if (r != null) return r
                }
            }
            val byS = Array(n) { ArrayList<pl.siadaicie.app.optimizer.AvailabilityBlock>() }
            for (b in blocks) if (b.startSeg in 0 until n) byS[b.startSeg].add(b)
            val dp = HashMap<String, Double>()
            val dps = HashMap<String, Double>()
            for (s in (n - 1) downTo 0) {
                for (b in byS[s]) {
                    val sc = SeatOptimizer.scoreSingleBlock(b, tot, n, config, durations, privacyCtx)
                    if (b.endSeg == n) {
                        dp[b.blockId] = sc
                        if (!b.isStanding) dps[b.blockId] = sc
                        continue
                    }
                    var bv = Double.NEGATIVE_INFINITY
                    var bsv = Double.NEGATIVE_INFINITY
                    for (nb in byS[b.endSeg]) {
                        if (!b.isStanding && b.seat.seatUid == nb.seat.seatUid) continue
                        var pen = SeatOptimizer.calculateTransferPenalty(
                            b.seat, nb.seat, nb.isStanding, config, wagonLayouts, carriageOrder
                        )
                        if (requireAtLeastOneSeat && (b.isStanding != nb.isStanding)) {
                            pen = config.pBaseTransfer * tm * 0.35 + 100.0
                        }
                        val nd = dp[nb.blockId]
                        if (nd != null) {
                            val v = sc - pen + nd
                            if (v > bv) bv = v
                        }
                        val sNd = if (!b.isStanding) dp[nb.blockId] else dps[nb.blockId]
                        if (sNd != null) {
                            val sv = sc - pen + sNd
                            if (sv > bsv) bsv = sv
                        }
                    }
                    if (bv.isFinite()) dp[b.blockId] = bv
                    if (bsv.isFinite()) dps[b.blockId] = bsv
                }
            }
            val tbl = if (requireAtLeastOneSeat) dps else dp
            var best = Double.NEGATIVE_INFINITY
            for (b in byS[0]) {
                val v = tbl[b.blockId] ?: continue
                if (v > best) best = v
            }
            return if (best.isFinite()) best else null
        }

        val rng = java.util.Random(12345L)
        for (trial in 0 until 16) {
            val n = 3 + rng.nextInt(4)
            val durs = List(n) { 10 + rng.nextInt(35) }
            val avail = LinkedHashMap<String, List<Int>>()
            val meta = LinkedHashMap<String, SeatMeta>()
            val layouts = LinkedHashMap<String, WagonLayout>()
            val useLayout = trial % 2 == 0
            for (c in 11..14) {
                val seatLayouts = ArrayList<WagonSeatLayout>()
                for (comp in 1..3) {
                    for (slot in 1..4) {
                        val sno = (comp * 10 + slot).toString()
                        val uid = "${c}_$sno"
                        val vec = List(n) { if (rng.nextDouble() < 0.48) 1 else 0 }
                        if (vec.any { it == 1 }) {
                            avail[uid] = vec
                            meta[uid] = SeatMeta(uid, c, sno, comp)
                        }
                        if (useLayout && !(trial % 4 == 0 && slot == 4)) {
                            val nbr = (comp * 10 + if (slot % 2 == 1) slot + 1 else slot - 1).toString()
                            seatLayouts.add(
                                WagonSeatLayout(
                                    seatNo = sno,
                                    x = comp * 40.0 + (slot % 2) * 15.0,
                                    y = (slot / 2) * 20.0,
                                    compartment = comp,
                                    neighbors = listOf(nbr)
                                )
                            )
                        }
                    }
                }
                if (useLayout) {
                    layouts[c.toString()] = WagonLayout(c, "grm_svg", "compartment", WagonCorridorInfo(), seatLayouts)
                }
            }
            val blocks = SeatOptimizer.generateCandidateBlocks(avail, meta, durs)
            val co = if (trial % 2 == 0) listOf(14, 12, 11, 13) else emptyList()
            for (prof in OptimizationProfile.entries) {
                for (reqSeat in listOf(false, true)) {
                    val cfg = OptimizerConfig(
                        profile = prof,
                        warsCarriageNo = if (trial % 3 == 0) 12 else null,
                        disconnectedCarriages = if (trial % 4 == 0) listOf(12 to 13) else emptyList()
                    )
                    val ref = bruteForceDp(blocks, durs, cfg, reqSeat, emptyMap(), layouts, co)
                    val got = SeatOptimizer.findOptimalPath(
                        blocks = blocks,
                        segmentDurations = durs,
                        config = cfg,
                        requireAtLeastOneSeat = reqSeat,
                        wagonLayouts = layouts,
                        carriageOrder = co
                    )?.first
                    assertEquals("Nullness mismatch trial=$trial prof=$prof req=$reqSeat", ref == null, got == null)
                    if (ref != null && got != null) {
                        assertEquals("Score mismatch trial=$trial prof=$prof req=$reqSeat", ref, got, 1e-6)
                    }
                }
            }
        }

        // 2. High-availability 14-segment / 6-carriage / 360-seat train performance regression guard
        val numSegs = 14
        val stations = List(numSegs + 1) { "Stacja_$it" }
        val durations = listOf(18, 22, 15, 25, 20, 17, 24, 19, 16, 21, 14, 18, 12, 15)
        val avail = LinkedHashMap<String, List<Int>>()
        val meta = LinkedHashMap<String, SeatMeta>()
        val layouts = LinkedHashMap<String, WagonLayout>()
        for (c in 11..16) {
            val seatLayouts = ArrayList<WagonSeatLayout>()
            for (comp in 1..10) {
                for (slot in 1..6) {
                    val sno = (comp * 10 + slot).toString()
                    val uid = "${c}_$sno"
                    val vec = when (slot) {
                        1, 2 -> List(numSegs) { 1 }
                        3 -> List(numSegs) { s -> if (s != comp % numSegs) 1 else 0 }
                        4 -> List(numSegs) { s -> if (s < 8) 1 else 0 }
                        5 -> List(numSegs) { s -> if (s >= 5) 1 else 0 }
                        else -> List(numSegs) { s -> if ((s + comp) % 3 != 0) 1 else 0 }
                    }
                    avail[uid] = vec
                    meta[uid] = SeatMeta(uid, c, sno, comp)
                    val nbr = (comp * 10 + if (slot % 2 == 1) slot + 1 else slot - 1).toString()
                    seatLayouts.add(
                        WagonSeatLayout(
                            seatNo = sno,
                            x = comp * 40.0 + (slot % 2) * 15.0,
                            y = (slot / 2) * 20.0,
                            compartment = comp,
                            neighbors = listOf(nbr)
                        )
                    )
                }
            }
            layouts[c.toString()] = WagonLayout(c, "grm_svg", "compartment", WagonCorridorInfo(), seatLayouts)
        }
        val order = listOf(11, 12, 13, 14, 15, 16)
        val t0 = System.nanoTime()
        for (prof in OptimizationProfile.entries) {
            val res = SeatOptimizer.solveTopStrategies(
                avail, meta, stations, durations,
                config = OptimizerConfig(profile = prof),
                topK = 3, wagonLayouts = layouts, carriageOrder = order
            )
            assertEquals(3, res.size)
        }
        val splitRes = SeatOptimizer.solveGroupStrategies(
            avail, meta, stations, durations,
            config = OptimizerConfig(), topK = 3, wagonLayouts = layouts, carriageOrder = order,
            passengerCount = 2, groupMode = pl.siadaicie.app.optimizer.GroupMode.SPLIT_ALLOWED
        )
        assertEquals(3, splitRes.size)
        val togetherRes = SeatOptimizer.solveGroupStrategies(
            avail, meta, stations, durations,
            config = OptimizerConfig(), topK = 3, wagonLayouts = layouts, carriageOrder = order,
            passengerCount = 2, groupMode = pl.siadaicie.app.optimizer.GroupMode.TOGETHER
        )
        assertEquals(3, togetherRes.size)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue(
            "Expected all 6 high-availability 14-seg optimizer runs under 4000ms, took ${elapsedMs}ms",
            elapsedMs < 4_000L
        )
    }

    @Test
    fun multiCarriageTogetherGroupStepFormatsCleanLabelsWithoutDoubleWagonPrefix() {
        // Segment 0: only 1 seat in W11 (55) and 1 seat in W12 (64) -> forces multi-carriage group step "W11 m.55, W12 m.64"
        // Segment 1: 2 seats in W11 (55, 93) -> transitions to same-carriage step in W11
        val stations = listOf("Wrocław Główny", "Lubliniec", "Warszawa Centralna")
        val durations = listOf(90, 150)
        val avail = mapOf(
            "11_55" to listOf(1, 1),
            "12_64" to listOf(1, 0),
            "11_93" to listOf(0, 1)
        )
        val meta = mapOf(
            "11_55" to SeatMeta("11_55", 11, "55", 5),
            "12_64" to SeatMeta("12_64", 12, "64", 6),
            "11_93" to SeatMeta("11_93", 11, "93", 9)
        )
        val res = SeatOptimizer.solveGroupStrategies(
            avail, meta, stations, durations,
            passengerCount = 2,
            groupMode = pl.siadaicie.app.optimizer.GroupMode.TOGETHER
        )
        assertTrue(res.isNotEmpty())
        val strat = res.first()
        assertEquals(2, strat.steps.size)
        assertEquals("W11 m.55, W12 m.64", strat.steps[0].seatNo)
        // Tickets and instructions must NOT double-prefix "(Wagon 11, m. W11 m.55, W12 m.64)"
        assertTrue(strat.ticketsToBuy.none { it.contains("Wagon 11, m. W11") })
        assertTrue(strat.purchaseInstructions.none { it.contains("Wagon 11, miejsca W11") })
        // Step 1 transfer instruction must NOT claim both passengers were already in Wagon 11
        val instr1 = strat.steps[1].transferInstruction.orEmpty()
        assertTrue("Expected transfer instruction on step 1", instr1.isNotBlank())
        assertTrue(
            "Must not claim both passengers were already in Wagon 11: $instr1",
            !instr1.contains("w wagonie 11")
        )
    }

    @Test
    fun factoredDagDpExactMatchOnSingleDigitEightSeatOpenSaloonAndLargeFallbackCompartments() {
        fun bruteForceScore(
            blocks: List<pl.siadaicie.app.optimizer.AvailabilityBlock>,
            durations: List<Int>,
            config: OptimizerConfig,
            requireAtLeastOneSeat: Boolean = false,
            wagonLayouts: Map<String, WagonLayout> = emptyMap(),
            carriageOrder: List<Int> = emptyList()
        ): Double? {
            val n = durations.size
            val tot = durations.sum()
            val (_, tm) = SeatOptimizer.getProfileMultipliers(config.profile)
            if (config.profile == OptimizationProfile.MINIMAL_TRANSFERS && !requireAtLeastOneSeat) {
                val seated = blocks.filter { !it.isStanding }
                if (seated.isNotEmpty()) {
                    val r = bruteForceScore(seated, durations, config, true, wagonLayouts, carriageOrder)
                    if (r != null) return r
                }
            }
            val byS = Array(n) { ArrayList<pl.siadaicie.app.optimizer.AvailabilityBlock>() }
            for (b in blocks) if (b.startSeg in 0 until n) byS[b.startSeg].add(b)
            val dp = HashMap<String, Double>()
            val dps = HashMap<String, Double>()
            for (s in (n - 1) downTo 0) {
                for (b in byS[s]) {
                    val sc = SeatOptimizer.scoreSingleBlock(b, tot, n, config, durations)
                    if (b.endSeg == n) {
                        dp[b.blockId] = sc
                        if (!b.isStanding) dps[b.blockId] = sc
                        continue
                    }
                    var bv = Double.NEGATIVE_INFINITY
                    var bsv = Double.NEGATIVE_INFINITY
                    for (nb in byS[b.endSeg]) {
                        if (!b.isStanding && b.seat.seatUid == nb.seat.seatUid) continue
                        var pen = SeatOptimizer.calculateTransferPenalty(
                            b.seat, nb.seat, nb.isStanding, config, wagonLayouts, carriageOrder
                        )
                        if (requireAtLeastOneSeat && (b.isStanding != nb.isStanding)) {
                            pen = config.pBaseTransfer * tm * 0.35 + 100.0
                        }
                        dp[nb.blockId]?.let { nd ->
                            val v = sc - pen + nd
                            if (v > bv) bv = v
                        }
                        val sNd = if (!b.isStanding) dp[nb.blockId] else dps[nb.blockId]
                        if (sNd != null) {
                            val sv = sc - pen + sNd
                            if (sv > bsv) bsv = sv
                        }
                    }
                    if (bv.isFinite()) dp[b.blockId] = bv
                    if (bsv.isFinite()) dps[b.blockId] = bsv
                }
            }
            val tbl = if (requireAtLeastOneSeat) dps else dp
            var best = Double.NEGATIVE_INFINITY
            for (b in byS[0]) {
                val v = tbl[b.blockId] ?: continue
                if (v > best) best = v
            }
            return if (best.isFinite()) best else null
        }

        val cfgWalk = OptimizerConfig(profile = OptimizationProfile.MINIMAL_WALKING)
        val durs2 = listOf(60, 60)

        // 1. Single-digit seats 1, 2, 4, 5 without wagonLayouts
        val sm1 = mapOf(
            "10_1" to SeatMeta("10_1", 10, "1", 1),
            "10_2" to SeatMeta("10_2", 10, "2", 1, listOf(GrmParser.TAG_BIKE)),
            "10_4" to SeatMeta("10_4", 10, "4", 1),
            "10_5" to SeatMeta("10_5", 10, "5", 1)
        )
        val blks1 = SeatOptimizer.generateCandidateBlocks(
            mapOf("10_1" to listOf(1, 0), "10_2" to listOf(0, 1), "10_4" to listOf(0, 0), "10_5" to listOf(0, 1)),
            sm1, durs2
        )
        assertEquals(
            bruteForceScore(blks1, durs2, cfgWalk)!!,
            SeatOptimizer.findOptimalPath(blks1, durs2, cfgWalk)!!.first,
            1e-6
        )

        // 2. 8-seat compartment seats 13, 15, 17 without wagonLayouts (13->15 is Tier-1 in 6-seat pairwise check)
        val sm8 = mapOf(
            "10_13" to SeatMeta("10_13", 10, "13", 1),
            "10_17" to SeatMeta("10_17", 10, "17", 1, listOf(GrmParser.TAG_BIKE)),
            "10_15" to SeatMeta("10_15", 10, "15", 1)
        )
        val blks8 = SeatOptimizer.generateCandidateBlocks(
            mapOf("10_13" to listOf(1, 0), "10_17" to listOf(0, 1), "10_15" to listOf(0, 1)),
            sm8, durs2
        )
        assertEquals(
            bruteForceScore(blks8, durs2, cfgWalk)!!,
            SeatOptimizer.findOptimalPath(blks8, durs2, cfgWalk)!!.first,
            1e-6
        )

        // 3. Open-saloon seats 19, 18, 17 without layouts
        val sm9 = mapOf(
            "10_19" to SeatMeta("10_19", 10, "19", 1),
            "10_18" to SeatMeta("10_18", 10, "18", 1, listOf(GrmParser.TAG_BIKE)),
            "10_17" to SeatMeta("10_17", 10, "17", 1)
        )
        val blks9 = SeatOptimizer.generateCandidateBlocks(
            mapOf("10_19" to listOf(1, 0), "10_18" to listOf(0, 1), "10_17" to listOf(0, 1)),
            sm9, durs2
        )
        assertEquals(
            bruteForceScore(blks9, durs2, cfgWalk)!!,
            SeatOptimizer.findOptimalPath(blks9, durs2, cfgWalk)!!.first,
            1e-6
        )

        // 4. Large >16-seat fallback compartment (verifies tier1BoundedCars fallback)
        val smLarge = (1..21).associate { s ->
            "10_$s" to SeatMeta("10_$s", 10, s.toString(), 1, if (s == 2) listOf(GrmParser.TAG_BIKE) else emptyList())
        }
        val amLarge = (1..21).associate { s ->
            "10_$s" to when (s) {
                1 -> listOf(1, 0)
                2, 5, 19 -> listOf(0, 1)
                else -> listOf(0, 0)
            }
        }
        val blksLarge = SeatOptimizer.generateCandidateBlocks(amLarge, smLarge, durs2)
        assertEquals(
            bruteForceScore(blksLarge, durs2, cfgWalk)!!,
            SeatOptimizer.findOptimalPath(blksLarge, durs2, cfgWalk)!!.first,
            1e-6
        )

        // 5. 64 randomized adversarial trials (pBaseTransfer=0, zero durations, asymmetric partial layouts, mixed seat formats)
        val rng = java.util.Random(778899L)
        val pool = listOf(
            10 to "1", 10 to "2", 10 to "5", 10 to "9", 10 to "10",
            10 to "11", 10 to "13", 10 to "15", 10 to "17", 10 to "18", 10 to "19",
            10 to "1A", 10 to "2B", 11 to "11", 11 to "13", 12 to "21"
        )
        for (trial in 0 until 64) {
            val nSeg = 2 + rng.nextInt(4)
            val durChoices = intArrayOf(0, 5, 15, 30, 60)
            val dursT = MutableList(nSeg) { durChoices[rng.nextInt(durChoices.size)] }
            if (dursT.sum() == 0) dursT[0] = 5
            val baseChoices = doubleArrayOf(0.0, 50.0, 1000.0)
            val cfgT = OptimizerConfig(
                profile = OptimizationProfile.entries[rng.nextInt(OptimizationProfile.entries.size)],
                pBaseTransfer = baseChoices[rng.nextInt(baseChoices.size)],
                warsCarriageNo = if (rng.nextBoolean()) 11 else null,
                disconnectedCarriages = if (rng.nextBoolean()) listOf(10 to 11) else emptyList()
            )
            val req = rng.nextBoolean()
            val chosen = pool.shuffled(rng).take(4 + rng.nextInt(7))
            val sm = LinkedHashMap<String, SeatMeta>()
            val am = LinkedHashMap<String, List<Int>>()
            val compChoices = arrayOf<Int?>(null, 1, 2)
            for ((c, s) in chosen) {
                val uid = "${c}_$s"
                val tags = when (rng.nextInt(4)) {
                    0 -> listOf(GrmParser.TAG_BIKE)
                    1 -> listOf(GrmParser.TAG_QUIET)
                    else -> emptyList()
                }
                sm[uid] = SeatMeta(uid, c, s, compChoices[rng.nextInt(compChoices.size)], tags)
                am[uid] = List(nSeg) { if (rng.nextBoolean()) 1 else 0 }
            }
            val wl = if (rng.nextBoolean()) {
                val seatsL = chosen.filter { it.first == 10 && rng.nextBoolean() }.map { (_, s) ->
                    val nbrs = chosen.filter { it.first == 10 && it.second != s && rng.nextDouble() < 0.3 }.map { it.second }
                    WagonSeatLayout(
                        seatNo = s,
                        x = rng.nextDouble() * 200.0,
                        y = rng.nextDouble() * 100.0,
                        compartment = compChoices[rng.nextInt(compChoices.size)],
                        neighbors = nbrs
                    )
                }
                if (seatsL.isNotEmpty()) {
                    mapOf("10" to WagonLayout(10, "grm_svg", "compartment", WagonCorridorInfo(), seatsL))
                } else emptyMap()
            } else emptyMap()
            val co = when (rng.nextInt(3)) {
                0 -> emptyList()
                1 -> listOf(10, 11, 12)
                else -> listOf(12, 10, 11)
            }
            val blks = SeatOptimizer.generateCandidateBlocks(am, sm, dursT)
            val ref = bruteForceScore(blks, dursT, cfgT, req, wl, co)
            val got = SeatOptimizer.findOptimalPath(blks, dursT, cfgT, requireAtLeastOneSeat = req, wagonLayouts = wl, carriageOrder = co)?.first
            assertEquals("Nullness mismatch trial=$trial", ref == null, got == null)
            if (ref != null && got != null) {
                assertEquals("Score mismatch trial=$trial prof=${cfgT.profile} req=$req", ref, got, 1e-6)
            }
        }
    }
}
