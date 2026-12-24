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
    fun groupSolverTogetherVsSplitAllowedForTwoPassengers() {
        val avail = mapOf(
            "7_51" to listOf(1, 1),
            "7_55" to listOf(1, 0),
            "5_21" to listOf(1, 1),
            "8_31" to listOf(0, 1),
            "8_35" to listOf(0, 1)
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
