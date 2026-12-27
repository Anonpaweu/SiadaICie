package pl.siadaicie.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.siadaicie.app.domain.FullTrainAvailabilityMap
import pl.siadaicie.app.domain.SeatFilterPrefs
import pl.siadaicie.app.domain.SegmentAvailabilityMap
import pl.siadaicie.app.optimizer.GroupMode
import pl.siadaicie.app.optimizer.OptimizationStrategy
import pl.siadaicie.app.optimizer.PathStep
import pl.siadaicie.app.scraper.GrmParser
import pl.siadaicie.app.service.ScanForegroundService
import pl.siadaicie.app.service.ScanProgressState
import pl.siadaicie.app.ui.EIC_SALES_CUTOFF_MINUTES
import pl.siadaicie.app.ui.WARSAW_ZONE
import pl.siadaicie.app.ui.computeTicketCountForStrategy
import pl.siadaicie.app.ui.formatPlanShareText
import pl.siadaicie.app.ui.formatStepClockLine
import pl.siadaicie.app.ui.formatWagonTransitionLabel
import pl.siadaicie.app.ui.isDeparturePastForDate
import pl.siadaicie.app.ui.resolveMaintenanceWindowMessage
import pl.siadaicie.app.ui.sanitizeDelayInput
import pl.siadaicie.app.ui.shouldShowReopenableScanBanner
import java.io.File
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime

class UiInvariantsTest {

    private fun resolveAndroidModuleDir(): File {
        var current: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (current != null) {
            if (File(current, "src/main/java/pl/siadaicie/app/ui").isDirectory) {
                return current
            }
            val appSub = File(current, "app")
            if (File(appSub, "src/main/java/pl/siadaicie/app/ui").isDirectory) {
                return appSub
            }
            val androidAppSub = File(current, "android/app")
            if (File(androidAppSub, "src/main/java/pl/siadaicie/app/ui").isDirectory) {
                return androidAppSub
            }
            current = current.parentFile
        }
        error("Could not locate android/app module directory from user.dir=${System.getProperty("user.dir")}")
    }

    private fun readUiSource(fileName: String): String =
        File(resolveAndroidModuleDir(), "src/main/java/pl/siadaicie/app/ui/$fileName").readText(Charsets.UTF_8)

    @Test
    fun defaultSeatFiltersAllowRegularAndQuietAndDisableBikeAndRestricted() {
        val defaults = SeatFilterPrefs()
        assertFalse(defaults.allowBike)
        assertFalse(defaults.allowPregnant)
        assertFalse(defaults.allowChild)
        assertFalse(defaults.allowElderly)
        assertFalse(defaults.allowPrmAssist)
        assertFalse(defaults.allowWheelchair)
        assertEquals(0, defaults.activeSpecialCount())

        assertTrue(GrmParser.isSeatAllowed(emptyList(), defaults))
        assertTrue(GrmParser.isSeatAllowed(listOf(GrmParser.TAG_QUIET), defaults))
        assertFalse(GrmParser.isSeatAllowed(listOf(GrmParser.TAG_BIKE), defaults))
        assertFalse(GrmParser.isSeatAllowed(listOf(GrmParser.TAG_WHEELCHAIR), defaults))
    }

