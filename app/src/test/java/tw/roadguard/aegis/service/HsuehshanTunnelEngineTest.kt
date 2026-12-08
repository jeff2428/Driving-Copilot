package tw.roadguard.aegis.service

import org.junit.Assert.*
import org.junit.Test
import tw.roadguard.aegis.model.HsuehshanAdvice
import tw.roadguard.aegis.model.TunnelObservationStatus

class HsuehshanTunnelEngineTest {

    private fun validAdvice(
        direction: String = "S",
        innerSpeed: Int = 80,
        outerSpeed: Int = 65,
        innerMin: Double = 9.7,
        outerMin: Double = 12.0,
        alertEvent: String? = null
    ) = HsuehshanAdvice(
        direction = direction,
        directionLabel = if (direction == "S") "南下 (往宜蘭)" else "北上 (往台北)",
        towards = if (direction == "S") "往宜蘭" else "往台北",
        distanceToEntranceMeters = 1500.0,
        recommendedLane = if (innerSpeed >= outerSpeed) "inner" else "outer",
        recommendedLaneName = if (innerSpeed >= outerSpeed) "內側車道" else "外側車道",
        innerSpeedKmh = innerSpeed,
        outerSpeedKmh = outerSpeed,
        innerTravelMin = innerMin,
        outerTravelMin = outerMin,
        alertEvent = alertEvent,
        isApproachingEntrance = true,
        observationStatus = TunnelObservationStatus.VALID
    )

    @Test
    fun dualThresholdSuppressesMinorDifferenceAndAddsExitInterchangeNote() {
        val engine = HsuehshanTunnelEngine()

        // 1. 速差與時間差不足（32 vs 30 km/h，假設時間差 < 30s 且速差 < 6 且 < 8%）
        val minor = engine.evaluateApproach(
            validAdvice("S", innerSpeed = 32, outerSpeed = 30, innerMin = 24.0, outerMin = 24.3),
            distanceMeters = 1500.0
        )
        assertNotNull(minor)
        assertEquals("", minor!!.recommendedLane)
        assertTrue(minor.speechText.contains("兩線車速相當"))

        // 2. 達標且建議內側 -> 南下加註「若要下頭城請走外側」
        engine.resetApproach()
        val southInner = engine.evaluateApproach(
            validAdvice("S", innerSpeed = 80, outerSpeed = 65, innerMin = 9.7, outerMin = 12.0),
            distanceMeters = 1500.0
        )
        assertNotNull(southInner)
        assertEquals("inner", southInner!!.recommendedLane)
        assertTrue(southInner.speechText.contains("若要下頭城請走外側"))

        // 3. 北上建議內側 -> 加註「若要下坪林請走外側」
        engine.resetApproach()
        val northInner = engine.evaluateApproach(
            validAdvice("N", innerSpeed = 82, outerSpeed = 66, innerMin = 9.5, outerMin = 11.8),
            distanceMeters = 1500.0
        )
        assertEquals("inner", northInner!!.recommendedLane)
        assertTrue(northInner.speechText.contains("若要下坪林請走外側"))
    }

    @Test
    fun confirmStageAppliesHysteresisUnlessReversedSixtySecondsOrIncident() {
        val engine = HsuehshanTunnelEngine()
        val init = engine.evaluateApproach(
            validAdvice("S", innerSpeed = 80, outerSpeed = 65, innerMin = 9.7, outerMin = 12.0),
            distanceMeters = 1500.0
        )
        assertEquals("inner", init!!.recommendedLane)

        // 500m 確認時外側反超但時間差只有 40 秒 (< 60s) -> 維持原建議「內側」不改口
        val confirmHold = engine.evaluateApproach(
            validAdvice("S", innerSpeed = 66, outerSpeed = 74, innerMin = 11.8, outerMin = 11.13),
            distanceMeters = 450.0
        )
        assertEquals("inner", confirmHold!!.recommendedLane)
        assertTrue(confirmHold.speechText.contains("維持內側車道"))

        // 若時間差反轉 >= 60 秒 -> 改口建議外側
        engine.resetApproach()
        engine.evaluateApproach(
            validAdvice("S", innerSpeed = 80, outerSpeed = 65, innerMin = 9.7, outerMin = 12.0),
            distanceMeters = 1500.0
        )
        val confirmSwitch = engine.evaluateApproach(
            validAdvice("S", innerSpeed = 55, outerSpeed = 78, innerMin = 14.1, outerMin = 10.0),
            distanceMeters = 450.0
        )
        assertEquals("outer", confirmSwitch!!.recommendedLane)
        assertTrue(confirmSwitch.speechText.contains("改建議行駛外側車道"))
    }

