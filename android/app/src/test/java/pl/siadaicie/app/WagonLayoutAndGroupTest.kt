package pl.siadaicie.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.siadaicie.app.domain.FullTrainAvailabilityMap
import pl.siadaicie.app.domain.SegmentAvailabilityMap
import pl.siadaicie.app.domain.WagonCorridorInfo
import pl.siadaicie.app.domain.WagonLayout
import pl.siadaicie.app.domain.WagonSeatLayout
import pl.siadaicie.app.optimizer.GroupMode
import pl.siadaicie.app.optimizer.OptimizationProfile
import pl.siadaicie.app.optimizer.OptimizerConfig
import pl.siadaicie.app.optimizer.SeatMeta
import pl.siadaicie.app.optimizer.SeatOptimizer
import pl.siadaicie.app.scraper.GrmParser

class WagonLayoutAndGroupTest {

    @Test
    fun parseGrmWagonLayoutDetectsOpenSaloonCentralAisle() {
        val openSvg = """
            <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 300 220">
              <g aria-label="Miejsce 15 klasa 2 okno wolne" data-class="second class"><rect x="40" y="20" width="24" height="24"/><text x="52" y="36">15</text></g>
              <g aria-label="Miejsce 17 klasa 2 korytarz zajęte" data-class="second class"><rect x="40" y="52" width="24" height="24"/><text x="52" y="68">17</text></g>
              <g aria-label="Miejsce 13 klasa 2 korytarz zajęte" data-class="second class"><rect x="40" y="128" width="24" height="24"/><text x="52" y="144">13</text></g>
              <g aria-label="Miejsce 11 klasa 2 okno wolne" data-class="second class"><rect x="40" y="160" width="24" height="24"/><text x="52" y="176">11</text></g>
              <g aria-label="Miejsce 16 klasa 2 okno wolne" data-class="second class"><rect x="96" y="20" width="24" height="24"/><text x="108" y="36">16</text></g>
              <g aria-label="Miejsce 14 klasa 2 korytarz wolne" data-class="second class"><rect x="96" y="52" width="24" height="24"/><text x="108" y="68">14</text></g>
              <g aria-label="Miejsce 18 klasa 2 korytarz wolne" data-class="second class"><rect x="96" y="128" width="24" height="24"/><text x="108" y="144">18</text></g>
              <g aria-label="Miejsce 12 klasa 2 okno zajęte" data-class="second class"><rect x="96" y="160" width="24" height="24"/><text x="108" y="176">12</text></g>
            </svg>
        """.trimIndent()

        val layout = GrmParser.parseGrmWagonLayout(openSvg, ticketClass = 2, carriageNo = 7)
        assertNotNull(layout)
        assertEquals("open", layout!!.layoutType)
        assertEquals("middle", layout.corridor.position)
        val byNo = layout.seats.associateBy { it.seatNo }
        assertEquals(listOf("17"), byNo["15"]?.neighbors)
        assertEquals(listOf("13"), byNo["11"]?.neighbors)
    }

    @Test
    fun maxPrivacyPrefersEmptyCompartment() {
        val avail = mapOf(
            "5_71" to listOf(1, 1),
            "5_81" to listOf(1, 1),
            "5_82" to listOf(1, 1),
            "5_83" to listOf(1, 1),
            "5_84" to listOf(1, 1),
            "5_85" to listOf(1, 1),
            "5_86" to listOf(1, 1)
        )
        val meta = avail.keys.associateWith { uid ->
            val no = uid.substringAfter("_")
            SeatMeta(uid, 5, no, no.toInt() / 10)
        }
        val res = SeatOptimizer.solveTopStrategies(
            availabilityMatrix = avail,
            seatsMeta = meta,
            stationNames = listOf("A", "B", "C"),
            segmentDurations = listOf(30, 50),
            config = OptimizerConfig(profile = OptimizationProfile.MAX_PRIVACY),
            topK = 1
        )
        assertTrue(res.isNotEmpty())
        assertEquals(8, res.first().steps.first().compartment)
        assertEquals("Pusty przedział", res.first().steps.first().privacyLabel)
    }

