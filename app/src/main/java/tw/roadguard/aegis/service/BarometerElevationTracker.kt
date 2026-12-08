package tw.roadguard.aegis.service

import tw.roadguard.aegis.model.RoadLevel
import java.util.ArrayDeque

/**
 * 氣壓計相對高度變化追蹤器（Barometer Elevation Tracker）
 * 利用近 45 秒相對高度變化 Δh（精度約 ±1 m）偵測上下高架／匝道爬升或下降，
 * 作為 OSM road_level 的融合佐證（隧道內自動暫停；無氣壓計時回傳 UNKNOWN 絕不誤殺）。
 */
internal class BarometerElevationTracker(
    private val windowMs: Long = 45_000L,
    private val climbThresholdMeters: Float = 4.5f
) {
    private data class Sample(val timestampMs: Long, val altitudeMeters: Float)

    private val samples = ArrayDeque<Sample>()
    private var lastDeltaMeters: Float? = null

    fun onAltitudeSample(
        altitudeMeters: Float,
        nowMs: Long,
        insideTunnel: Boolean
    ): RoadLevel {
        if (insideTunnel || !altitudeMeters.isFinite()) {
            samples.clear()
            lastDeltaMeters = null
            return RoadLevel.UNKNOWN
        }
        samples.addLast(Sample(nowMs, altitudeMeters))
        while (samples.isNotEmpty() && nowMs - samples.first.timestampMs > windowMs) {
            samples.removeFirst()
        }
        if (samples.size < 2) {
            lastDeltaMeters = 0f
            return RoadLevel.UNKNOWN
        }
        val baseAlt = samples.first.altitudeMeters
        val delta = altitudeMeters - baseAlt
        lastDeltaMeters = delta
        return classifyDelta(delta, climbThresholdMeters)
    }

    fun currentDeltaMeters(): Float? = lastDeltaMeters

    fun currentHint(): RoadLevel {
        val delta = lastDeltaMeters ?: return RoadLevel.UNKNOWN
        return classifyDelta(delta, climbThresholdMeters)
    }

    fun reset() {
        samples.clear()
        lastDeltaMeters = null
    }

    companion object {
        fun classifyDelta(deltaMeters: Float, thresholdMeters: Float = 4.5f): RoadLevel = when {
            deltaMeters >= thresholdMeters -> RoadLevel.ELEVATED
            deltaMeters <= -thresholdMeters -> RoadLevel.GROUND
            else -> RoadLevel.UNKNOWN
        }
    }
}
