package tw.roadguard.aegis.service

import org.junit.Assert.*
import org.junit.Test
import tw.roadguard.aegis.model.CameraType
import tw.roadguard.aegis.model.EventSeverity
import tw.roadguard.aegis.model.GeoUtils
import tw.roadguard.aegis.model.RoadCategory
import tw.roadguard.aegis.model.RoadEvent
import tw.roadguard.aegis.model.SpeedCamera
import tw.roadguard.aegis.model.VoiceAlertMode

class CameraAlertPolicyTest {
    private fun camera(
        type: CameraType = CameraType.FIXED,
        address: String = "國道一號南向306.1公里",
        limit: Int = 110
    ) = SpeedCamera("test", "", "", address, "", 23.16412, 120.23150, "往南", limit, type)

    private fun closure(summary: String) = RoadEvent(
        uid = "ev1", roadName = "國道一號", areaName = "", direction = "",
        lat = 23.164, lng = 120.231, rawComment = summary, voiceSummary = summary,
        severity = EventSeverity.CLOSURE, category = RoadCategory.FREEWAY,
        isCleared = false, isActiveNow = true, scheduleNote = "", happenTime = "", sourceDetail = ""
    )

    @Test fun freewayFixedAndHotspotUseSameThresholdsEvenInTraffic() {
        for (type in listOf(CameraType.FIXED, CameraType.HOTSPOT)) {
            val cam = camera(type)
            for (speed in listOf(0, 25, 110)) {
                val thresholds = CameraAlertPolicy.thresholds(cam, speed)
                assertEquals(1000.0, thresholds.farMeters, 0.0)
                assertEquals(400.0, thresholds.nearMeters, 0.0)
                assertTrue(CameraAlertPolicy.lockRadiusMeters(cam, speed) >= thresholds.farMeters)
            }
        }
    }

    @Test fun localRoadThresholdsStayUnchanged() {
        for ((limit, expected) in listOf(40 to (420.0 to 180.0), 60 to (600.0 to 260.0), 80 to (900.0 to 380.0))) {
            val thresholds = CameraAlertPolicy.thresholds(camera(address = "台1線", limit = limit), 30)
            assertEquals(expected.first, thresholds.farMeters, 0.0)
            assertEquals(expected.second, thresholds.nearMeters, 0.0)
        }
        assertFalse(CameraAlertPolicy.isFreeway(camera(address = "台1線", limit = 100)))
    }

    @Test fun freewayRecognitionUsesRoadDescription() {
        assertTrue(CameraAlertPolicy.isFreeway(camera(address = "中山高速公路南下50公里")))
        assertTrue(CameraAlertPolicy.isFreeway(camera(address = "國3南下100公里")))
        assertFalse(CameraAlertPolicy.isFreeway(camera(address = "中正東路往國道二號方向", limit = 50)))
        assertFalse(CameraAlertPolicy.isFreeway(camera(address = "三商街高速公路口機慢車專用道往南415公尺處", limit = 40)))
    }

    @Test fun onlyRouteConfirmedCameraBypassesLowSpeedExclusion() {
        val cam = camera()
        assertTrue(CameraAlertPolicy.excludeAtLowSpeed(cam, 25, false, false, false, false))
        assertFalse(CameraAlertPolicy.excludeAtLowSpeed(cam, 25, false, false, false, true))
        assertFalse(CameraAlertPolicy.excludeAtLowSpeed(cam, 25, false, false, true, false))
        assertFalse(CameraAlertPolicy.excludeAtLowSpeed(cam, 25, true, false, false, false))
        assertFalse(CameraAlertPolicy.excludeAtLowSpeed(cam, 25, false, true, false, false))
        assertTrue(CameraAlertPolicy.isOnNavigationCorridor(45.0, 55.0))
        assertFalse(CameraAlertPolicy.isOnNavigationCorridor(46.0, 0.0))
        assertFalse(CameraAlertPolicy.isOnNavigationCorridor(0.0, 56.0))
        assertFalse(CameraAlertPolicy.isOnNavigationCorridor(null, null))
    }

