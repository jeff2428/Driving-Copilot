package tw.roadguard.aegis.service

import org.junit.Assert.*
import org.junit.Test
import tw.roadguard.aegis.data.ApproachPathRepository
import tw.roadguard.aegis.data.ApproachPathRepository.ApproachPath
import tw.roadguard.aegis.data.ApproachPathRepository.ApproachPathIndex
import tw.roadguard.aegis.model.CameraType
import tw.roadguard.aegis.model.SpeedCamera
import tw.roadguard.aegis.service.CameraLockTracker.EndReason
import tw.roadguard.aegis.service.SyntheticRoad.Segment
import kotlin.math.abs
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

    // ========================================================================
    // TASK-OSM-04：以 OpenStreetMap 接近路段重跑第 11 節 9 個情境
    // ========================================================================

    private val baseLat = 25.00000
    private val baseLng = 121.50000
    private val metersPerDegLat = 111194.9266
    private val metersPerDegLng = metersPerDegLat * cos(Math.toRadians(baseLat))

    private fun xyToLatLng(x: Double, y: Double): Pair<Double, Double> =
        (baseLat + y / metersPerDegLat) to (baseLng + x / metersPerDegLng)

    private fun buildSyntheticApproachPath(
        cameraKey: String,
        road: SyntheticRoad,
        cameraS: Double,
        upstreamLengthM: Double = 1300.0,
        offsetX: Double = 0.0,
        offsetY: Double = 0.0,
        reverseDirection: Boolean = false
    ): ApproachPath {
        val startS = (cameraS - upstreamLengthM).coerceAtLeast(0.0)
        val step = 20.0
        val sValues = ArrayList<Double>()
        var cur = startS
        while (cur < cameraS) {
            sValues.add(cur)
            cur += step
        }
        sValues.add(cameraS)
        val orderedS = if (reverseDirection) sValues.reversed() else sValues
        val latLngPts = orderedS.map { s ->
            val p = road.at(s)
            xyToLatLng(p.x + offsetX, p.y + offsetY)
        }
        return ApproachPathRepository.createApproachPath(
            cameraKey = cameraKey,
            travelBearing = if (reverseDirection) 180 else 0,
            roadClass = "motorway",
            roadRef = "合成道路",
            isBridge = false,
            lengthM = (cameraS - startS).toInt(),
            snapDistM = 0.5,
            points = latLngPts
        )
    }

    private data class OsmRunResult(
        val run: Run,
        val maxAlongDistanceErrorMeters: Double
    )

    private fun runWithApproachPath(
        name: String,
        vehicleRoad: SyntheticRoad,
        cam: SpeedCamera,
        index: ApproachPathIndex,
        cameraSOnVehicleRoad: Double?,
        speedKmh: Int,
        endS: Double,
        hz: Double = 1.0
    ): OsmRunResult {
        val tracker = CameraLockTracker()
        val alerts = CameraAlertTracker()
        val stepS = speedKmh / 3.6 / hz
        val stepMs = (1000.0 / hz).toLong()
        var s = 0.0
        var t = 0L
        var wasLocked = false
        var segments = 0
        var firstLock: Double? = null
        var maxDistErr = 0.0
        val ends = ArrayList<Pair<CameraLockTracker.Ended, Double>>()
        val stages = ArrayList<Int>()
        val log = ArrayList<String>()

        while (s < minOf(endS, vehicleRoad.length)) {
            val p = vehicleRoad.at(s)
            val (lat, lng) = xyToLatLng(p.x, p.y)
            val bearingDeg = (((Math.toDegrees(p.headingRad) % 360.0) + 360.0) % 360.0).toFloat()

            if (tracker.isLocked(cam.id)) {
                val lockedPath = tracker.lockOf(cam.id)?.matchedPath
                if (lockedPath != null) {
                    val status = PathMatcher.evaluatePath(lockedPath, lat, lng, bearingDeg, speedKmh, 0f)
                    tracker.updateOnPath(cam.id, status, speedKmh, t)?.let {
                        ends.add(it to s)
                        log.add("  [OSM] 已行駛 ${s.toInt()}m：結束 ${it.reason}（剩餘 ${it.distanceMeters.toInt()}m）")
                    }
                }
            }

            if (!tracker.isLocked(cam.id)) {
                val matches = PathMatcher.findCandidateMatches(index, lat, lng, bearingDeg, speedKmh, 0f)
                val match = matches.firstOrNull { it.cameraKey == cam.id }
                if (match != null &&
                    tracker.canLock(cam.id, match.remainingAlongRoadMeters, t) &&
                    match.remainingAlongRoadMeters <= CameraAlertPolicy.lockRadiusMeters(cam, speedKmh)
                ) {
                    tracker.lockOnPath(cam, match, t)
                }
            }

            val lock = tracker.lockOf(cam.id)
            val locked = lock != null
            if (locked && !wasLocked) {
                segments++
                if (firstLock == null) firstLock = lock!!.lastDistanceMeters
                log.add("  [OSM] 已行駛 ${s.toInt()}m：鎖定（沿路剩餘 ${lock!!.lastDistanceMeters.toInt()}m）")
            }
            if (locked && cameraSOnVehicleRoad != null && s <= cameraSOnVehicleRoad) {
                val trueRemaining = cameraSOnVehicleRoad - s
                val err = abs(lock!!.lastDistanceMeters - trueRemaining)
                maxDistErr = maxOf(maxDistErr, err)
            }
            if (locked) {
                val st = alerts.update(cam, lock!!.lastDistanceMeters, speedKmh)
                if (st != null && st > 0) {
                    stages.add(st)
                    log.add("  [OSM] 已行駛 ${s.toInt()}m：語音第 $st 階段（沿路剩餘 ${lock.lastDistanceMeters.toInt()}m）")
                }
            }
            wasLocked = locked
            s += stepS
            t += stepMs
        }
        val runObj = Run(name, firstLock, segments, ends, stages, log).also { println(it.dump()) }
        return OsmRunResult(runObj, maxDistErr)
    }

    @Test fun osmAllNineScenarios_curveDistanceAccurateAndParallelOrOppositeNeverAlerts() {
        // 1 & 2. 國道緩彎 R=1000m（固定測速 & 警察駐點）：應在 ~1,050m 處即鎖定，沿路距離誤差 <= 10m
        for (type in listOf(CameraType.FIXED, CameraType.HOTSPOT)) {
            val cam = freewayCam(type).copy(id = "C-ef2d93a7")
            val path = buildSyntheticApproachPath(cam.id, freewayGentle, 1200.0, 1300.0)
            val idx = ApproachPathRepository.buildIndexFromPaths(listOf(path))
            val res = runWithApproachPath("OSM 國道緩彎 R=1000m ($type)", freewayGentle, cam, idx, 1200.0, 105, 1350.0)
            assertCleanPass(res.run, 1200.0, freewayGentle)
            assertTrue("國道緩彎應於 1,000m 前後即提早鎖定 (實際 ${res.run.firstLockDistance})", res.run.firstLockDistance!! >= 1000.0)
            assertTrue("必播第一與第二階段", res.run.stages == listOf(1, 2))
            assertTrue("沿路剩餘距離誤差應 <= 10m (實際 ${res.maxAlongDistanceErrorMeters}m)", res.maxAlongDistanceErrorMeters <= 10.0)
        }

        // 3. 國道 S 彎 R=800m
        run {
            val cam = freewayCam().copy(id = "C-36f73f35")
            val path = buildSyntheticApproachPath(cam.id, freewayS, 1700.0, 1300.0)
            val idx = ApproachPathRepository.buildIndexFromPaths(listOf(path))
            val res = runWithApproachPath("OSM 國道 S 彎 R=800m", freewayS, cam, idx, 1700.0, 100, 1850.0)
            assertCleanPass(res.run, 1700.0, freewayS)
            assertTrue("沿路剩餘距離誤差應 <= 10m (實際 ${res.maxAlongDistanceErrorMeters}m)", res.maxAlongDistanceErrorMeters <= 10.0)
        }

        // 4. 山路連續彎 R=120m 限 40
        run {
            val cam = localCam(40).copy(id = "C-f5ce5ded")
            val path = buildSyntheticApproachPath(cam.id, mountain, 1500.0, 720.0)
            val idx = ApproachPathRepository.buildIndexFromPaths(listOf(path))
            val res = runWithApproachPath("OSM 山路連續彎 R=120m 限 40", mountain, cam, idx, 1500.0, 45, 1650.0)
            assertCleanPass(res.run, 1500.0, mountain)
            assertTrue("沿路剩餘距離誤差應 <= 10m (實際 ${res.maxAlongDistanceErrorMeters}m)", res.maxAlongDistanceErrorMeters <= 10.0)
        }

        // 5. 山路大彎 R=200m
        run {
            val cam = localCam(40).copy(id = "C-64df0687")
            val path = buildSyntheticApproachPath(cam.id, mountainBend, 1000.0, 720.0)
            val idx = ApproachPathRepository.buildIndexFromPaths(listOf(path))
            val res = runWithApproachPath("OSM 山路大彎 R=200m", mountainBend, cam, idx, 1000.0, 45, 1150.0)
            assertCleanPass(res.run, 1000.0, mountainBend)
            assertTrue("沿路剩餘距離誤差應 <= 10m (實際 ${res.maxAlongDistanceErrorMeters}m)", res.maxAlongDistanceErrorMeters <= 10.0)
        }

        // 6. 反例 A：鎖定後走匝道離開 -> 靜默解除，不響叮咚
        run {
            val main = SyntheticRoad.build(Segment(3000.0))
            val ramp = SyntheticRoad.build(Segment(300.0), Segment(400.0, 250.0, 1), Segment(1500.0))
            val cam = freewayCam().copy(id = "C-264b57d7")
            val path = buildSyntheticApproachPath(cam.id, main, 900.0, 1300.0)
            val idx = ApproachPathRepository.buildIndexFromPaths(listOf(path))
            val res = runWithApproachPath("OSM 反例 A：鎖定後走匝道離開", ramp, cam, idx, null, 90, 1500.0)
            assertEquals(1, res.run.lockSegments)
            assertTrue("走匝道離開不可響叮咚", res.run.passed.isEmpty())
            assertEquals(EndReason.LEFT_ROUTE, res.run.ends.single().first.reason)
        }

        // 7. 反例 B：60m 外平行道路 -> 改為完全不提醒 (lockSegments == 0)
        run {
            val main = SyntheticRoad.build(Segment(3000.0))
            val cam = localCam(60).copy(id = "C-bbbbbbbb")
            val parallelPath = buildSyntheticApproachPath(cam.id, main, 1500.0, 900.0, offsetX = 60.0)
            val idx = ApproachPathRepository.buildIndexFromPaths(listOf(parallelPath))
            val res = runWithApproachPath("OSM 反例 B：60m 外平行道路（不提醒）", main, cam, idx, null, 100, 1700.0)
            assertEquals("平行道路在接近路段模式下完全不應鎖定", 0, res.run.lockSegments)
            assertTrue(res.run.stages.isEmpty())
            assertTrue(res.run.passed.isEmpty())
        }

        // 8. 反例 C：彎外 150m 另一條路 -> 完全不提醒
        run {
            val otherRoad = SyntheticRoad.build(Segment(3000.0))
            val cam = localCam(60).copy(id = "C-cccccccc")
            val otherPath = buildSyntheticApproachPath(cam.id, otherRoad, 1200.0, 900.0, offsetX = -150.0)
            val idx = ApproachPathRepository.buildIndexFromPaths(listOf(otherPath))
            val res = runWithApproachPath("OSM 反例 C：彎外 150m 另一條路", freewayGentle, cam, idx, null, 105, 1400.0)
            assertEquals(0, res.run.lockSegments)
            assertTrue(res.run.passed.isEmpty())
        }

        // 9. 反例 D：25m 外對向車道 -> 在不依賴方向文字的情況下也不提醒
        run {
            val main = SyntheticRoad.build(Segment(3000.0))
            // 故意將 directText 設為空白，驗證純靠接近路段有向幾何即可排除對向車道
            val cam = freewayCam().copy(id = "C-dddddddd", address = "國道一號100公里", directText = "")
            // 對向車道位於 x = -25m，行車方向相反（由北往南，即 reverseDirection = true）
            val oppositePath = buildSyntheticApproachPath(
                cameraKey = cam.id,
                road = main,
                cameraS = 2500.0,
                upstreamLengthM = 1300.0,
                offsetX = -25.0,
                reverseDirection = true
            )
            val idx = ApproachPathRepository.buildIndexFromPaths(listOf(oppositePath))
            val res = runWithApproachPath("OSM 反例 D：25m 外對向車道（不依賴方向文字）", main, cam, idx, null, 100, 2600.0)
            assertEquals("對向車道在不依賴方向文字下亦不可鎖定", 0, res.run.lockSegments)
            assertTrue(res.run.stages.isEmpty())
            assertTrue(res.run.passed.isEmpty())
        }
    }

    @Test fun tripTraceRecorderCsvRoundTripAndReplay() {
        // TASK-CURVE-05：驗證 TripTraceRecorder 寫出的 CSV 格式可被讀入並重播
        val cam = freewayCam().copy(id = "C-ef2d93a7", lat = 25.008000, lng = 121.500000)
        val rawRows = listOf(
            TripTraceRecorder.TraceRow(1000L, 25.000000, 121.500000, 100, 0f, 8f, cam.id, "LOCKED", 889.5, 1.2),
            TripTraceRecorder.TraceRow(2000L, 25.004000, 121.500000, 100, 0f, 8f, cam.id, "LOCKED", 444.8, 0.8),
            TripTraceRecorder.TraceRow(3000L, 25.007900, 121.500000, 100, 0f, 8f, cam.id, "LOCKED", 11.1, 0.5),
            TripTraceRecorder.TraceRow(4000L, 25.008300, 121.500000, 100, 0f, 8f, cam.id, "PASSED", 33.4, -1.0),
            TripTraceRecorder.TraceRow(5000L, 25.009000, 121.500000, 100, 0f, 8f, cam.id, "PASSED", 111.2, -1.0)
        )
        val csvLines = listOf(TripTraceRecorder.CSV_HEADER) + rawRows.map { TripTraceRecorder.formatRow(it) }
        val parsed = TripTraceRecorder.parseCsv(csvLines)
        assertEquals(5, parsed.size)
        assertEquals(rawRows[0].lockedCameraId, parsed[0].lockedCameraId)

        // 重播 CSV 軌跡驗證 CameraLockTracker 鎖定與確認通過
        val tracker = CameraLockTracker()
        var passedCount = 0
        for (row in parsed) {
            val d = tw.roadguard.aegis.model.GeoUtils.distanceMeters(row.lat, row.lng, cam.lat, cam.lng)
            val brg = tw.roadguard.aegis.model.GeoUtils.bearingDeg(row.lat, row.lng, cam.lat, cam.lng)
            val rel = tw.roadguard.aegis.model.GeoUtils.angleDiff(row.bearingDeg.toDouble(), brg)
            val obs = CameraLockTracker.Observation.straight(d, rel)
            if (tracker.isLocked(cam.id)) {
                val ended = tracker.update(cam.id, obs, row.speedKmh, true, 48.0, true, row.timestampMs)
                if (ended?.reason == EndReason.PASSED) passedCount++
            } else if (tracker.canLock(cam.id, d, row.timestampMs) &&
                CameraLockTracker.inForwardCorridor(cam, d, rel, obs.residualMeters)
            ) {
                tracker.lock(cam, obs, row.timestampMs)
            }
        }
        assertEquals("重播 CSV 軌跡應確認通過 1 次", 1, passedCount)
    }
}
