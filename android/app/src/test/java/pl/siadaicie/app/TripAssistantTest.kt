package pl.siadaicie.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.siadaicie.app.optimizer.PathStep
import pl.siadaicie.app.service.TripAssistantCalculator
import pl.siadaicie.app.service.TripSession
import java.time.ZonedDateTime

class TripAssistantTest {

    private fun sampleSession(delayMin: Int = 0): TripSession = TripSession(
        trainNumber = "IC 6120",
        travelDate = "2026-12-27",
        steps = listOf(
            PathStep(
                seatUid = "8_55",
                carriageNo = 8,
                seatNo = "55",
                fromStationIdx = 0,
                toStationIdx = 1,
                fromStationName = "Wrocław Główny",
                toStationName = "Częstochowa",
                durationMin = 100,
                departureTime = "14:00",
                arrivalTime = "15:40"
            ),
            PathStep(
                seatUid = "5_31",
                carriageNo = 5,
                seatNo = "31",
                fromStationIdx = 1,
                toStationIdx = 2,
                fromStationName = "Częstochowa",
                toStationName = "Warszawa Centralna",
                durationMin = 130,
                departureTime = "15:40",
                arrivalTime = "17:50"
            )
        ),
        carriageOrder = listOf(4, 5, 6, 7, 8),
        warsCarriageNo = 6,
        delayMinutes = delayMin
    )

    @Test
    fun evaluatesCountdownDirectionWarsWarningDelayShiftAndFiveMinAlert() {
        val session = sampleSession(delayMin = 0)
        // 15:30 -> 10 min before swap at 15:40 (outside 5-min alert window)
        val t1530 = ZonedDateTime.of(2026, 12, 27, 15, 30, 0, 0, TripAssistantCalculator.WARSAW_ZONE)
        val eval1 = TripAssistantCalculator.evaluate(session, t1530)
        assertTrue(eval1.state.isActive)
        assertEquals("Wag. 8, m. 55", eval1.state.currentStepLabel)
        assertEquals("Częstochowa", eval1.state.nextSwapStation)
        assertEquals("15:40", eval1.state.nextSwapTime)
        assertEquals(10, eval1.state.minutesToNextSwap)
        assertEquals("Wag. 5, m. 31", eval1.state.nextSeatLabel)
        assertTrue(eval1.state.crossesWars)
        assertTrue(eval1.state.walkDirectionText!!.contains("3 wagony w stronę początku składu"))
        assertTrue(eval1.state.walkDirectionText!!.contains("WARS"))
        assertFalse(eval1.newlyTriggeredAlert)

        // 15:36 -> 4 min before swap -> triggers 5-min alert ONCE
        val t1536 = ZonedDateTime.of(2026, 12, 27, 15, 36, 0, 0, TripAssistantCalculator.WARSAW_ZONE)
        val eval2 = TripAssistantCalculator.evaluate(session, t1536)
        assertEquals(4, eval2.state.minutesToNextSwap)
        assertTrue(eval2.newlyTriggeredAlert)
        assertTrue(eval2.state.isAlertTriggered)

        // Second evaluation at 15:37 does NOT re-trigger vibration alert for same boundary
        val t1537 = ZonedDateTime.of(2026, 12, 27, 15, 37, 0, 0, TripAssistantCalculator.WARSAW_ZONE)
        val eval3 = TripAssistantCalculator.evaluate(session, t1537)
        assertFalse(eval3.newlyTriggeredAlert)

        // Shift delay +20 min -> swap moves from 15:40 to 16:00 (23 min away from 15:37)
        session.delayMinutes = 20
        session.alertedSwapIndices.clear()
        val evalDelayed = TripAssistantCalculator.evaluate(session, t1537)
        assertEquals("16:00", evalDelayed.state.nextSwapTime)
        assertEquals(23, evalDelayed.state.minutesToNextSwap)
        assertFalse(evalDelayed.newlyTriggeredAlert)
    }

    @Test
    fun multiCarriageGroupStepDoesNotDoublePrefixOrClaimSameCarriage() {
        val multiCarStep = PathStep(
            seatUid = "11_55",
            carriageNo = 11,
            seatNo = "W11 m.55, W12 m.64",
            fromStationIdx = 0,
            toStationIdx = 1,
            fromStationName = "Wrocław Główny",
            toStationName = "Lubliniec",
            durationMin = 88,
            departureTime = "14:20",
            arrivalTime = "15:48",
            passengerIndex = 0,
            groupSeats = listOf("55", "64"),
            groupSeatUids = listOf("11_55", "12_64")
        )
        val sameCarNext = PathStep(
            seatUid = "11_55",
            carriageNo = 11,
            seatNo = "55, 93",
            fromStationIdx = 1,
            toStationIdx = 2,
            fromStationName = "Lubliniec",
            toStationName = "Warszawa Centralna",
            durationMin = 160,
            departureTime = "15:48",
            arrivalTime = "18:28",
            passengerIndex = 0,
            groupSeats = listOf("55", "93"),
            groupSeatUids = listOf("11_55", "11_93")
        )

        assertEquals("W11 m.55, W12 m.64", TripAssistantCalculator.formatStepSeatLabel(multiCarStep))
        assertEquals("Wag. 11, m. 55, 93", TripAssistantCalculator.formatStepSeatLabel(sameCarNext))

        val (walkText, crossesWars) = TripAssistantCalculator.computeWalkGuidance(
            fromStep = multiCarStep,
            toStep = sameCarNext,
            carriageOrder = listOf(11, 12, 13),
            warsCarriageNo = null
        )
        assertFalse("Must not falsely claim Ten sam wagon when passenger 2 is in W12: $walkText", walkText.contains("Ten sam wagon"))
        assertFalse("Must not double-prefix Wag. 11, m. W11: $walkText", walkText.contains("Wag. 11, m. W11"))
        assertTrue(walkText.contains("W11 m.55, W12 m.64"))
        assertTrue(walkText.contains("Wag. 11, m. 55, 93"))
        assertFalse(crossesWars)

        // When WARS sits between W12 (from) and W10 (to), crossesWars must be detected
        val targetAcrossWars = sameCarNext.copy(
            seatUid = "10_21",
            carriageNo = 10,
            seatNo = "21, 22",
            groupSeats = listOf("21", "22"),
            groupSeatUids = listOf("10_21", "10_22")
        )
        val (walkWars, crossed) = TripAssistantCalculator.computeWalkGuidance(
            fromStep = multiCarStep,
            toStep = targetAcrossWars,
            carriageOrder = listOf(10, 11, 12),
            warsCarriageNo = 11
        )
        assertTrue(crossed)
        assertTrue(walkWars.contains("WARS"))
    }
}
