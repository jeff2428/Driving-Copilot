package tw.roadguard.aegis.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tw.roadguard.aegis.data.FreewayTunnelRegistry
import tw.roadguard.aegis.data.FreewayTunnelRepository
import tw.roadguard.aegis.model.EventSeverity
import tw.roadguard.aegis.model.HsuehshanAdvice
import tw.roadguard.aegis.model.RadarSnapshot
import tw.roadguard.aegis.model.RoadCategory
import tw.roadguard.aegis.model.RoadEvent
import tw.roadguard.aegis.model.RoadEventsSyncState
import tw.roadguard.aegis.model.TunnelObservationStatus

class FreewayTunnelAndSyncTest {

    @Test
    fun registryContainsTenTunnelsAndMatchesApproachingHeading() {
        assertEquals(10, FreewayTunnelRegistry.ALL_TUNNELS.size)

        // 逼近彭山隧道南下洞口（約 1 km 前，航向 130°）
        val match = FreewayTunnelRegistry.findApproaching(
            lat = 24.9830,
            lng = 121.6550,
            bearingDeg = 130f,
            maxDistMeters = 2_200.0
        )
        assertNotNull(match)
        assertEquals("pengshan", match!!.tunnel.id)
        assertEquals("S", match.entrance.direction)

        // 相反方向不應觸發
        val wrongDir = FreewayTunnelRegistry.findApproaching(
            lat = 24.9830,
            lng = 121.6550,
            bearingDeg = 310f,
            maxDistMeters = 2_200.0
        )
        assertNull(wrongDir)
    }

    @Test
    fun registryNearestWithinRespects15KmCollapseThreshold() {
        // 台中市西屯區距離最近國道隧道超過 15 公里 → 應回傳 null（看板自動收合）
        val far = FreewayTunnelRegistry.findNearestWithin(24.1605, 120.6311, 15_000.0)
        assertNull(far)

        // 靠近木柵隧道（約 2 公里內）→ 自動展開該隧道
        val near = FreewayTunnelRegistry.findNearestWithin(25.0180, 121.6000, 15_000.0)
        assertNotNull(near)
        assertTrue(near!!.tunnel.id == "muzha" || near.tunnel.id == "fude")
    }

    @Test
    fun repositoryParsesThreeLaneVdAndRecommendsFastestMiddleLane() {
        val sampleXml = """
            <VDLiveList>
              <VDLive>
                <VDID>VD-N3-S-17.200-M-LOOP</VDID>
                <LinkFlows><LinkFlow><Lanes>
                  <Lane><LaneID>0</LaneID><Speed>68</Speed></Lane>
                  <Lane><LaneID>1</LaneID><Speed>86</Speed></Lane>
                  <Lane><LaneID>2</LaneID><Speed>72</Speed></Lane>
                </Lanes></LinkFlow></LinkFlows>
              </VDLive>
            </VDLiveList>
        """.trimIndent()

        val repo = FreewayTunnelRepository(vdFetcher = { sampleXml })
        assertTrue(repo.refreshVdSync(force = true, nowMs = 1_700_000_000_000L))

        val advice = repo.getAdvice("fude", "S", distanceMeters = 1200.0, isApproaching = true)
        assertNotNull(advice)
        assertEquals(TunnelObservationStatus.VALID, advice!!.observationStatus)
        assertEquals("middle", advice.recommendedLane)
        assertEquals("中線車道", advice.recommendedLaneName)
        assertEquals(86, advice.middleSpeedKmh)
        assertTrue(advice.hasLaneRecommendation)
    }

    @Test
    fun repositoryNeverGuessesLaneWhenVdUnavailableAndNoIncident() {
        val repo = FreewayTunnelRepository(vdFetcher = { null })
        val advice = repo.getAdvice("pengshan", "S", distanceMeters = 1200.0, isApproaching = true)
        assertNotNull(advice)
        assertEquals(TunnelObservationStatus.UNAVAILABLE, advice!!.observationStatus)
        assertFalse(advice.hasLaneRecommendation)
        assertEquals("", advice.recommendedLane)
    }

    @Test
    fun repositoryAvoidsBlockedLaneFromPbsRoadEventWithoutVd() {
        val repo = FreewayTunnelRepository(vdFetcher = { null })
        val workEvent = RoadEvent(
            uid = "PBS-TEST-1",
            roadName = "國道3號",
            areaName = "台北",
            direction = "南下",
            lat = 25.0320,
            lng = 121.6100,
            rawComment = "福德隧道內側車道施工封閉，請提早變換車道",
            voiceSummary = "福德隧道內側車道施工",
            severity = EventSeverity.CONSTRUCTION,
            category = RoadCategory.FREEWAY,
            isCleared = false,
            isActiveNow = true,
            scheduleNote = "",
            happenTime = "10:30",
            sourceDetail = "警廣"
        )
        val advice = repo.getAdvice(
            tunnelId = "fude",
            direction = "S",
            distanceMeters = 1300.0,
            isApproaching = true,
            roadEvents = listOf(workEvent)
        )
        assertNotNull(advice)
        assertEquals(TunnelObservationStatus.VALID, advice!!.observationStatus)
        assertTrue(advice.hasLaneRecommendation)
        assertTrue(advice.recommendedLane == "middle" || advice.recommendedLane == "outer")
        assertNotNull(advice.alertEvent)
    }