    @Test fun navigationDoesNotBypassOppositeDirectionOrParallelRoadFilters() {
        assertFalse(GeoUtils.isCameraDirectionCompatible(0f, camera().address, "往南"))
        assertTrue(GeoUtils.isCameraDirectionCompatible(180f, camera().address, "往南"))
        assertTrue(GeoUtils.crossTrackDistanceMeters(300.0, 20.0) > 48.0)
    }

    @Test fun eachStageAnnouncesOnceAndMovingAwayDoesNotAdvanceStage() {
        for (type in listOf(CameraType.FIXED, CameraType.HOTSPOT)) {
            val cam = camera(type)
            val tracker = CameraAlertTracker()
            assertNull(tracker.update(cam, 1001.0, 80))
            assertEquals(1, tracker.update(cam, 1000.0, 80))
            assertEquals(0, tracker.update(cam, 850.0, 80))
            assertEquals(0, tracker.update(cam, 401.0, 80))
            assertEquals(2, tracker.update(cam, 400.0, 80))
            assertEquals(0, tracker.update(cam, 250.0, 80))
            assertNull(tracker.update(cam, 300.0, 80))
            tracker.clear()
            assertEquals(1, tracker.update(cam, 900.0, 80))
        }
    }

    @Test fun nearStageAlwaysIncludesDistanceAndLimit() {
        for (type in listOf(CameraType.FIXED, CameraType.HOTSPOT)) {
            for (isOver in listOf(false, true)) {
                val text = CameraAlertPolicy.message(camera(type), 2, 400.0, isOver)
                assertTrue(text.contains("400 公尺"))
                assertTrue(text.contains("110"))
            }
        }
    }

    @Test fun distanceFormattingHandlesMetersAndKilometers() {
        assertEquals("前方 850 公尺", CameraAlertPolicy.distanceLabel(850.0))
        assertEquals("前方 1.0 公里", CameraAlertPolicy.distanceLabel(1000.0))
        assertEquals("前方 1.2 公里", CameraAlertPolicy.distanceLabel(1150.0))
        assertEquals("前方 0 公尺", CameraAlertPolicy.distanceLabel(0.0))
    }

    @Test fun mountainHairpinCurveDoesNotTriggerPassPrematurely() {
        assertFalse(CameraAlertPolicy.isCameraPassedByVector(
            currentDist = 120.0,
            relAngleDeg = 85.0,
            minApproachedDist = 110.0,
            isFreewayOrElevated = false
        ))
        assertTrue(CameraAlertPolicy.isCameraPassedByVector(
            currentDist = 10.0,
            relAngleDeg = 145.0,
            minApproachedDist = 8.0,
            isFreewayOrElevated = false
        ))
        assertTrue(CameraAlertPolicy.isCameraPassedByVector(
            currentDist = 30.0,
            relAngleDeg = 150.0,
            minApproachedDist = 25.0,
            isFreewayOrElevated = true
        ))
    }

    @Test fun elevatedRoadIdentificationFiltersSurfaceIntersections() {
        assertTrue(CameraAlertPolicy.isElevatedRoad(camera(address = "市民大道高架東向12K")))
        assertTrue(CameraAlertPolicy.isElevatedRoad(camera(address = "台64線西向18K")))
        assertTrue(CameraAlertPolicy.isElevatedRoad(camera(address = "建國高架南下")))
        assertFalse(CameraAlertPolicy.isElevatedRoad(camera(address = "市民大道四段與延吉街口")))
        assertFalse(CameraAlertPolicy.isElevatedRoad(camera(address = "建國南路二段平面")))
    }

    @Test fun techEnforcementClassificationIdentifiesSpecificViolations() {
        val camRedLight = camera(type = CameraType.TECH, address = "中正路與中山路口(取締闖紅燈)")
        assertEquals(CameraAlertPolicy.TechType.RED_LIGHT, CameraAlertPolicy.parseTechEnforcementType(camRedLight))
        val msgRedLight = CameraAlertPolicy.message(camRedLight, 1, 400.0, false)
        assertTrue(msgRedLight.contains("取締闖紅燈"))

        val camPedestrian = camera(type = CameraType.TECH, address = "博愛路未禮讓行人取締")
        assertEquals(CameraAlertPolicy.TechType.PEDESTRIAN, CameraAlertPolicy.parseTechEnforcementType(camPedestrian))

        val camBus = camera(type = CameraType.TECH, address = "信義路公車專用道")
        assertEquals(CameraAlertPolicy.TechType.SPECIAL_LANE, CameraAlertPolicy.parseTechEnforcementType(camBus))
    }

