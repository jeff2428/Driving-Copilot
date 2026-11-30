package tw.roadguard.aegis.service

import org.junit.Assert.*
import org.junit.Test
import tw.roadguard.aegis.data.ApproachPathRepository

class PathMatcherTest {

    private fun buildNorthboundPath(
        cameraKey: String = "C-11111111",
        lng: Double = 121.50000,
        startLat: Double = 25.00000,
        endLat: Double = 25.01000
    ): ApproachPathRepository.ApproachPath {
        val pts = listOf(
            startLat to lng,
            (startLat + endLat) * 0.5 to lng,
            endLat to lng
        )
        return ApproachPathRepository.createApproachPath(
            cameraKey = cameraKey,
            travelBearing = 0,
            roadClass = "primary",
            roadRef = "台1線",
            isBridge = false,
            lengthM = 1112,
            snapDistM = 1.5,
            points = pts
        )
    }

    @Test
    fun matchesVehicleWithin25mOrGpsAccuracyWithAlignedHeading() {
        val path = buildNorthboundPath()
        val index = ApproachPathRepository.buildIndexFromPaths(listOf(path))

        // 車在路段中點偏東約 10m，車頭朝北 (5°)，車速 60 km/h，精度 12m -> 應匹配成功
        val matches = PathMatcher.findCandidateMatches(
            index = index,
            lat = 25.00500,
            lng = 121.50010,
            bearingDeg = 5f,
            speedKmh = 60,
            accuracyMeters = 12f
        )
        assertEquals(1, matches.size)
        val m = matches[0]
        assertEquals("C-11111111", m.cameraKey)
        assertTrue(m.isOnPath)
        assertFalse(m.passedEndpoint)
        assertEquals(556.0, m.remainingAlongRoadMeters, 5.0)

        // 當定位精度較差 (accuracy = 40m) 且車輛偏離 32m 時，門檻放寬為 max(25, 40) = 40m -> 仍可匹配
        val matchesWideAcc = PathMatcher.findCandidateMatches(
            index = index,
            lat = 25.00500,
            lng = 121.50032,
            bearingDeg = 0f,
            speedKmh = 60,
            accuracyMeters = 40f
        )
        assertEquals(1, matchesWideAcc.size)
        assertTrue(matchesWideAcc[0].isOnPath)
    }

    @Test
    fun rejectsParallelRoadBeyondThresholdAndOppositeHeading() {
        val path = buildNorthboundPath()
        val index = ApproachPathRepository.buildIndexFromPaths(listOf(path))

        // 60m 外平行道路 (lng + 0.00060 ~ 60.5m)，精度 10m -> 不匹配
        val parallelMatches = PathMatcher.findCandidateMatches(
            index = index,
            lat = 25.00500,
            lng = 121.50060,
            bearingDeg = 0f,
            speedKmh = 60,
            accuracyMeters = 10f
        )
        assertTrue(parallelMatches.isEmpty())

        // 對向車道 (車頭朝南 180°，與路段 0° 相差 180° > 35°) -> 不匹配
        val oppositeMatches = PathMatcher.findCandidateMatches(
            index = index,
            lat = 25.00500,
            lng = 121.50005,
            bearingDeg = 180f,
            speedKmh = 60,
            accuracyMeters = 10f
        )
        assertTrue(oppositeMatches.isEmpty())
    }

    @Test
    fun lowSpeedUnder10KmhMaintainsLockedPathDespiteUnreliableHeading() {
        val path = buildNorthboundPath()
        // 車速 5 km/h (< 10 km/h) 時 GPS 航向亂跳至 140°，已鎖定的路段應維持 isOnPath = true
        val status = PathMatcher.evaluatePath(
            path = path,
            lat = 25.00500,
            lng = 121.50005,
            bearingDeg = 140f,
            speedKmh = 5,
            accuracyMeters = 10f
        )
        assertTrue("低速時航向不可靠，不應判定離開路段", status.isOnPath)
        assertFalse(status.passedEndpoint)
    }

    @Test
    fun passingEndpointMarksPassedAndZeroRemainingDistance() {
        val path = buildNorthboundPath(startLat = 25.00000, endLat = 25.01000)
        // 車輛越過終點 (lat = 25.01010，約越過終點 11 公尺)
        val status = PathMatcher.evaluatePath(
            path = path,
            lat = 25.01010,
            lng = 121.50000,
            bearingDeg = 0f,
            speedKmh = 60,
            accuracyMeters = 10f
        )
        assertTrue("越過路段終點後應標記 passedEndpoint", status.passedEndpoint)
        assertEquals(0.0, status.remainingAlongRoadMeters, 0.01)
    }
}
