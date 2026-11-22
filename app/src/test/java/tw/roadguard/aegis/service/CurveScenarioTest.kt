package tw.roadguard.aegis.service

import org.junit.Assert.*
import org.junit.Test
import tw.roadguard.aegis.model.CameraType
import tw.roadguard.aegis.model.SpeedCamera
import tw.roadguard.aegis.service.CameraLockTracker.EndReason
import tw.roadguard.aegis.service.SyntheticRoad.Segment
import kotlin.math.cos
import kotlin.math.sin

/**
 * 彎道情境（TASK-CURVE-01 / CURVE-03）：移植自 curve_sim_handoff.py 的 9 個情境。
 * 驗收重點：鎖定後不中斷、不誤判通過、只有真的通過才叮咚、不會「轉回來又提醒」。
 * 首次鎖定距離（彎道上 1 km 前就鎖定）要等 TASK-OSM-04 或 TASK-CURVE-02，這裡只記錄不要求。
 */
class CurveScenarioTest {

    private data class Run(
        val name: String,
        val firstLockDistance: Double?,
        val lockSegments: Int,
        val ends: List<Pair<CameraLockTracker.Ended, Double>>,
        val stages: List<Int>,
        val log: List<String>
    ) {
        val passed get() = ends.filter { it.first.reason == EndReason.PASSED }
        fun dump() = (listOf("■ $name") + log).joinToString("\n")
    }

    private fun freewayCam(type: CameraType = CameraType.FIXED) = SpeedCamera(
        "cam", "國道", "", if (type == CameraType.HOTSPOT) "國道一號南下 100K 避車彎" else "國道一號南向100公里",
        "", 0.0, 0.0, if (type == CameraType.HOTSPOT) "南下經常出沒取締" else "往南", 110, type
    )

    private fun localCam(limit: Int) = SpeedCamera("cam", "新北市", "", "台9線北宜公路", "", 0.0, 0.0, "雙向", limit, CameraType.FIXED)

    private fun run(
        name: String, road: SyntheticRoad, cam: SpeedCamera, cx: Double, cy: Double,
        speedKmh: Int, endS: Double, hz: Double = 1.0
    ): Run {
        val tracker = CameraLockTracker()
        val alerts = CameraAlertTracker()
        val fw = CameraLockTracker.isFreewayOrElevated(cam)
        val stepS = speedKmh / 3.6 / hz
        val stepMs = (1000.0 / hz).toLong()
        var s = 0.0; var t = 0L
        var wasLocked = false; var segments = 0; var firstLock: Double? = null
        val ends = ArrayList<Pair<CameraLockTracker.Ended, Double>>()
        val stages = ArrayList<Int>(); val log = ArrayList<String>()
        while (s < minOf(endS, road.length)) {
            val p = road.at(s)
            val (d, rel) = SyntheticRoad.relative(p, cx, cy)
            val obs = CameraLockTracker.Observation.straight(d, rel)
            if (tracker.isLocked(cam.id)) {
                tracker.update(cam.id, obs, speedKmh, fw, CameraAlertPolicy.maxCrossTrackMeters(cam, d), true, t)?.let {
                    ends.add(it to s); log.add("  已行駛 ${s.toInt()}m：結束 ${it.reason}（距 ${d.toInt()}m）")
                }
            }
            val cross = kotlin.math.abs(d * sin(Math.toRadians(rel)))
            if (!tracker.isLocked(cam.id) && tracker.canLock(cam.id, d, t) &&
                CameraLockTracker.inForwardCorridor(cam, d, rel, cross) &&
                d <= CameraAlertPolicy.lockRadiusMeters(cam, speedKmh)
            ) {
                tracker.lock(cam, obs, t)
            }
            val locked = tracker.isLocked(cam.id)
            if (locked && !wasLocked) {
                segments++; if (firstLock == null) firstLock = d
                log.add("  已行駛 ${s.toInt()}m：鎖定並顯示（距 ${d.toInt()}m）")
            }
            if (locked) {
                val st = alerts.update(cam, d, speedKmh)
                if (st != null && st > 0) { stages.add(st); log.add("  已行駛 ${s.toInt()}m：語音第 $st 階段（距 ${d.toInt()}m）") }
            }
            wasLocked = locked
            s += stepS; t += stepMs
        }
        return Run(name, firstLock, segments, ends, stages, log).also { println(it.dump()) }
    }

    private fun onRoad(road: SyntheticRoad, s: Double) = road.at(s).let { it.x to it.y }