    @Test
    fun uic580CompartmentFallbackLayoutAndNeighborsAreCorrect() {
        // 6-seat UIC 580: window (5, 6), middle (3, 4), aisle (1, 2)
        val comp6 = listOf("51", "52", "53", "54", "55", "56")
        assertEquals(listOf("53"), GrmParser.pkpCompartmentNeighbors("55", comp6))
        assertEquals(listOf("54"), GrmParser.pkpCompartmentNeighbors("56", comp6))
        assertEquals(listOf("55", "51"), GrmParser.pkpCompartmentNeighbors("53", comp6))
        assertEquals(listOf("56", "52"), GrmParser.pkpCompartmentNeighbors("54", comp6))
        assertEquals(listOf("53"), GrmParser.pkpCompartmentNeighbors("51", comp6))
        assertEquals(listOf("54"), GrmParser.pkpCompartmentNeighbors("52", comp6))

        // 8-seat UIC 580: window (5, 6), inner-window (7, 8), inner-aisle (3, 4), aisle (1, 2)
        val comp8 = listOf("51", "52", "53", "54", "55", "56", "57", "58")
        assertEquals(listOf("57"), GrmParser.pkpCompartmentNeighbors("55", comp8))
        assertEquals(listOf("55", "53"), GrmParser.pkpCompartmentNeighbors("57", comp8))
        assertEquals(listOf("57", "51"), GrmParser.pkpCompartmentNeighbors("53", comp8))
        assertEquals(listOf("53"), GrmParser.pkpCompartmentNeighbors("51", comp8))

        val synth = GrmParser.synthesizeFallbackWagonLayout(carriageNo = 6, seatNumbers = comp6)
        val byNo = synth.seats.associateBy { it.seatNo }
        assertTrue(GrmParser.TAG_WINDOW in byNo["55"]!!.tags)
        assertTrue(GrmParser.TAG_WINDOW in byNo["56"]!!.tags)
        assertTrue(GrmParser.TAG_AISLE in byNo["51"]!!.tags)
        assertTrue(GrmParser.TAG_AISLE in byNo["52"]!!.tags)
        assertTrue(GrmParser.TAG_WINDOW !in byNo["53"]!!.tags && GrmParser.TAG_AISLE !in byNo["53"]!!.tags)
        assertTrue(byNo["55"]!!.y < byNo["53"]!!.y && byNo["53"]!!.y < byNo["51"]!!.y)
    }

    @Test
    fun groupSolverTogetherVsSplitAllowedForTwoPassengers() {
        val avail = mapOf(
            "7_51" to listOf(1, 1),
            "7_53" to listOf(1, 0),
            "5_21" to listOf(1, 1),
            "8_31" to listOf(0, 1),
            "8_33" to listOf(0, 1)
        )
        val meta = avail.keys.associateWith { uid ->
            val parts = uid.split("_")
            SeatMeta(uid, parts[0].toInt(), parts[1], parts[1].toInt() / 10)
        }
        val stations = listOf("Wrocław", "Opole", "Warszawa")
        val durations = listOf(60, 60)

        val together = SeatOptimizer.solveGroupStrategies(
            availabilityMatrix = avail,
            seatsMeta = meta,
            stationNames = stations,
            segmentDurations = durations,
            passengerCount = 2,
            groupMode = GroupMode.TOGETHER
        )
        assertTrue(together.isNotEmpty())
        assertEquals("Obok siebie", together.first().steps.first().proximityLabel)

        val split = SeatOptimizer.solveGroupStrategies(
            availabilityMatrix = avail,
            seatsMeta = meta,
            stationNames = stations,
            segmentDurations = durations,
            passengerCount = 2,
            groupMode = GroupMode.SPLIT_ALLOWED
        )
        assertTrue(split.isNotEmpty())
        assertEquals(0, split.first().transfersCount)
        assertEquals(0, split.first().totalStandingMin)
        val assignedSeats = split.first().steps.map { it.seatUid }.toSet()
        assertEquals(setOf("7_51", "5_21"), assignedSeats)
    }