    @Test
    fun buildGradleTargetsReleaseVersion120AndCode8() {
        val gradleKts = File(resolveAndroidModuleDir(), "build.gradle.kts").readText(Charsets.UTF_8)
        assertTrue(
            "Expected versionCode = 8 in android/app/build.gradle.kts",
            Regex("""\bversionCode\s*=\s*8\b""").containsMatchIn(gradleKts)
        )
        assertTrue(
            "Expected versionName = \"1.2.0\" in android/app/build.gradle.kts",
            Regex("""\bversionName\s*=\s*"1\.2\.0"""").containsMatchIn(gradleKts)
        )
        assertTrue(
            "Auto-dated SiadaICie_Android_DDMMYYYY.apk copy task must remain intact",
            gradleKts.contains("SiadaICie_Android_\${stamp}.apk")
        )
    }

    @Test
    fun mainScreenWiresBuyCoffeeToExternalBrowserSafely() {
        val mainScreen = readUiSource("MainScreen.kt")
        assertTrue(
            "SUPPORT_COFFEE_URL must target https://buycoffee.to/anonpaweu",
            mainScreen.contains("""private const val SUPPORT_COFFEE_URL = "https://buycoffee.to/anonpaweu"""")
        )
        assertTrue(
            "openExternalBrowserSafe must be defined in MainScreen.kt",
            mainScreen.contains("private fun openExternalBrowserSafe(")
        )
        val fnStart = mainScreen.indexOf("private fun openExternalBrowserSafe(")
        val fnBody = mainScreen.substring(fnStart, minOf(mainScreen.length, fnStart + 500))
        assertTrue(fnBody.contains("Intent.ACTION_VIEW"))
        assertTrue(fnBody.contains("Intent.CATEGORY_BROWSABLE"))
        assertTrue(fnBody.contains("Intent.FLAG_ACTIVITY_NEW_TASK"))

        val supportWiringCount = Regex("""onOpenSupport\s*=\s*\{\s*openExternalBrowserSafe\(context,\s*SUPPORT_COFFEE_URL\)\s*\}""")
            .findAll(mainScreen)
            .count()
        assertTrue(
            "Both SearchScreen and ResultScreen must wire onOpenSupport to openExternalBrowserSafe",
            supportWiringCount >= 2
        )
    }

    @Test
    fun topAppBarsPinBuyCoffeeInTopRightCornerWithAccessibleAction() {
        val searchScreen = readUiSource("SearchScreen.kt")
        assertTrue(searchScreen.contains("internal fun BuyCoffeeTopBarAction("))
        assertTrue(searchScreen.contains("Modifier.size(48.dp)"))
        assertTrue(searchScreen.contains("""contentDescription = "Wesprzyj autora (BuyCoffee)""""))

        val searchActionsIdx = searchScreen.indexOf("actions = {")
        assertTrue("SearchScreen TopAppBar must define actions", searchActionsIdx >= 0)
        val searchActionsEnd = searchScreen.indexOf(")\n        }", startIndex = searchActionsIdx).let {
            if (it > searchActionsIdx) it else minOf(searchScreen.length, searchActionsIdx + 600)
        }
        val searchActionsBlock = searchScreen.substring(searchActionsIdx, searchActionsEnd)
        val settingsIdx = searchActionsBlock.indexOf("onOpenSettings")
        val coffeeIdx = searchActionsBlock.indexOf("BuyCoffeeTopBarAction(onClick = onOpenSupport)")
        assertTrue("SearchScreen actions must include settings button", settingsIdx >= 0)
        assertTrue("SearchScreen actions must include BuyCoffeeTopBarAction", coffeeIdx >= 0)
        assertTrue(
            "BuyCoffeeTopBarAction must come after settings so it sits at top-right corner",
            coffeeIdx > settingsIdx
        )

        val resultScreen = readUiSource("ResultScreen.kt")
        val resultTopBarStart = resultScreen.indexOf("topBar = {")
        assertTrue("ResultScreen must define topBar", resultTopBarStart >= 0)
        val resultScaffoldPaddingIdx = resultScreen.indexOf(") { padding ->", startIndex = resultTopBarStart)
        val resultTopBarBlock = resultScreen.substring(
            resultTopBarStart,
            if (resultScaffoldPaddingIdx > resultTopBarStart) resultScaffoldPaddingIdx else minOf(resultScreen.length, resultTopBarStart + 1800)
        )
        assertTrue(
            "ResultScreen TopAppBar actions must include BuyCoffeeTopBarAction",
            resultTopBarBlock.contains("BuyCoffeeTopBarAction(onClick = onOpenSupport)")
        )
    }

    @Test
    fun resultScreenStreamlinesHierarchyAndRemovesBottomSupportBar() {
        val resultScreen = readUiSource("ResultScreen.kt")
        assertFalse(
            "support_coffee_bar must be removed from ResultScreen",
            resultScreen.contains("support_coffee_bar")
        )
        assertFalse(
            "Casual text emoticon ':D' must not appear in ResultScreen",
            resultScreen.contains(":D")
        )

        val heroIdx = resultScreen.indexOf("""item(key = "hero_summary")""")
        val filtersIdx = resultScreen.indexOf("""item(key = "result_filters")""")
        assertTrue("ResultScreen must define hero_summary", heroIdx >= 0)
        assertTrue("ResultScreen must define result_filters", filtersIdx >= 0)
        assertTrue(
            "Primary plan (hero_summary) must appear before result_filters",
            heroIdx < filtersIdx
        )

        val dialogIdx = resultScreen.indexOf("private fun SeatAvailabilityGridDialog(")
        assertTrue("SeatAvailabilityGridDialog must exist", dialogIdx >= 0)
        val dialogHeaderSlice = resultScreen.substring(dialogIdx, minOf(resultScreen.length, dialogIdx + 7000))
        assertTrue(
            "SeatAvailabilityGridDialog title must switch between Podgląd wagonu and Siatka wolnych miejsc",
            dialogHeaderSlice.contains("""if (activeTab == "wagon") "Podgląd wagonu" else "Siatka wolnych miejsc"""")
        )
    }

    @Test
    fun uiSourcesContainZeroEmojis() {
        val uiDir = File(resolveAndroidModuleDir(), "src/main/java/pl/siadaicie/app/ui")
        val mainActivity = File(resolveAndroidModuleDir(), "src/main/java/pl/siadaicie/app/MainActivity.kt")
        val ktFiles = (uiDir.listFiles { file -> file.isFile && file.extension == "kt" }?.sortedBy { it.name }.orEmpty()) +
            listOf(mainActivity)
        assertTrue("Expected UI Kotlin files in ${uiDir.absolutePath}", ktFiles.isNotEmpty())

        val emojiRegex = Regex("[\uD83C-\uDBFF][\uDC00-\uDFFF]|[\u2600-\u27BF]|\uFE0F")
        val violations = mutableListOf<String>()
        for (file in ktFiles) {
            val content = file.readText(Charsets.UTF_8)
            val match = emojiRegex.find(content)
            if (match != null) {
                violations += "${file.name}: '${match.value}'"
            }
        }
        assertTrue("Zero emojis allowed in UI sources, found: $violations", violations.isEmpty())
    }

    @Test
    fun darkModeBrandNavyButtonsUseOnPrimaryAndModesAutoHideWhenIdentical() {
        val resultScreen = readUiSource("ResultScreen.kt")
        assertTrue(
            "Kup bilet na e-IC button must use MaterialTheme.colorScheme.onPrimary on brandNavy",
            Regex("""containerColor\s*=\s*colors\.brandNavy,\s*contentColor\s*=\s*MaterialTheme\.colorScheme\.onPrimary""")
                .containsMatchIn(resultScreen)
        )
        assertFalse(
            "No brandNavy FilterChip in ResultScreen should hardcode Color.White label",
            Regex("""selectedContainerColor\s*=\s*colors\.brandNavy,\s*selectedLabelColor\s*=\s*Color\.White""")
                .containsMatchIn(resultScreen)
        )
        assertTrue(
            "OptimizationProfile selector should only render distinct profiles in 2-col grid",
            resultScreen.contains("visibleProfiles.chunked(2)") && resultScreen.contains("scan.distinctProfiles")
        )
        assertTrue(
            "Open-saloon wagons must suppress (przedział X) label on TimelineStepCard",
            resultScreen.contains("step.compartment != null && !isOpenCarriage")
        )
        assertTrue(
            "ResultScreen must provide sticky bottom bar for direct 1-ticket plans and copy action",
            resultScreen.contains("bottomBar = {") && resultScreen.contains("copySeatToClipboard(")
        )
        val filtersIdx = resultScreen.indexOf("""item(key = "result_filters")""")
        val selectorsIdx = resultScreen.indexOf("""item(key = "selectors")""")
        assertTrue(
            "Compact filters bar must appear right below hero_summary (above selectors/variants)",
            filtersIdx in 1 until selectorsIdx
        )
    }

    @Test
    fun computeDistinctProfilesHidesSelectorWhenOnePlanDominates() {
        val dominatedMap = FullTrainAvailabilityMap(
            trainNumber = "IC 61100",
            travelDate = "2026-12-30",
            segments = listOf(
                SegmentAvailabilityMap(
                    segmentIndex = 0,
                    fromStation = "Wrocław Główny",
                    toStation = "Piotrków Trybunalski",
                    departureTime = "14:20",
                    durationMin = 140,
                    carriages = mapOf("11" to listOf("55"))
                ),
                SegmentAvailabilityMap(
                    segmentIndex = 1,
                    fromStation = "Piotrków Trybunalski",
                    toStation = "Warszawa Centralna",
                    departureTime = "16:40",
                    durationMin = 70,
                    carriages = mapOf("11" to listOf("71"))
                )
            )
        )
        val distinct = ScanForegroundService.computeDistinctProfilesForMap(dominatedMap)
        assertTrue("Expected empty distinctProfiles when all styles pick the same sole plan", distinct.isEmpty())
    }

    @Test
    fun wagonMapAutoScrollsCarriagesPinchZoomsAndPersistsPreferences() {
        val wagonView = readUiSource("WagonSeatMapView.kt")
        assertTrue(
            "WagonSeatMapView must use LazyRow with rememberLazyListState to auto-scroll active carriage",
            wagonView.contains("rememberLazyListState()") && wagonView.contains("animateScrollToItem(")
        )
        assertTrue(
            "WagonSeatMapView must default fitToWidth to true and persist wagon_fit_to_width",
            wagonView.contains("""getBoolean("wagon_fit_to_width", true)""") &&
                wagonView.contains("""putBoolean("wagon_fit_to_width", next)""")
        )
        assertTrue(
            "WagonSeatMapView must support 2-finger pinch zoom and 1-tap seat copy",
            wagonView.contains("calculateZoom()") && wagonView.contains("copySeatToClipboard(")
        )
        assertTrue(
            "WagonSeatMapView must use MaterialTheme.colorScheme.onPrimary on brandNavy toggle",
            wagonView.contains("MaterialTheme.colorScheme.onPrimary else colors.textPrimary")
        )
        val viewModel = readUiSource("MainViewModel.kt")
        assertTrue(
            "MainViewModel must persist theme_mode and recent_stations_json in SharedPreferences",
            viewModel.contains("""getString("theme_mode", null)""") &&
                viewModel.contains("""putString("theme_mode", mode.name)""") &&
                viewModel.contains("""recent_stations_json""")
        )
        val searchScreen = readUiSource("SearchScreen.kt")
        assertTrue(
            "SearchScreen must include recent stations row and collapsible earlier trains toggle",
            searchScreen.contains("Ostatnie (skąd):") && searchScreen.contains("Wcześniejsze / odjechały")
        )
        val mainScreen = readUiSource("MainScreen.kt")
        assertTrue(
            "Settings UI should use Polish 'Szybki skan' instead of technical 'Fast-Path'",
            mainScreen.contains("Fast-Path").not()
        )
        assertTrue(
            "WheelchairConfirmDialog Easter egg must remain intact in MainScreen.kt",
            mainScreen.contains("private fun WheelchairConfirmDialog(") &&
                mainScreen.contains("R.raw.the_rock_rock")
        )
    }

    @Test
    fun splitAllowedPassengerLabelsAndTogetherTicketCountAreCorrect() {
        val stepPax1 = PathStep(
            seatUid = "5_31",
            carriageNo = 5,
            seatNo = "31",
            fromStationIdx = 0,
            toStationIdx = 1,
            fromStationName = "Wrocław Główny",
            toStationName = "Piotrków Trybunalski",
            durationMin = 143,
            departureTime = "14:20",
            arrivalTime = "16:43",
            passengerIndex = 1,
            alternativeSeatsInSameCarriage = listOf("32", "35")
        )
        val stepPax2 = stepPax1.copy(
            seatUid = "8_42",
            carriageNo = 8,
            seatNo = "42",
            passengerIndex = 2
        )
        val stepPax1Leg2 = stepPax1.copy(
            seatUid = "7_12",
            carriageNo = 7,
            seatNo = "12",
            fromStationIdx = 1,
            toStationIdx = 2,
            fromStationName = "Piotrków Trybunalski",
            toStationName = "Warszawa Centralna",
            departureTime = "16:43",
            arrivalTime = "18:05",
            durationMin = 82
        )

        // Transitions MUST NOT be computed between different passengers
        assertNull(
            formatWagonTransitionLabel(
                prevStep = stepPax1,
                step = stepPax2,
                carriageOrder = listOf(5, 6, 7, 8),
                disconnectedCarriages = emptyList()
            )
        )
        // Transitions between same passenger steps work cleanly (with WARS note)
        val samePaxLabel = formatWagonTransitionLabel(
            prevStep = stepPax1,
            step = stepPax1Leg2,
            carriageOrder = listOf(5, 6, 7, 8),
            disconnectedCarriages = emptyList(),
            warsCarriageNo = 6
        )
        assertEquals("Przejście o 2 wagony (przez WARS)", samePaxLabel)

        // Clock line formatting
        assertEquals("14:20 -> 16:43 · 143 min", formatStepClockLine(stepPax1))

        // TOGETHER mode multiplies seated steps by passengerCount
        val togetherStrat = OptimizationStrategy(
            rank = 1,
            title = "Razem",
            totalScore = 100.0,
            transfersCount = 1,
            totalStandingMin = 0,
            carriagesUsed = listOf(5, 7),
            steps = listOf(stepPax1, stepPax1Leg2),
            ticketsToBuy = emptyList(),
            purchaseInstructions = emptyList(),
            passengerCount = 3,
            groupMode = GroupMode.TOGETHER
        )
        assertEquals(6, computeTicketCountForStrategy(togetherStrat))

        val splitStrat = togetherStrat.copy(
            steps = listOf(stepPax1, stepPax1Leg2, stepPax2),
            passengerCount = 2,
            groupMode = GroupMode.SPLIT_ALLOWED
        )
        assertEquals(3, computeTicketCountForStrategy(splitStrat))

        val resultScreen = readUiSource("ResultScreen.kt")
        assertTrue(
            "ResultScreen must group SPLIT_ALLOWED steps by passengerIndex and show Osoba headers",
            resultScreen.contains("strategy.steps.groupBy { it.passengerIndex }") &&
                resultScreen.contains("\"Osoba \$paxIdx\"")
        )
    }

    @Test
    fun offlineExclusionsTripAssistantAndSharePlanAreWiredWithZeroEmojis() {
        val resultScreen = readUiSource("ResultScreen.kt")
        val wagonView = readUiSource("WagonSeatMapView.kt")
        val viewModel = readUiSource("MainViewModel.kt")

        // Flagship #1: Offline exclusions + unavailable carriages banner + table marker
        assertTrue(resultScreen.contains("""item(key = "unavailable_carriages_banner")"""))
        assertTrue(resultScreen.contains("""item(key = "exclusions_bar")"""))
        assertTrue(resultScreen.contains("Brak wagonu / Zajęte"))
        assertTrue(resultScreen.contains("Wykluczono: Wag."))
        assertTrue(wagonView.contains("Stolik") && wagonView.contains("Brak wagonu"))

        // Flagship #2: Przypomnienia w trasie (TripAssistant)
        assertTrue(resultScreen.contains("Przypomnienia w trasie"))
        assertFalse("Must not use informal exclamation label Jedziemy!", resultScreen.contains("Jedziemy!"))
        assertTrue(resultScreen.contains("""item(key = "trip_assistant_strip")"""))
        assertTrue(resultScreen.contains("-5 min") && resultScreen.contains("onSetDelay"))
        assertTrue(resultScreen.contains("Zatrzymaj"))
        assertTrue(
            viewModel.contains("TripAssistant.start(") &&
                viewModel.contains("TripAssistant.shiftDelay(") &&
                viewModel.contains("TripAssistant.setDelay(")
        )

        // Flagship #3: Share Plan text formatting (zero emojis, clock times, backup seats)
        assertTrue(resultScreen.contains("Intent.ACTION_SEND") && resultScreen.contains("Udostępnij"))
        val strat = OptimizationStrategy(
            rank = 1,
            title = "Bez przesiadek",
            totalScore = 500.0,
            transfersCount = 0,
            totalStandingMin = 0,
            carriagesUsed = listOf(5),
            steps = listOf(
                PathStep(
                    seatUid = "5_31",
                    carriageNo = 5,
                    seatNo = "31",
                    fromStationIdx = 0,
                    toStationIdx = 1,
                    fromStationName = "Wrocław Główny",
                    toStationName = "Warszawa Centralna",
                    durationMin = 225,
                    departureTime = "14:20",
                    arrivalTime = "18:05",
                    passengerIndex = 1,
                    alternativeSeatsInSameCarriage = listOf("32", "35")
                ),
                PathStep(
                    seatUid = "8_42",
                    carriageNo = 8,
                    seatNo = "42",
                    fromStationIdx = 0,
                    toStationIdx = 1,
                    fromStationName = "Wrocław Główny",
                    toStationName = "Warszawa Centralna",
                    durationMin = 225,
                    departureTime = "14:20",
                    arrivalTime = "18:05",
                    passengerIndex = 2
                )
            ),
            ticketsToBuy = emptyList(),
            purchaseInstructions = emptyList(),
            passengerCount = 2,
            groupMode = GroupMode.SPLIT_ALLOWED
        )
        val shared = formatPlanShareText("IC 61100", "Wrocław Główny", "Warszawa Centralna", "2026-12-30", 2, strat)
        val emojiRegex = Regex("[\uD83C-\uDBFF][\uDC00-\uDFFF]|[\u2600-\u27BF]|\uFE0F")
        assertFalse("Shared plan text must contain zero emojis", emojiRegex.containsMatchIn(shared))
        assertTrue(shared.contains("IC 61100"))
        assertTrue(shared.contains("Osoba 1:"))
        assertTrue(shared.contains("Osoba 2:"))
        assertTrue(shared.contains("14:20 -> 18:05"))
        assertTrue(shared.contains("Zapasowe: m32, m35"))
    }

    @Test
    fun emptyFallbackReachabilityPartialScrapeErrorAndSearchImprovementsArePresent() {
        val resultScreen = readUiSource("ResultScreen.kt")
        val searchScreen = readUiSource("SearchScreen.kt")
        val viewModel = readUiSource("MainViewModel.kt")
        val mainActivity = File(resolveAndroidModuleDir(), "src/main/java/pl/siadaicie/app/MainActivity.kt")
            .readText(Charsets.UTF_8)

        // K1: empty_fallback reachable + partial SCRAPE_ERROR banner + open_result extra
        assertTrue(resultScreen.contains("if (!scan.isRunning && scan.error == null && scan.strategies.isEmpty())"))
        assertTrue(resultScreen.contains("""item(key = "empty_fallback")"""))
        assertTrue(resultScreen.contains("""item(key = "partial_scrape_error_banner")"""))
        assertTrue(resultScreen.contains("Ponów tylko błędne odcinki"))
        assertTrue(mainActivity.contains("""getBooleanExtra("open_result", false)"""))
        assertTrue(mainActivity.contains("refreshDateIfRolledOver()"))

        // K4/S4: LastScanParams + Warsaw timezone + manual train + changes>0 + route retry + Auto-Shift
        assertTrue(viewModel.contains("data class LastScanParams("))
        assertTrue(viewModel.contains("""ZoneId.of("Europe/Warsaw")"""))
        assertTrue(viewModel.contains("stops.any { it.isFallback }"))
        assertTrue(searchScreen.contains("Wpisz numer ręcznie"))
        assertTrue(searchScreen.contains("Wymaga przesiadki (skan dostępny tylko dla bezpośrednich)"))
        assertTrue(searchScreen.contains("Odśwież trasę"))
        assertTrue(searchScreen.contains("Skanuj od najbliższej sprzedawalnej stacji"))
        assertTrue(searchScreen.contains("hasReopenableScan"))

        // 5-min e-IC sales cutoff check
        val d = LocalDate.of(2026, 12, 27)
        assertTrue(
            isDeparturePastForDate("2026-12-27", "14:04", 0, d, LocalTime.of(14, 0), EIC_SALES_CUTOFF_MINUTES)
        )
        assertFalse(
            isDeparturePastForDate("2026-12-27", "14:06", 0, d, LocalTime.of(14, 0), EIC_SALES_CUTOFF_MINUTES)
        )

        // Maintenance window (23:45 - 00:30, plus 00:00 - 01:00 on 1st of month) in Europe/Warsaw
        assertNotNull(resolveMaintenanceWindowMessage(ZonedDateTime.of(2026, 12, 27, 23, 50, 0, 0, WARSAW_ZONE)))
        assertNotNull(resolveMaintenanceWindowMessage(ZonedDateTime.of(2026, 12, 28, 0, 15, 0, 0, WARSAW_ZONE)))
        assertNotNull(resolveMaintenanceWindowMessage(ZonedDateTime.of(2027, 1, 1, 0, 45, 0, 0, WARSAW_ZONE)))
        assertNull(resolveMaintenanceWindowMessage(ZonedDateTime.of(2026, 12, 27, 12, 0, 0, 0, WARSAW_ZONE)))
    }

    @Test
    fun cancelledScanDoesNotShowReopenableZeroVariantsBanner() {
        // Fresh idle state
        assertFalse(shouldShowReopenableScanBanner(ScanProgressState()))

        // User cancelled an in-progress scan: trainNumber stays populated, availabilityMap is null, error is null
        val cancelled = ScanProgressState(
            isRunning = false,
            progress = 18,
            statusMessage = "Skanowanie anulowane przez użytkownika.",
            trainNumber = "IC 61100",
            availabilityMap = null,
            strategies = emptyList(),
            error = null
        )
        assertFalse(
            "Cancelled scan must NOT trigger misleading 'Zakończono skan (0 wariantów)' banner",
            shouldShowReopenableScanBanner(cancelled)
        )

        // Active running scan -> show banner
        assertTrue(shouldShowReopenableScanBanner(cancelled.copy(isRunning = true)))

        // Failed scan with error -> show banner
        assertTrue(shouldShowReopenableScanBanner(cancelled.copy(error = "Błąd sieci")))

        // Genuine completed 0-variant scan (availabilityMap populated) -> show banner
        val completedZero = cancelled.copy(
            availabilityMap = FullTrainAvailabilityMap(
                trainNumber = "IC 61100",
                travelDate = "2026-12-30",
                segments = emptyList()
            )
        )
        assertTrue(shouldShowReopenableScanBanner(completedZero))
    }

    @Test
    fun sanitizeDelayInputHandlesBackspaceEmptyLeadingZerosClampAndCursor() {
        // Clearing to empty keeps empty text and sets delay = 0 (does not bounce back to "0")
        val cleared = sanitizeDelayInput("", 0)
        assertEquals("", cleared.text)
        assertEquals(0, cleared.cursor)
        assertEquals(0, cleared.minutes)

        // Backspace sequence from "15" -> "1" -> "" -> type "2" -> type "25"
        val afterDel1 = sanitizeDelayInput("1", 1)
        assertEquals("1", afterDel1.text)
        assertEquals(1, afterDel1.cursor)
        assertEquals(1, afterDel1.minutes)

        val afterDel2 = sanitizeDelayInput("", 0)
        assertEquals("", afterDel2.text)
        assertEquals(0, afterDel2.cursor)
        assertEquals(0, afterDel2.minutes)

        val typed2 = sanitizeDelayInput("2", 1)
        assertEquals("2", typed2.text)
        assertEquals(1, typed2.cursor)
        assertEquals(2, typed2.minutes)

        val typed25 = sanitizeDelayInput("25", 2)
        assertEquals("25", typed25.text)
        assertEquals(2, typed25.cursor)
        assertEquals(25, typed25.minutes)

        // Leading zeros stripped while preserving cursor
        val leadingZero = sanitizeDelayInput("02", 2)
        assertEquals("2", leadingZero.text)
        assertEquals(1, leadingZero.cursor)
        assertEquals(2, leadingZero.minutes)

        // Clamped above 360 min
        val overMax = sanitizeDelayInput("500", 3)
        assertEquals("360", overMax.text)
        assertEquals(3, overMax.cursor)
        assertEquals(360, overMax.minutes)

        // Non-digits (including non-ASCII Unicode digits) stripped
        val noisy = sanitizeDelayInput("1a5!", 4)
        assertEquals("15", noisy.text)
        assertEquals(2, noisy.cursor)
        assertEquals(15, noisy.minutes)

        val arabicDigits = sanitizeDelayInput("\u0662\u0665", 2)
        assertEquals("", arabicDigits.text)
        assertEquals(0, arabicDigits.cursor)
        assertEquals(0, arabicDigits.minutes)

        val pasted4 = sanitizeDelayInput("1234", 4)
        assertEquals("123", pasted4.text)
        assertEquals(3, pasted4.cursor)
        assertEquals(123, pasted4.minutes)
    }

    @Test
    fun multiCarriageTransitionLabelAndServiceLifecycleGuardsAreSound() {
        val multiCar = PathStep(
            seatUid = "11_55",
            carriageNo = 11,
            seatNo = "W11 m.55, W12 m.64",
            fromStationIdx = 0,
            toStationIdx = 1,
            fromStationName = "Wrocław Główny",
            toStationName = "Lubliniec",
            durationMin = 88,
            passengerIndex = 0,
            groupSeats = listOf("55", "64"),
            groupSeatUids = listOf("11_55", "12_64")
        )
        val sameCarNext = multiCar.copy(
            seatUid = "11_55",
            carriageNo = 11,
            seatNo = "55, 93",
            fromStationIdx = 1,
            toStationIdx = 2,
            fromStationName = "Lubliniec",
            toStationName = "Warszawa Centralna",
            groupSeats = listOf("55", "93"),
            groupSeatUids = listOf("11_55", "11_93")
        )
        val transLabel = formatWagonTransitionLabel(
            prevStep = multiCar,
            step = sameCarNext,
            carriageOrder = listOf(11, 12, 13),
            disconnectedCarriages = emptyList(),
            warsCarriageNo = null
        )
        assertEquals("Przesiadka grupy", transLabel)

        // WARS crossing detected even when carriageOrder is empty
        val acrossWars = sameCarNext.copy(
            seatUid = "10_21",
            carriageNo = 10,
            seatNo = "21, 22",
            groupSeats = listOf("21", "22"),
            groupSeatUids = listOf("10_21", "10_22")
        )
        val warsLabel = formatWagonTransitionLabel(
            prevStep = multiCar,
            step = acrossWars,
            carriageOrder = emptyList(),
            disconnectedCarriages = emptyList(),
            warsCarriageNo = 11
        )
        assertEquals("Przesiadka grupy (przez WARS)", warsLabel)

        // Verify TripAssistant.setDelay does not pass stale EXTRA_DELAY_TOTAL_MIN back to the Service
        val tripFile = File(resolveAndroidModuleDir(), "src/main/java/pl/siadaicie/app/service/TripAssistantNotification.kt")
            .readText(Charsets.UTF_8)
        val setDelayCode = tripFile
            .substringAfter("fun setDelay(")
            .substringBefore("fun stop(")
            .lines()
            .filterNot { it.trimStart().startsWith("//") }
            .joinToString("\n")
        assertFalse(
            "TripAssistant.setDelay must not re-send EXTRA_DELAY_TOTAL_MIN after synchronous apply",
            setDelayCode.contains("EXTRA_DELAY_TOTAL_MIN")
        )

        // Verify ScanForegroundService guards job ownership and serializes stopServiceIfIdle on Main
        val serviceFile = File(resolveAndroidModuleDir(), "src/main/java/pl/siadaicie/app/service/ScanForegroundService.kt")
            .readText(Charsets.UTF_8)
        assertTrue(serviceFile.contains("if (intent.hasExtra(EXTRA_DELAY_TOTAL_MIN))"))
        assertTrue(serviceFile.contains("if (!isActive || userCancelled.get() || scanJob !== myJob) return@EbiletWebViewScanner"))
        assertTrue(serviceFile.contains("withContext(NonCancellable + Dispatchers.Main.immediate)"))
    }

    @Test
    fun stopServiceIdleCheckRecognizesFinishingScanJobSoNotificationIsRemoved() {
        val jobA = kotlinx.coroutines.Job()
        val jobB = kotlinx.coroutines.Job()

        // While jobA is running and NOT the finishing job -> another scan IS active
        assertTrue(ScanForegroundService.isAnotherScanStillActive(jobA, finishingJob = null))
        // Inside jobA's own finally block (finishingJob === jobA) -> scan is finishing, service MUST stop!
        assertFalse(ScanForegroundService.isAnotherScanStillActive(jobA, finishingJob = jobA))
        // If jobB replaced jobA before jobA's finally ran -> jobB is STILL active, do NOT stop!
        assertTrue(ScanForegroundService.isAnotherScanStillActive(jobB, finishingJob = jobA))
        // Cancelled/completed job -> not active
        jobA.cancel()
        assertFalse(ScanForegroundService.isAnotherScanStillActive(jobA, finishingJob = null))
        jobB.complete()
        assertFalse(ScanForegroundService.isAnotherScanStillActive(jobB, finishingJob = null))
    }

    @Test
    fun resultScreenAvoidsIntrinsicSizeMinOnFlowRowAndSearchScreenGatesFinishedTrainAutoShift() {
        val resultScreen = readUiSource("ResultScreen.kt")
        assertFalse(
            "JourneyStepsColumn must NOT use IntrinsicSize.Min (it clips FlowRow-wrapping step cards)",
            resultScreen.contains("IntrinsicSize.Min")
        )
        assertTrue(
            "JourneyStepsColumn must draw the vertical transit rail via drawBehind with continuous prevRailColor top connector",
            resultScreen.contains(".drawBehind {") &&
                resultScreen.contains("val prevRailColor = prevStep?.let") &&
                resultScreen.contains("val topConnectorEnd = (dotCenterY - dotOuterRadius)")
        )

        val searchScreen = readUiSource("SearchScreen.kt")
        assertTrue(
            "Auto-Shift CTA must be gated on isPhysicallyStillRunning so finished trains never show it",
            searchScreen.contains("val canAutoShift = !hasChanges &&") &&
                searchScreen.contains("isPhysicallyStillRunning &&")
        )
        assertTrue(
            "Stop-picker orange highlight must require isPhysicallyStillRunning",
            searchScreen.contains("val highlightStopPicker = isEffectiveDeparted && isPhysicallyStillRunning")
        )
        assertTrue(
            "Stop-picker toggle bar must clearly label expanded and finished-train states",
            searchScreen.contains("\"Zwiń trasę i listę stacji\"") &&
                searchScreen.contains("\"Pokaż trasę (pociąg już dotarł)\"")
        )
        assertTrue(
            "TrainCard clock row must compact font size on narrow widths when amber in-transit button is shown",
            searchScreen.contains("val clockFontSize = if (isAmberScanButton) 20.sp else 22.sp")
        )
        assertTrue(
            "isDelayedStillWaiting must require origin cutoff passed so future delayed trains stay clean",
            searchScreen.contains("val isOriginDelayedStillWaiting = isOriginDeparted && delayMin != null") &&
                searchScreen.contains("val isDelayedStillWaiting = isSalesClosed && delayMin > 0")
        )
    }
}