    private fun assertCleanPass(r: Run, cameraS: Double, road: SyntheticRoad) {
        assertEquals("${r.name}：只鎖定一次（不中斷、不轉回來又提醒）", 1, r.lockSegments)
        assertEquals("${r.name}：只結束一次", 1, r.ends.size)
        assertEquals("${r.name}：結束原因應為確認通過", EndReason.PASSED, r.ends[0].first.reason)
        assertTrue("${r.name}：通過判定必須在車輛真的越過測速點之後", r.ends[0].second >= cameraS)
        assertTrue("${r.name}：必須播到第二階段", r.stages.contains(2))
        assertEquals("${r.name}：每個階段只播一次", r.stages.distinct(), r.stages)
        assertTrue(road.length > cameraS)
    }

    private val freewayGentle = SyntheticRoad.build(Segment(3000.0, 1000.0, 1))
    private val freewayS = SyntheticRoad.build(Segment(600.0), Segment(400.0, 800.0, -1), Segment(400.0, 800.0, 1), Segment(1500.0))
    private val mountain = SyntheticRoad.build(
        listOf(Segment(300.0)) + (0 until 12).map { Segment(150.0, 120.0, if (it % 2 == 0) 1 else -1) } + listOf(Segment(500.0))
    )
    private val mountainBend = SyntheticRoad.build(Segment(500.0), Segment(350.0, 200.0, 1), Segment(800.0))

    @Test fun freewayGentleCurveFixedCameraNeverInterrupts() {
        val (cx, cy) = onRoad(freewayGentle, 1200.0)
        for (hz in listOf(1.0, 2.0)) {
            val r = run("國道緩彎 R=1000m 固定測速（${hz}Hz）", freewayGentle, freewayCam(), cx, cy, 105, 1350.0, hz)
            assertCleanPass(r, 1200.0, freewayGentle)
        }
    }

    @Test fun freewayGentleCurvePoliceSpotNeverInterrupts() {
        val (cx, cy) = onRoad(freewayGentle, 1200.0)
        val r = run("國道緩彎 R=1000m 警察駐點", freewayGentle, freewayCam(CameraType.HOTSPOT), cx, cy, 105, 1350.0)
        assertCleanPass(r, 1200.0, freewayGentle)
    }

    @Test fun freewaySCurveNeverInterrupts() {
        val (cx, cy) = onRoad(freewayS, 1700.0)
        val r = run("國道 S 彎 R=800m", freewayS, freewayCam(), cx, cy, 100, 1850.0)
        assertCleanPass(r, 1700.0, freewayS)
    }

    @Test fun mountainSerpentineNoFalsePass() {
        val (cx, cy) = onRoad(mountain, 1500.0)
        for (hz in listOf(1.0, 2.0)) {
            val r = run("山路連續彎 R=120m 限 40（${hz}Hz）", mountain, localCam(40), cx, cy, 45, 1650.0, hz)
            assertCleanPass(r, 1500.0, mountain)
        }
    }

    @Test fun mountainBigBendNormal() {
        val (cx, cy) = onRoad(mountainBend, 1000.0)
        val r = run("山路大彎 R=200m", mountainBend, localCam(40), cx, cy, 45, 1150.0)
        assertCleanPass(r, 1000.0, mountainBend)
    }

    @Test fun counterA_leavingByRampReleasesSilently() {
        val main = SyntheticRoad.build(Segment(3000.0))
        val (cx, cy) = onRoad(main, 900.0)
        val ramp = SyntheticRoad.build(Segment(300.0), Segment(400.0, 250.0, 1), Segment(1500.0))
        val r = run("反例 A：鎖定後走匝道離開", ramp, freewayCam(), cx, cy, 90, 1500.0)
        assertEquals(1, r.lockSegments)
        assertTrue("不可響叮咚", r.passed.isEmpty())
        assertEquals(1, r.ends.size)
    }

    @Test fun counterB_parallelRoadReleasesSilentlyAfterPassing() {
        val road = SyntheticRoad.build(Segment(3000.0))
        val r = run("反例 B：60m 外平行道路（已知取捨：會提醒）", road, localCam(60), 60.0, 1500.0, 100, 1700.0)
        assertTrue("不可響叮咚", r.passed.isEmpty())
        assertTrue("最後要靜默解除", r.ends.isNotEmpty())
    }

