package tw.roadguard.aegis.service

import org.junit.Assert.*
import org.junit.Test
import tw.roadguard.aegis.model.RoadLevel

class HeadingAndBarometerTest {

    @Test
    fun headingFusionHandlesWrapAroundAndSpeedSwitch() {
        val engine = HeadingFusionEngine(compassAlpha = 0.5f)
        assertEquals(355f, engine.onCompassReading(355f), 0.01f)
        // 跨越 360/0 度應走最短路徑（往 5° 移動，而非往回繞 350°）
        val next = engine.onCompassReading(5f)
        assertEquals(0f, next, 0.5f)

        // 低速 (< 10 km/h) 採用羅盤；高速 (>= 10 km/h) 有 GPS 航向則切回 GPS 航向
        assertEquals(0f, engine.resolveDisplayBearing(gpsBearingDeg = 180f, speedKmh = 4, hasGpsBearing = true, isSimulating = false), 0.5f)
        assertEquals(180f, engine.resolveDisplayBearing(gpsBearingDeg = 180f, speedKmh = 25, hasGpsBearing = true, isSimulating = false), 0.01f)
    }

    @Test
    fun barometerDetectsClimbAndDescentAndPausesInTunnel() {
        val tracker = BarometerElevationTracker(windowMs = 45_000L, climbThresholdMeters = 4.5f)
        assertEquals(RoadLevel.UNKNOWN, tracker.onAltitudeSample(10.0f, 1_000L, insideTunnel = false))
        assertEquals(RoadLevel.UNKNOWN, tracker.onAltitudeSample(12.5f, 10_000L, insideTunnel = false))
        // 爬升 >= +4.5m -> 高架佐證
        assertEquals(RoadLevel.ELEVATED, tracker.onAltitudeSample(15.0f, 20_000L, insideTunnel = false))
        // 進入隧道內 -> 重置並回傳 UNKNOWN
        assertEquals(RoadLevel.UNKNOWN, tracker.onAltitudeSample(20.0f, 25_000L, insideTunnel = true))
        // 下匝道下降 >= 4.5m -> 平面佐證
        assertEquals(RoadLevel.UNKNOWN, tracker.onAltitudeSample(20.0f, 30_000L, insideTunnel = false))
        assertEquals(RoadLevel.GROUND, tracker.onAltitudeSample(14.5f, 40_000L, insideTunnel = false))
    }
}