    @Test
    fun unavailableOrStaleDataFallsBackSafelyWithoutGuessingLane() {
        val engine = HsuehshanTunnelEngine()
        val stale = validAdvice("S").copy(observationStatus = TunnelObservationStatus.STALE)
        val res = engine.evaluateApproach(stale, 1400.0)
        assertNotNull(res)
        assertEquals("", res!!.recommendedLane)
        assertTrue(res.speechText.contains("禁止變換車道"))
    }

    @Test
    fun hybridTunnelPositionBlendsEntryAndVdSpeedAndWidensOnHardBrake() {
        assertEquals(78, HsuehshanTunnelEngine.computeBlendedSpeedKmh(entrySpeedKmh = 90, vdLaneSpeedKmh = 70))
        assertEquals(90, HsuehshanTunnelEngine.computeBlendedSpeedKmh(entrySpeedKmh = 90, vdLaneSpeedKmh = null))

        val engine = HsuehshanTunnelEngine()
        engine.startTunnel("S", entrySpeedKmh = 90, nowMs = 1_000_000L)
        val p1 = engine.stepTunnel(vdLaneSpeedKmh = 70, nowMs = 1_005_000L, hardBrakeDetected = false)!!
        assertEquals(78, p1.blendedSpeedKmh)
        assertTrue(p1.maxPosM >= p1.nominalPosM)
        assertTrue(p1.nominalPosM >= p1.minPosM)

        val spreadBeforeBrake = p1.maxPosM - p1.minPosM
        val p2 = engine.stepTunnel(vdLaneSpeedKmh = 70, nowMs = 1_010_000L, hardBrakeDetected = true)!!
        assertTrue((p2.maxPosM - p2.minPosM) > spreadBeforeBrake + 30.0)
        assertTrue(p2.earliestLegalExitTimeMs > 1_000_000L)
        assertTrue(p2.remainingLegalSeconds > 0)
    }

    @Test
    fun singleSideRecommendationAndInTunnelConstructionAreSupported() {
        val obsMs = java.time.OffsetDateTime.parse("2026-12-09T01:55:00+08:00").toInstant().toEpochMilli()
        val nowMs = java.time.OffsetDateTime.parse("2026-12-09T01:56:00+08:00").toInstant().toEpochMilli()
        val advice = tw.roadguard.aegis.data.HsuehshanTunnelClient.buildAdvice(
            dirKey = "S",
            distanceMeters = 1400.0,
            isApproaching = true,
            dataTimeRaw = "2026-12-09T01:55:00+08:00",
            observationTimeMs = obsMs,
            nowMs = nowMs,
            recLane = "outer",
            recReason = "內側車道暫無即時偵測資料",
            diffKmh = 0,
            isSingleSide = true,
            innerSpeed = null,
            outerSpeed = 94,
            innerMin = null,
            outerMin = 8.3,
            events = listOf(
                tw.roadguard.aegis.data.HsuehshanTunnelClient.ParsedTunnelEvent(
                    direction = "S",
                    inTunnel = true,
                    isConstruction = true,
                    description = "國道五號 南向 15K+191 施工事件-施工維護",
                    blockedLanes = "0"
                )
            )
        )
        assertEquals(TunnelObservationStatus.VALID, advice.observationStatus)
        assertTrue(advice.hasLaneRecommendation)
        assertEquals("outer", advice.recommendedLane)
        assertEquals(94, advice.outerSpeedKmh)
        assertNull(advice.innerSpeedKmh)
        assertNotNull(advice.alertEvent)
        assertTrue(advice.alertEvent!!.contains("內側車道管制"))

        val engine = HsuehshanTunnelEngine()
        val decision = engine.evaluateApproach(advice, 1400.0)
        assertNotNull(decision)
        assertTrue(decision!!.shouldSpeak)
        assertEquals("outer", decision.recommendedLane)
        assertTrue(decision.speechText.contains("外側車道"))
        assertTrue(decision.speechText.contains("內側車道管制"))
    }
}