    @Test fun arbitratorOverspeedForcesEmergencyPriority() {
        val cam = camera(limit = 100)
        val event = closure("施工封閉")
        val input = ArbitrationInput(
            currentSpeedKmh = 115,
            speedLimitKmh = 100,
            distanceToCameraMeters = 300.0,
            nearestCamera = cam,
            activeRoadEvent = event,
            isInCall = false,
            inCallAlertMode = InCallAlertMode.MUTE_VISUAL
        )
        val output = AlertArbitrator.arbitrate(input)
        assertEquals(AlertPriority.EMERGENCY_OVERSPEED, output.priority)
        assertTrue("超速時必須強制清空佇列", output.isFlushQueue)
        assertTrue("超速時必須發出緊急音", output.isUrgentTone)
        assertTrue("語音文字應包含超速警示", output.speechText?.contains("已超速") == true)
    }

    @Test fun arbitratorNormalSpeedFusesCameraAndEvent() {
        val cam = camera(limit = 100)
        val event = closure("道路施工封閉")
        val input = ArbitrationInput(
            currentSpeedKmh = 90,
            speedLimitKmh = 100,
            distanceToCameraMeters = 300.0,
            nearestCamera = cam,
            activeRoadEvent = event,
            isInCall = false,
            inCallAlertMode = InCallAlertMode.MUTE_VISUAL
        )
        val output = AlertArbitrator.arbitrate(input)
        assertEquals(AlertPriority.TECH_CAMERA, output.priority)
        assertFalse(output.isFlushQueue)
        assertTrue("應智慧融合道路封閉提示", output.speechText?.contains("道路封閉") == true)
        assertTrue(output.speechText?.contains("測速照相") == true)
    }

    @Test fun arbitratorInCallMuteVisualMode() {
        val cam = camera(limit = 100)
        val input = ArbitrationInput(
            currentSpeedKmh = 90,
            speedLimitKmh = 100,
            distanceToCameraMeters = 300.0,
            nearestCamera = cam,
            isInCall = true,
            inCallAlertMode = InCallAlertMode.MUTE_VISUAL
        )
        val output = AlertArbitrator.arbitrate(input)
        assertFalse("通話靜音模式下禁止語音播報", output.isVoiceAllowed)
        assertTrue("通話靜音模式下必須啟用視覺閃爍", output.isVisualFlashRequired)
        assertNull(output.speechText)
    }
    @Test fun freewayPoliceHotspotIdentificationAndCorridorLimits() {
        val freewayHotspot = SpeedCamera(
            id = "hp-1", city = "臺中市", region = "后里區",
            address = "國道一號南下 158.6K 大安溪橋南端避車彎【經常出沒移動式測速】",
            dept = "國道公路警察局", lat = 24.3312, lng = 120.7185, directText = "南下經常出沒取締",
            speedLimit = 110, type = CameraType.HOTSPOT
        )
        assertTrue(CameraAlertPolicy.isFreeway(freewayHotspot))
        assertTrue(CameraAlertPolicy.isFreewayPoliceHotspot(freewayHotspot))
        assertEquals(35.0, CameraAlertPolicy.maxCrossTrackMeters(freewayHotspot, 800.0), 0.0)

        val regularCamera = camera(type = CameraType.FIXED)
        assertFalse(CameraAlertPolicy.isFreewayPoliceHotspot(regularCamera))
        assertEquals(105.0, CameraAlertPolicy.maxCrossTrackMeters(regularCamera, 800.0), 0.0)
    }

