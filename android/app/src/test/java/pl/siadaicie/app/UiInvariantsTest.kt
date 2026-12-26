package pl.siadaicie.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.siadaicie.app.domain.FullTrainAvailabilityMap
import pl.siadaicie.app.domain.SeatFilterPrefs
import pl.siadaicie.app.domain.SegmentAvailabilityMap
import pl.siadaicie.app.scraper.GrmParser
import pl.siadaicie.app.service.ScanForegroundService
import java.io.File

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
    fun buildGradleTargetsReleaseVersion110AndCode7() {
        val gradleKts = File(resolveAndroidModuleDir(), "build.gradle.kts").readText(Charsets.UTF_8)
        assertTrue(
            "Expected versionCode = 7 in android/app/build.gradle.kts",
            Regex("""\bversionCode\s*=\s*7\b""").containsMatchIn(gradleKts)
        )
        assertTrue(
            "Expected versionName = \"1.1.0\" in android/app/build.gradle.kts",
            Regex("""\bversionName\s*=\s*"1\.1\.0"""").containsMatchIn(gradleKts)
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
        val dialogHeaderSlice = resultScreen.substring(dialogIdx, minOf(resultScreen.length, dialogIdx + 3500))
        assertTrue(
            "SeatAvailabilityGridDialog title must switch between Podgląd wagonu and Siatka wolnych miejsc",
            dialogHeaderSlice.contains("""if (activeTab == "wagon") "Podgląd wagonu" else "Siatka wolnych miejsc"""")
        )
    }

    @Test
    fun uiSourcesContainZeroEmojis() {
        val uiDir = File(resolveAndroidModuleDir(), "src/main/java/pl/siadaicie/app/ui")
        val ktFiles = uiDir.listFiles { file -> file.isFile && file.extension == "kt" }?.sortedBy { it.name }.orEmpty()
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
        assertFalse(
            "Settings UI should use Polish 'Szybki skan' instead of technical 'Fast-Path'",
            mainScreen.contains("Fast-Path")
        )
    }
}
