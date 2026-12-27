package pl.siadaicie.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.siadaicie.app.data.ScanHistoryItem
import pl.siadaicie.app.data.ScanHistoryRepository
import pl.siadaicie.app.data.ScanHistorySerializer
import pl.siadaicie.app.domain.FullTrainAvailabilityMap
import pl.siadaicie.app.domain.SegmentAvailabilityMap
import java.nio.file.Files

class ScanHistoryTest {

    private fun makeItem(idx: Int, savedAtMs: Long = 1_700_000_000_000L + idx): ScanHistoryItem {
        val map = FullTrainAvailabilityMap(
            trainNumber = "IC 100$idx",
            travelDate = "2026-11-29",
            fastPathUsed = idx % 2 == 0,
            totalRouteSegments = 1,
            segments = listOf(
                SegmentAvailabilityMap(
                    segmentIndex = 0,
                    fromStation = "Stacja $idx",
                    toStation = "Warszawa Centralna",
                    departureTime = "17:27",
                    durationMin = 120,
                    fromEva = "5100069",
                    toEva = "5100065",
                    segmentDate = "2026-11-29",
                    carriages = mapOf("18" to listOf("11", "12")),
                    status = "OK"
                )
            )
        )
        return ScanHistoryItem(
            id = ScanHistorySerializer.buildId("Stacja $idx", "Warszawa Centralna", "2026-11-29", "IC 100$idx", 2),
            fromStation = "Stacja $idx",
            toStation = "Warszawa Centralna",
            travelDate = "2026-11-29",
            trainNumber = "IC 100$idx",
            ticketClass = 2,
            savedAtEpochMs = savedAtMs,
            topStrategyTitle = "100% trasy bez przesiadek $idx",
            transfersCount = 0,
            totalStandingMin = 0,
            availabilityMap = map
        )
    }