    @Test fun arbitratorFreewayPoliceHotspotOverspeedAndNormal() {
        val freewayHotspot = SpeedCamera(
            id = "hp-1", city = "臺中市", region = "后里區",
            address = "國道一號南下 158.6K 避車彎",
            dept = "國道公路警察局", lat = 24.3312, lng = 120.7185, directText = "南下經常出沒取締",
            speedLimit = 110, type = CameraType.HOTSPOT
        )
        // 超速 120 km/h (速限 110)
        val inputOver = ArbitrationInput(
            currentSpeedKmh = 120,
            speedLimitKmh = 110,
            distanceToCameraMeters = 400.0,
            nearestCamera = freewayHotspot,
            isInCall = false
        )
        val outOver = AlertArbitrator.arbitrate(inputOver)
        assertEquals(AlertPriority.EMERGENCY_OVERSPEED, outOver.priority)
        assertTrue(outOver.isUrgentTone)
        assertTrue(outOver.isFlushQueue)
        assertTrue(outOver.speechText?.contains("警察駐點") == true)
        assertTrue(outOver.speechText?.contains("已超速") == true)

        // 未超速 100 km/h
        val inputNormal = ArbitrationInput(
            currentSpeedKmh = 100,
            speedLimitKmh = 110,
            distanceToCameraMeters = 800.0,
            nearestCamera = freewayHotspot,
            isInCall = false
        )
        val outNormal = AlertArbitrator.arbitrate(inputNormal)
        assertEquals(AlertPriority.TECH_CAMERA, outNormal.priority)
        assertFalse(outNormal.isUrgentTone)
        assertFalse(outNormal.isFlushQueue)
        assertTrue(outNormal.speechText?.contains("注意") == true)
        assertTrue(outNormal.speechText?.contains("警察駐點") == true)
    }

    private fun freewayPoliceSpot(limit: Int = 110) = SpeedCamera(
        "hot-1", "臺中市", "后里區", "國道一號南下 158.6K 大安溪橋南端避車彎【經常出沒移動式測速】",
        "內政部警政署國道公路警察局", 24.3312, 120.7185, "南下經常出沒取締", limit, CameraType.HOTSPOT
    )

    @Test fun freewayPoliceSpotStagesUseDistinctWording() {
        val cam = freewayPoliceSpot()
        assertEquals(
            "注意，前方 1 公里，國道警察經常駐點，速限 110。",
            CameraAlertPolicy.message(cam, 1, 1000.0, false)
        )
        assertEquals(
            "注意，前方 950 公尺，國道警察經常駐點，速限 110。",
            CameraAlertPolicy.message(cam, 1, 970.0, false)
        )
        assertEquals(
            "接近警察駐點，前方 400 公尺，速限 110。",
            CameraAlertPolicy.message(cam, 2, 420.0, false)
        )
        assertNotEquals(CameraAlertPolicy.message(cam, 1, 400.0, false), CameraAlertPolicy.message(cam, 2, 400.0, false))
    }

    @Test fun freewayPoliceSpotOverspeedWordingAtEitherStage() {
        val cam = freewayPoliceSpot()
        val expected = "警告！您已超速，前方 400 公尺警察駐點，速限 110，請立即減速！"
        assertEquals(expected, CameraAlertPolicy.message(cam, 1, 400.0, true))
        assertEquals(expected, CameraAlertPolicy.message(cam, 2, 400.0, true))
        assertEquals(
            "警告！您已超速，前方 1.5 公里警察駐點，速限 110，請立即減速！",
            CameraAlertPolicy.message(cam, 1, 1520.0, true)
        )
    }

    @Test fun freewayPoliceSpotWithoutLimitOmitsLimit() {
        val cam = freewayPoliceSpot(limit = 0)
        assertEquals("接近警察駐點，前方 400 公尺。", CameraAlertPolicy.message(cam, 2, 400.0, false))
    }

    @Test fun arbitratorPoliceSpotDisplayAndInCallWording() {
        val cam = freewayPoliceSpot()
        val normal = AlertArbitrator.arbitrate(ArbitrationInput(100, 110, 800.0, cam))
        assertTrue(normal.displayMessage.contains("警察駐點"))
        val over = AlertArbitrator.arbitrate(ArbitrationInput(125, 110, 400.0, cam))
        assertTrue(over.displayMessage.contains("警察駐點"))
        val inCall = AlertArbitrator.arbitrate(ArbitrationInput(100, 110, 800.0, cam, isInCall = true))
        assertEquals("通話中視覺警示：前方警察駐點", inCall.displayMessage)
        val inCallOver = AlertArbitrator.arbitrate(ArbitrationInput(125, 110, 400.0, cam, isInCall = true))
        assertEquals("通話中視覺警示：⚠️ 警察駐點超速！", inCallOver.displayMessage)
        for (out in listOf(normal, over, inCall, inCallOver)) {
            assertFalse(out.displayMessage.contains("警車"))
            assertFalse(out.speechText?.contains("警車") == true)
        }
    }