    @Test
    fun engineAndOverlaySupportGeneralThreeLaneFreewayTunnel() {
        val engine = HsuehshanTunnelEngine()
        val advice = HsuehshanAdvice(
            direction = "S",
            directionLabel = "福德隧道南下",
            towards = "木柵・新店",
            distanceToEntranceMeters = 1400.0,
            recommendedLane = "middle",
            recommendedLaneName = "中線車道",
            recommendedLaneSide = "中間",
            reason = "中線車道較快 14 km/h (86 km/h)",
            diffKmh = 14,
            innerSpeedKmh = 68,
            middleSpeedKmh = 86,
            outerSpeedKmh = 72,
            isApproachingEntrance = true,
            observationStatus = TunnelObservationStatus.VALID,
            tunnelId = "fude",
            tunnelName = "福德隧道",
            laneCount = 3,
            prohibitsLaneChange = false,
            dataSourceLabel = "高公局 VD Live"
        )

        val d1 = engine.evaluateApproach(advice, 1400.0)
        assertNotNull(d1)
        assertTrue(d1!!.shouldSpeak)
        assertEquals("middle", d1.recommendedLane)
        assertTrue(d1.speechText.contains("福德隧道南下"))
        assertTrue(d1.speechText.contains("中線車道"))
        assertFalse(d1.speechText.contains("禁止變換車道"))

        val snap = RadarSnapshot(
            speedKmh = 82,
            hasLocationFix = true,
            hasMeasuredSpeed = true,
            tunnelLaneAdvice = advice,
            roadEventsSyncState = RoadEventsSyncState.FRESH,
            roadEventsUpdatedClock = "14:25"
        )
        val cfg = OverlayStateEvaluator.evaluate(snap, null)
        assertEquals(OverlayMode.ALERT, cfg.mode)
        assertEquals("建議走中線車道 (86km/h)", cfg.cameraTitleText)
        assertTrue(cfg.roadAlertText!!.contains("距福德隧道洞口 1400m"))
    }

    @Test
    fun thbRoadworksDeduplicatesSameRoadWithin300MetersAndKeepsUpcoming() {
        val thbActive = RoadEvent(
            uid = "THB-82221",
            roadName = "台20線",
            areaName = "",
            direction = "雙向",
            lat = 23.07836,
            lng = 120.53489,
            rawComment = "台20線雙向48K+300施工，單線雙向管制",
            voiceSummary = "台20線 雙向 道路封閉管制",
            severity = EventSeverity.CLOSURE,
            category = RoadCategory.EXPRESSWAY,
            isCleared = false,
            isActiveNow = true,
            scheduleNote = "公路局即時施工中",
            happenTime = "10:23",
            sourceDetail = "公路局 168"
        )
        val thbUpcoming = thbActive.copy(
            uid = "THB-82222",
            roadName = "台61線",
            lat = 24.9000,
            lng = 120.9900,
            isActiveNow = false,
            scheduleNote = "即將施工 12:00"
        )
        // 同道路（臺20線）、距離約 110m (< 300m) → 應去重保留 THB
        val pbsDup = thbActive.copy(
            uid = "PBS-1",
            roadName = "臺20線",
            lat = 23.07936,
            lng = 120.53489,
            severity = EventSeverity.CONSTRUCTION,
            sourceDetail = "警廣"
        )
        // 同道路但相距 > 1km → 保留
        val pbsFar = pbsDup.copy(
            uid = "PBS-2",
            lat = 23.09500,
            lng = 120.53489
        )

        val merged = tw.roadguard.aegis.data.TaiwanOpenDataRepository.mergeRoadEventsWithThbDedupe(
            pbsEvents = listOf(pbsDup, pbsFar),
            thbEvents = listOf(thbActive, thbUpcoming)
        )
        assertEquals(3, merged.size)
        assertTrue(merged.any { it.uid == "THB-82221" })
        assertTrue(merged.any { it.uid == "THB-82222" && !it.isActiveNow && it.scheduleNote == "即將施工 12:00" })
        assertTrue(merged.any { it.uid == "PBS-2" })
        assertFalse(merged.any { it.uid == "PBS-1" })
    }
}