    @Test
    fun splitAllowedUsesProxBonusAndPreservesStandingMetadataInGroupModes() {
        // Passenger 1 picks 7_55; for Passenger 2, 7_53 (direct UIC 580 neighbor) must beat distant 5_11 (equal duration)
        val avail = mapOf(
            "7_55" to listOf(1, 1),
            "7_53" to listOf(1, 1),
            "5_11" to listOf(1, 1)
        )
        val meta = avail.keys.associateWith { uid ->
            val parts = uid.split("_")
            SeatMeta(uid, parts[0].toInt(), parts[1], parts[1].toInt() / 10)
        }
        val split = SeatOptimizer.solveGroupStrategies(
            availabilityMatrix = avail,
            seatsMeta = meta,
            stationNames = listOf("A", "B", "C"),
            segmentDurations = listOf(45, 55),
            departureTimes = listOf("10:00", "10:45"),
            arrivalTimes = listOf("10:45", "11:40"),
            passengerCount = 2,
            groupMode = GroupMode.SPLIT_ALLOWED,
            topK = 1
        )
        assertTrue(split.isNotEmpty())
        val p1 = split.first().steps.first { it.passengerIndex == 1 }
        val p2 = split.first().steps.first { it.passengerIndex == 2 }
        assertEquals(7, p1.carriageNo)
        assertEquals(7, p2.carriageNo)
        assertEquals("10:00", p1.departureTime)
        assertEquals("11:40", p1.arrivalTime)

        // Verify standingStatus & availableSpecialTags are preserved in BOTH group modes
        val gapAvail = mapOf(
            "7_51" to listOf(1, 0),
            "7_53" to listOf(1, 0),
            "7_55" to listOf(0, 1) // elderly-only on seg 1
        )
        val gapMeta = mapOf(
            "7_51" to SeatMeta("7_51", 7, "51", 5),
            "7_53" to SeatMeta("7_53", 7, "53", 5),
            "7_55" to SeatMeta("7_55", 7, "55", 5, listOf(GrmParser.TAG_ELDERLY))
        )
        val togGap = SeatOptimizer.solveGroupStrategies(
            availabilityMatrix = gapAvail,
            seatsMeta = gapMeta,
            stationNames = listOf("A", "B", "C"),
            segmentDurations = listOf(40, 40),
            segmentStandingStatuses = listOf(null, "OVERBOOKED"),
            passengerCount = 2,
            groupMode = GroupMode.TOGETHER,
            topK = 1
        )
        val togStanding = togGap.first().steps.first { it.isStanding }
        assertEquals("OVERBOOKED", togStanding.standingStatus)
        assertTrue("Senior" in togStanding.availableSpecialTags)

        val splitGap = SeatOptimizer.solveGroupStrategies(
            availabilityMatrix = gapAvail,
            seatsMeta = gapMeta,
            stationNames = listOf("A", "B", "C"),
            segmentDurations = listOf(40, 40),
            segmentStandingStatuses = listOf(null, "OVERBOOKED"),
            passengerCount = 2,
            groupMode = GroupMode.SPLIT_ALLOWED,
            topK = 1
        )
        val splitStanding = splitGap.first().steps.first { it.isStanding }
        assertEquals("OVERBOOKED", splitStanding.standingStatus)
        assertTrue("Senior" in splitStanding.availableSpecialTags)
    }

    @Test
    fun availabilityMapToMatrixResolvesCompartmentFromWagonLayout() {
        val layout11 = WagonLayout(
            carriageNo = 11,
            source = "grm_svg",
            layoutType = "open",
            corridor = WagonCorridorInfo("middle"),
            seats = listOf(
                WagonSeatLayout("89", 100.0, 20.0, compartment = 9),
                WagonSeatLayout("91", 100.0, 50.0, compartment = 9)
            )
        )
        val availMap = FullTrainAvailabilityMap(
            trainNumber = "IC 6120",
            travelDate = "2026-12-24",
            wagonLayouts = mapOf("11" to layout11),
            segments = listOf(
                SegmentAvailabilityMap(
                    segmentIndex = 0,
                    fromStation = "Opole Główne",
                    toStation = "Koluszki",
                    departureTime = "10:00",
                    durationMin = 120,
                    carriages = mapOf("11" to listOf("89", "91"))
                )
            )
        )
        val matrix = SeatOptimizer.availabilityMapToMatrix(availMap)
        assertEquals(9, matrix.seatsMeta["11_89"]?.compartmentNo)
        assertEquals(9, matrix.seatsMeta["11_91"]?.compartmentNo)
    }
}