    @Test fun singleGpsJitterDoesNotSuppressAlerts() {
        val cam = camera()
        val tracker = CameraAlertTracker()
        assertEquals(1, tracker.update(cam, 520.0, 100))
        assertEquals(0, tracker.update(cam, 510.0, 100))
        assertEquals("單次 +10 m 抖動不可略過（舊版 +6 m 就整次略過）", 0, tracker.update(cam, 520.0, 100))
        assertEquals(0, tracker.update(cam, 505.0, 100))
        assertEquals(2, tracker.update(cam, 395.0, 100))
    }

    @Test fun movingAwayIsDetectedByTrend() {
        val cam = camera()
        val tracker = CameraAlertTracker()
        assertEquals(2, tracker.update(cam, 300.0, 100))
        assertEquals(0, tracker.update(cam, 302.0, 100))
        assertEquals(0, tracker.update(cam, 304.0, 100))
        assertNull("連續 3 次變大才略過", tracker.update(cam, 306.0, 100))
        val t2 = CameraAlertTracker()
        assertEquals(2, t2.update(cam, 300.0, 100))
        assertNull("比最近距離多 30 m 以上就略過", t2.update(cam, 331.0, 100))
    }

    @Test fun forgetAllowsCameraToBeAnnouncedAgain() {
        val cam = camera()
        val tracker = CameraAlertTracker()
        assertEquals(1, tracker.update(cam, 900.0, 100))
        assertEquals(2, tracker.update(cam, 380.0, 100))
        assertEquals(0, tracker.update(cam, 350.0, 100))
        tracker.forget(cam.id)
        assertEquals(1, tracker.update(cam, 950.0, 100))
        assertEquals(2, tracker.update(cam, 390.0, 100))
    }

    @Test fun combinedMessageCoversSameLimitDifferentLimitOverspeedAndMarksSecondStage1() {
        val camA = camera(CameraType.FIXED, "國道一號南向100公里", 100).copy(id = "C-00000001")
        val camB = camera(CameraType.HOTSPOT, "國道一號南下100.7K避車彎", 100).copy(id = "C-00000002")
        val groupA100 = tw.roadguard.aegis.model.CameraAlertGroup(camA, listOf(camA.id), 400.0, 0.0, 100, "固定測速")
        val groupB100 = tw.roadguard.aegis.model.CameraAlertGroup(camB, listOf(camB.id), 700.0, 0.0, 100, "警察駐點")

        // 1. 速限相同句型
        assertEquals(
            "注意，前方連續兩處取締，速限 100：400 公尺固定測速，700 公尺警察駐點。",
            CameraAlertPolicy.combinedMessage(groupA100, groupB100, isOver = false)
        )

        // 2. 速限不同句型
        val groupA110 = groupA100.copy(speedLimit = 110)
        val groupB90 = groupB100.copy(speedLimit = 90)
        assertEquals(
            "注意，前方連續兩處取締：400 公尺固定測速，速限 110；700 公尺警察駐點，速限 90。",
            CameraAlertPolicy.combinedMessage(groupA110, groupB90, isOver = false)
        )

        // 3. 超速句型
        assertEquals(
            "警告！您已超速，前方連續兩處取締，速限 100：400 公尺固定測速，700 公尺警察駐點。",
            CameraAlertPolicy.combinedMessage(groupA100, groupB100, isOver = true)
        )

        // 4. 第二組標記已播第一階段後，不重複播報第一階段，進入第二階段才播報 stage 2
        val tracker = CameraAlertTracker()
        tracker.markStage1Announced(camB.id, 700.0)
        assertEquals(0, tracker.update(camB, 600.0, 100))
        assertEquals(2, tracker.update(camB, 380.0, 100))
    }