    @Test
    fun repositoryCapsAtThreeItemsAndDeduplicatesLatest() {
        val tempDir = Files.createTempDirectory("siadaicie_hist_test").toFile()
        val nowMs = 1_700_000_000_000L + 100L
        val repo = ScanHistoryRepository(tempDir.resolve("scan_history.json")) { nowMs }
        try {
            for (i in 1..5) {
                repo.saveItem(makeItem(i))
            }
            val loaded = repo.loadHistory()
            assertEquals(3, loaded.size)
            assertEquals("IC 1005", loaded[0].trainNumber)
            assertEquals("IC 1003", loaded[2].trainNumber)

            // Re-saving item 3 should move it to index 0 without duplicating
            repo.saveItem(makeItem(3).copy(topStrategyTitle = "Updated 3"))
            val updated = repo.loadHistory()
            assertEquals(3, updated.size)
            assertEquals("IC 1003", updated[0].trainNumber)
            assertEquals("Updated 3", updated[0].topStrategyTitle)
            assertEquals(listOf("11", "12"), updated[0].availabilityMap.segments[0].carriages["18"])

            assertTrue(repo.clearHistory().isEmpty())
            assertTrue(repo.loadHistory().isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun repositoryExpiresEntriesOlderThanOneHour() {
        val tempDir = Files.createTempDirectory("siadaicie_hist_ttl_test").toFile()
        var clockMs = 1_700_000_000_000L
        val repo = ScanHistoryRepository(tempDir.resolve("scan_history.json")) { clockMs }
        try {
            repo.saveItem(makeItem(1, savedAtMs = clockMs))
            clockMs += 30L * 60L * 1000L
            repo.saveItem(makeItem(2, savedAtMs = clockMs))

            // Both items still fresh at +30m
            assertEquals(2, repo.loadHistory().size)

            // Advance +31m (item 1 is 61m old -> expired; item 2 is 31m old -> kept)
            clockMs += 31L * 60L * 1000L
            val afterExpiry = repo.loadHistory()
            assertEquals(1, afterExpiry.size)
            assertEquals("IC 1002", afterExpiry[0].trainNumber)

            // Advance +30m more -> item 2 also expires (>60m)
            clockMs += 30L * 60L * 1000L
            assertTrue(repo.loadHistory().isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun repositoryPreservesGroupSettingsAndDefaultClockLogicWorks() {
        val tempDir = Files.createTempDirectory("siadaicie_hist_group_test").toFile()
        val nowMs = 1_700_000_000_000L + 100L
        val repo = ScanHistoryRepository(tempDir.resolve("scan_history.json")) { nowMs }
        try {
            val groupItem = makeItem(1).copy(passengerCount = 3, groupMode = "SPLIT_ALLOWED")
            repo.saveItem(groupItem)
            val loaded = repo.loadHistory()
            assertEquals(1, loaded.size)
            assertEquals(3, loaded[0].passengerCount)
            assertEquals("SPLIT_ALLOWED", loaded[0].groupMode)
        } finally {
            tempDir.deleteRecursively()
        }

        val today = java.time.LocalDate.of(2026, 12, 25)
        val nowTime = java.time.LocalTime.of(13, 44)
        assertEquals(
            "00:00",
            pl.siadaicie.app.ui.resolveDefaultDepartureTimeForDate("2026-12-26", today, nowTime)
        )
        assertEquals(
            "13:44",
            pl.siadaicie.app.ui.resolveDefaultDepartureTimeForDate("2026-12-25", today, nowTime)
        )
    }

    @Test
    fun serializerRoundtripsWagonLayoutsCompositionMetadataAndDecodesLegacyJson() {
        val layout7 = pl.siadaicie.app.domain.WagonLayout(
            carriageNo = 7,
            source = "grm_svg",
            layoutType = "open",
            corridor = pl.siadaicie.app.domain.WagonCorridorInfo(position = "middle", y1 = 52.0, y2 = 128.0),
            seats = listOf(
                pl.siadaicie.app.domain.WagonSeatLayout(
                    seatNo = "15",
                    x = 52.0,
                    y = 32.0,
                    compartment = 1,
                    tags = listOf("WINDOW", "TABLE"),
                    neighbors = listOf("17")
                )
            )
        )
        val richMap = FullTrainAvailabilityMap(
            trainNumber = "EIP 5300",
            travelDate = "2026-12-27",
            fastPathUsed = false,
            totalRouteSegments = 1,
            noSeatmapMode = false,
            fullRouteStandingStatus = "AVAILABLE",
            alternateClassAvailable = true,
            carriageOrder = listOf(1, 2, 3, 4, 5, 6, 7),
            wagonLayouts = mapOf("7" to layout7),
            unavailableCarriages = listOf(5),
            warsCarriageNo = 3,
            disconnectedCarriages = listOf(4 to 5),
            fullRoutePricePln = 149.0,
            segments = listOf(
                SegmentAvailabilityMap(
                    segmentIndex = 0,
                    fromStation = "Warszawa Centralna",
                    toStation = "Kraków Główny",
                    departureTime = "08:44",
                    durationMin = 135,
                    fromEva = "5100065",
                    toEva = "5100028",
                    segmentDate = "2026-12-27",
                    carriages = mapOf("7" to listOf("15")),
                    seatTags = mapOf("7_15" to listOf("WINDOW", "TABLE")),
                    status = "OK",
                    alternateClassAvailable = true,
                    arrivalTime = "10:59",
                    pricePln = 149.0,
                    partialWagonWarning = "Odczytano tylko 2/6 wagonów"
                )
            )
        )
        val item = ScanHistoryItem(
            id = "test_rich",
            fromStation = "Warszawa Centralna",
            toStation = "Kraków Główny",
            travelDate = "2026-12-27",
            trainNumber = "EIP 5300",
            ticketClass = 2,
            savedAtEpochMs = 1_700_000_000_000L,
            topStrategyTitle = "100% trasy bez przesiadek",
            transfersCount = 0,
            totalStandingMin = 0,
            availabilityMap = richMap,
            passengerCount = 4,
            groupMode = "TOGETHER"
        )

        val encoded = ScanHistorySerializer.encode(listOf(item))
        val decoded = ScanHistorySerializer.decode(encoded)
        assertEquals(1, decoded.size)
        val restored = decoded.first()
        val rMap = restored.availabilityMap
        assertEquals(4, restored.passengerCount)
        assertEquals("TOGETHER", restored.groupMode)
        assertTrue(rMap.alternateClassAvailable)
        assertEquals(listOf(1, 2, 3, 4, 5, 6, 7), rMap.carriageOrder)
        assertEquals(listOf(5), rMap.unavailableCarriages)
        assertEquals(3, rMap.warsCarriageNo)
        assertEquals(listOf(4 to 5), rMap.disconnectedCarriages)
        assertEquals(149.0, rMap.fullRoutePricePln!!, 0.001)
        assertEquals("open", rMap.wagonLayouts["7"]?.layoutType)
        assertEquals(52.0, rMap.wagonLayouts["7"]?.corridor?.y1!!, 0.001)
        assertEquals(listOf("WINDOW", "TABLE"), rMap.wagonLayouts["7"]?.seats?.first()?.tags)
        assertEquals(listOf("17"), rMap.wagonLayouts["7"]?.seats?.first()?.neighbors)
        assertEquals("10:59", rMap.segments[0].arrivalTime)
        assertEquals(149.0, rMap.segments[0].pricePln!!, 0.001)
        assertEquals("Odczytano tylko 2/6 wagonów", rMap.segments[0].partialWagonWarning)

        // Legacy v1.1 JSON without new fields must still decode cleanly
        val legacyJson = """
            [{
              "id": "legacy_1",
              "fromStation": "Opole",
              "toStation": "Warszawa",
              "travelDate": "2026-11-29",
              "trainNumber": "IC 6120",
              "ticketClass": 2,
              "savedAtEpochMs": 1700000000000,
              "topStrategyTitle": "Legacy",
              "transfersCount": 0,
              "totalStandingMin": 0,
              "availabilityMap": {
                "trainNumber": "IC 6120",
                "travelDate": "2026-11-29",
                "segments": [{
                  "segmentIndex": 0,
                  "fromStation": "Opole",
                  "toStation": "Warszawa",
                  "departureTime": "12:00",
                  "durationMin": 120,
                  "carriages": {"8": ["55"]},
                  "status": "OK"
                }]
              }
            }]
        """.trimIndent()
        val legacyDecoded = ScanHistorySerializer.decode(legacyJson)
        assertEquals(1, legacyDecoded.size)
        assertTrue(legacyDecoded[0].availabilityMap.wagonLayouts.isEmpty())
        assertTrue(legacyDecoded[0].availabilityMap.carriageOrder.isEmpty())
        assertTrue(legacyDecoded[0].availabilityMap.unavailableCarriages.isEmpty())
        assertEquals(null, legacyDecoded[0].availabilityMap.warsCarriageNo)
        assertEquals(null, legacyDecoded[0].availabilityMap.segments[0].pricePln)
    }
}
