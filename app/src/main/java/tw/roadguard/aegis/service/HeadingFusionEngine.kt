package tw.roadguard.aegis.service

import kotlin.math.abs

/**
 * 雙源方位融合引擎（Heading Fusion Engine）
 * - 停車或低速 (< 10 km/h)：採用平滑後的手機羅盤方位角，讓地圖／藍點隨手機靈活轉向。
 * - 行駛中 (>= 10 km/h)：切換以 GPS 航向為主，避免車內金屬磁干擾或手機架歪放影響測速判定。
 */
internal class HeadingFusionEngine(
    private val compassAlpha: Float = 0.22f
) {
    private var smoothedCompassDeg: Float? = null

    fun onCompassReading(rawAzimuthDeg: Float): Float {
        val norm = normalizeDeg(rawAzimuthDeg)
        val prev = smoothedCompassDeg
        val next = if (prev == null) {
            norm
        } else {
            val delta = shortestSignedDelta(prev, norm)
            normalizeDeg(prev + delta * compassAlpha)
        }
        smoothedCompassDeg = next
        return next
    }

    fun resolveDisplayBearing(
        gpsBearingDeg: Float,
        speedKmh: Int,
        hasGpsBearing: Boolean,
        isSimulating: Boolean
    ): Float {
        if (isSimulating) return normalizeDeg(gpsBearingDeg)
        if (speedKmh >= SPEED_SWITCH_KMH && hasGpsBearing) {
            return normalizeDeg(gpsBearingDeg)
        }
        return smoothedCompassDeg ?: normalizeDeg(gpsBearingDeg)
    }

    fun reset() {
        smoothedCompassDeg = null
    }

    companion object {
        const val SPEED_SWITCH_KMH = 10

        fun normalizeDeg(deg: Float): Float = ((deg % 360f) + 360f) % 360f

        fun shortestSignedDelta(fromDeg: Float, toDeg: Float): Float {
            var d = (toDeg - fromDeg) % 360f
            if (d > 180f) d -= 360f
            if (d < -180f) d += 360f
            return d
        }

        fun angleDelta(a: Float, b: Float): Float = abs(shortestSignedDelta(a, b))
    }
}