    @Test fun voiceAlertModesResolveActionsCorrectly() {
        val fixedCam = camera(CameraType.FIXED, "國道一號南向100公里", 100)
        val techCam = camera(CameraType.TECH, "中正路闖紅燈科技執法", 50)
        val fullMsg = "完整測試語音"

        // CONCISE 模式：測速類未超速第1次只響提示音、第2次靜默；超速播「請減速！」
        val c1 = CameraAlertPolicy.resolveVoiceAction(VoiceAlertMode.CONCISE, fixedCam, 1, 800.0, false, fullMsg)
        assertTrue(c1.playTone)
        assertNull(c1.speechText)

        val c2 = CameraAlertPolicy.resolveVoiceAction(VoiceAlertMode.CONCISE, fixedCam, 2, 300.0, false, fullMsg)
        assertFalse(c2.playTone)
        assertNull(c2.speechText)

        val cOver = CameraAlertPolicy.resolveVoiceAction(VoiceAlertMode.CONCISE, fixedCam, 2, 300.0, true, fullMsg)
        assertTrue(cOver.playTone)
        assertTrue(cOver.urgentTone)
        assertEquals("請減速！", cOver.speechText)

        // CONCISE 模式：闖紅燈與科技執法即使未超速仍播簡短語音
        val techAction = CameraAlertPolicy.resolveVoiceAction(VoiceAlertMode.CONCISE, techCam, 1, 300.0, false, fullMsg)
        assertTrue(techAction.playTone)
        assertNotNull(techAction.speechText)
        assertTrue(techAction.speechText!!.contains("闖紅燈"))

        // FULL 模式：一律播完整語音
        val fullAction = CameraAlertPolicy.resolveVoiceAction(VoiceAlertMode.FULL, fixedCam, 1, 800.0, false, fullMsg)
        assertTrue(fullAction.playTone)
        assertEquals(fullMsg, fullAction.speechText)

        // BEEP_ONLY 模式：僅提示音，不播語音
        val beepAction = CameraAlertPolicy.resolveVoiceAction(VoiceAlertMode.BEEP_ONLY, techCam, 1, 300.0, true, fullMsg)
        assertTrue(beepAction.playTone)
        assertTrue(beepAction.urgentTone)
        assertNull(beepAction.speechText)
    }

    @Test fun overspeedDebouncerRequiresThreeConsecutiveSecondsAndResetsImmediately() {
        val debouncer = OverspeedDebouncer(3_000L)
        assertFalse(debouncer.update(true, 1_000L))
        assertFalse(debouncer.update(true, 3_500L))
        assertTrue(debouncer.update(true, 4_000L))
        // 降速立即重置
        assertFalse(debouncer.update(false, 4_500L))
        // 重新超速需再等 3 秒
        assertFalse(debouncer.update(true, 5_000L))
        assertTrue(debouncer.update(true, 8_000L))
        // 模擬模式可即時觸發
        debouncer.reset()
        assertTrue(debouncer.update(true, 9_000L, immediate = true))
    }

    @Test fun lockTrackerRespectsTenMinutesAndTwoKmCooldown() {
        val tracker = CameraLockTracker()
        val cam = camera(CameraType.FIXED, "國道一號南向100公里", 100).copy(id = "C-COOLDOWN")
        tracker.lock(cam, CameraLockTracker.Observation.straight(100.0, 0.0), 0L)
        assertNull(tracker.update(cam.id, CameraLockTracker.Observation.straight(5.0, 0.0), 80, true, 48.0, true, 5_000L))
        assertNull(tracker.update(cam.id, CameraLockTracker.Observation.straight(15.0, 150.0), 80, true, 48.0, true, 7_000L))
        val ended = tracker.update(cam.id, CameraLockTracker.Observation.straight(25.0, 150.0), 80, true, 48.0, true, 10_000L)
        assertEquals(CameraLockTracker.EndReason.PASSED, ended?.reason)

        // 10 分鐘內且距離 < 2 公里（未迴轉縮短 200m）不可再鎖定
        assertFalse(tracker.canLock(cam.id, 100.0, 100_000L))
        // 離開 >= 2000 公尺解除冷卻
        assertTrue(tracker.canLock(cam.id, 2_000.0, 100_000L))
        // 滿 10 分鐘解除冷卻
        assertTrue(tracker.canLock(cam.id, 100.0, 10_000L + CameraLockTracker.MEMORY_MS))
    }
}