    @Test fun counterC_otherRoadOutsideCurveNeverChimes() {
        val p = freewayGentle.at(1200.0)
        val cx = p.x - 150.0 * cos(p.headingRad); val cy = p.y + 150.0 * sin(p.headingRad)
        val r = run("反例 C：彎道外側 150m 另一條路", freewayGentle, localCam(60), cx, cy, 105, 1400.0)
        assertTrue("不可響叮咚", r.passed.isEmpty())
        assertTrue("最多鎖定一次", r.lockSegments <= 1)
    }

    @Test fun counterD_oppositeCarriagewayIsOnlyStoppedByDirectionFilter() {
        // 只看幾何：25 m 外的對向車道擋不住，必須靠 GeoUtils.isCameraDirectionCompatible（服務端在鎖定前檢查）。
        val road = SyntheticRoad.build(Segment(3000.0))
        val r = run("反例 D：25m 外對向車道（僅幾何）", road, freewayCam(), -25.0, 1500.0, 100, 1700.0)
        assertEquals(1, r.lockSegments)
    }

    @Test fun releasedCameraIsNotRelockedUnlessApproachingAgain() {
        val cam = localCam(60)
        val tracker = CameraLockTracker()
        tracker.lock(cam, CameraLockTracker.Observation.straight(300.0, 5.0), 0L)
        var t = 0L
        var end: CameraLockTracker.Ended? = null
        var d = 300.0
        while (end == null && t < 60_000L) {
            t += 1000L; d += 40.0
            end = tracker.update(cam.id, CameraLockTracker.Observation.straight(d, 20.0), 60, false, 75.0, true, t)
        }
        assertEquals(EndReason.LEFT_ROUTE, end!!.reason)
        assertFalse("剛解除，距離沒有明顯縮短，不可重新鎖定", tracker.canLock(cam.id, end.distanceMeters - 50.0, t + 1000L))
        assertTrue("迴轉再次接近（縮短 200 m 以上）可以重新鎖定", tracker.canLock(cam.id, end.distanceMeters - 210.0, t + 1000L))
        assertTrue("10 分鐘後可重新鎖定", tracker.canLock(cam.id, end.distanceMeters, t + CameraLockTracker.MEMORY_MS))
        assertEquals(listOf(cam.id), tracker.expireMemory(t + CameraLockTracker.MEMORY_MS))
    }

    @Test fun stoppedAtRedLightDoesNotTimeOutOrRelease() {
        val cam = localCam(50)
        val tracker = CameraLockTracker()
        tracker.lock(cam, CameraLockTracker.Observation.straight(120.0, 3.0), 0L)
        var t = 0L
        while (t < 300_000L) {
            t += 1000L
            // 停車時航向不可靠（夾角亂跳），不可因此解除
            val e = tracker.update(cam.id, CameraLockTracker.Observation.straight(120.0, 150.0), 0, false, 48.0, false, t)
            assertNull("停車等紅燈 ${t / 1000} 秒時不可解除", e)
        }
        assertTrue(tracker.isLocked(cam.id))
    }

    @Test fun movingTimeoutReleasesSilently() {
        val cam = localCam(50)
        val tracker = CameraLockTracker()
        tracker.lock(cam, CameraLockTracker.Observation.straight(400.0, 3.0), 0L)
        var t = 0L; var e: CameraLockTracker.Ended? = null
        while (e == null && t < 400_000L) {
            t += 1000L
            e = tracker.update(cam.id, CameraLockTracker.Observation.straight(400.0, 3.0), 30, false, 75.0, true, t)
        }
        assertEquals(EndReason.TIMEOUT, e!!.reason)
        assertEquals(CameraLockTracker.TIMEOUT_MOVING_MS, t)
    }

    @Test fun missingCameraEndsLock() {
        val cam = localCam(50)
        val tracker = CameraLockTracker()
        tracker.lock(cam, CameraLockTracker.Observation.straight(400.0, 3.0), 0L)
        assertEquals(EndReason.MISSING, tracker.update(cam.id, null, 50, false, 75.0, true, 1000L)!!.reason)
        assertFalse(tracker.isLocked(cam.id))
    }

    @Test fun primaryIsNearestLockedCamera() {
        val tracker = CameraLockTracker()
        val a = localCam(50).copy(id = "A"); val b = localCam(50).copy(id = "B")
        tracker.lock(a, CameraLockTracker.Observation.straight(700.0, 3.0), 0L)
        tracker.lock(b, CameraLockTracker.Observation.straight(300.0, 3.0), 0L)
        assertEquals("B", tracker.primary()!!.camera.id)
    }
}
