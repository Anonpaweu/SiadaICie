package pl.siadaicie.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.siadaicie.app.domain.RouteHelpers
import pl.siadaicie.app.scraper.ScheduleClient

class RouteResolverTest {

    @Test
    fun metroHubAndNameNormalizationWork() {
        assertTrue(RouteHelpers.isSameMetroHub("Warszawa Zachodnia", "Warszawa Centralna"))
        assertTrue(RouteHelpers.isSameMetroHub("Gdańsk Główny", "Sopot"))
        assertFalse(RouteHelpers.isSameMetroHub("Warszawa Centralna", "Żyrardów"))
        assertEquals("lodz fabryczna", RouteHelpers.normalizePolishName("Łódź Fabryczna"))
        assertEquals("IC 1644", RouteHelpers.cleanPkpTrainName("  ic   1644 "))
        assertEquals("", RouteHelpers.cleanPkpTrainName("KM 1234"))
    }

    @Test
    fun parseStopsFromTiHtmlHandlesMidnightAndSlicing() {
        val html = """
            <table>
              <tr><td></td><td><a href="/pl/sq?input=5100010">Gdynia Główna</a></td><td></td><td>23:20</td></tr>
              <tr><td></td><td><a href="/pl/sq?input=5100009">Gdańsk Główny</a></td><td>23:45</td><td>23:48</td></tr>
              <tr><td></td><td><a href="/pl/sq?input=5100065">Warszawa Centralna</a></td><td>03:30</td><td>03:35</td></tr>
              <tr><td></td><td><a href="/pl/sq?input=5100028">Kraków Główny</a></td><td>08:06</td><td></td></tr>
            </table>
        """.trimIndent()

        val stops = ScheduleClient.parseStopsFromTiHtml(
            htmlText = html,
            fromStation = "Gdańsk Główny",
            toStation = "Kraków Główny",
            fromEva = "5100009",
            toEva = "5100028"
        )
        assertEquals(3, stops.size)
        assertEquals("Gdańsk Główny", stops[0].name)
        assertEquals("Warszawa Centralna", stops[1].name)
        assertEquals(1, stops[1].dayOffset)
        assertEquals("Kraków Główny", stops[2].name)
        assertEquals(498, stops[2].arrivalMin) // 08:06 next day minus 23:48 = 498 min
    }

    @Test
    fun parseDelayMinutesFromHafasHtmlAndTimeHelpersWork() {
        val delayedChunk = """
            <td><span>odj.</span><span>00:11</span>
            <span class="prognosis">&#32;<span class="rtinfo">ok.&nbsp;+15&nbsp;min.</span></span></td>
            <td><span>przyj.</span><span>03:20</span>
            <span class="prognosis"><span class="rtinfo">ok.&nbsp;+25&nbsp;min.</span></span></td>
        """.trimIndent()
        assertEquals(15, ScheduleClient.parseDelayMinutesFromHtml(delayedChunk))

        val onTimeChunk = """
            <td><span>odj.</span><span>14:00</span><img src="/hafas-res/img/rt_on_time.gif" alt="on time"></td>
        """.trimIndent()
        assertEquals(0, ScheduleClient.parseDelayMinutesFromHtml(onTimeChunk))

        val unknownChunk = """<td><span>odj.</span><span>14:00</span>&nbsp;</td>"""
        assertEquals(null, ScheduleClient.parseDelayMinutesFromHtml(unknownChunk))

        assertEquals("07:05", RouteHelpers.normalizeHhMm("7:05"))
        assertEquals("09:30", RouteHelpers.normalizeHhMm("09:30:00"))
        assertEquals(null, RouteHelpers.normalizeHhMm("25:99"))
        assertEquals("00:15", RouteHelpers.addMinutesToTime("23:50", 25))
        assertEquals("14:30", RouteHelpers.addMinutesToTime("14:00", 30))
    }

    @Test
    fun parseConnectionsFromTpHtmlHandlesSelectedFootableRowAndRegionalBoundary() {
        val sampleTpHtml = """
            <table id="wyniki"><tbody>
              <tr class="odd tpOverview " id="focus_guiVCtrl_connection_detailsOut_select_C0-0">
                <td><small>przesiadki: 0 | czas przejazdu:&nbsp;1:18&nbsp;|</small></td>
                <td><p class="row"><span>odj.</span><span>16:21</span><img src="/hafas-res/img/rt_on_time.gif" alt="prognozowany planowy przyjazd pociągu"></p>
                    <p class="row"><span>przyj.</span><span>17:39</span><span class="rtinfo">ok.&nbsp;+15&nbsp;min.</span></p></td>
                <td><img alt="EIC 6110"></td>
              </tr>
              <tr class="even tpOverview " id="focus_guiVCtrl_connection_detailsOut_select_C0-1">
                <td><small>przesiadki: 0 | czas przejazdu:&nbsp;2:32&nbsp;|</small></td>
                <td><p class="row"><span>odj.</span><span>16:48</span></p>
                    <p class="row"><span>przyj.</span><span>19:20</span></p></td>
                <td><img alt="R  67925"></td>
              </tr>
              <tr class="odd selected  footable-detail-show" id="focus_guiVCtrl_connection_detailsOut_select_C0-2">
                <td><small>przesiadki: 0 | czas przejazdu:&nbsp;1:29&nbsp;|</small></td>
                <td><p class="row"><span>odj.</span><span>17:00</span><span class="rtinfo">ok.&nbsp;+10&nbsp;min.</span></p>
                    <p class="row"><span>przyj.</span><span>18:29</span><span class="rtinfo">ok.&nbsp;+5&nbsp;min.</span></p></td>
                <td><img alt="TLK35100"></td>
              </tr>
              <tr class="even tpOverview " id="focus_guiVCtrl_connection_detailsOut_select_C0-3">
                <td><small>przesiadki: 0 | czas przejazdu:&nbsp;1:29&nbsp;|</small></td>
                <td><p class="row"><span>odj.</span><span>9:05</span><span class="prognosis"></span></p>
                    <p class="row"><span>przyj.</span><span>10:34</span><span class="rtinfo">ok.&nbsp;+20&nbsp;min.</span></p></td>
                <td><img alt="IC 37116"></td>
              </tr>
            </tbody></table>
        """.trimIndent()

        val parsed = ScheduleClient.parseConnectionsFromTpHtml(sampleTpHtml)
        assertEquals(4, parsed.allDepMinutes.size)
        assertEquals(listOf("EIC 6110", "TLK 35100", "IC 37116"), parsed.icTrains.map { it.trainNumber })

        val (eic, tlk, ic) = parsed.icTrains
        assertEquals("16:21", eic.departure)
        assertEquals(0, eic.delayMinutes)

        assertEquals("17:00", tlk.departure)
        assertEquals("18:29", tlk.arrival)
        assertEquals("1:29", tlk.duration)
        assertEquals(10, tlk.delayMinutes)

        assertEquals("09:05", ic.departure)
        assertEquals("10:34", ic.arrival)
        assertEquals(null, ic.delayMinutes)
    }
}
