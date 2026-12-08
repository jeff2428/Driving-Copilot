package tw.roadguard.aegis.service

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * 測試用合成道路（移植自 curve_sim_handoff.py 的 build_path）。
 * 平面公尺座標：x 向東、y 向北；航向 0 = 北、順時針為正；GPS 理想（航向 = 道路切線、無雜訊）。
 */
internal class SyntheticRoad private constructor(private val pts: List<Point>) {
    data class Point(val s: Double, val x: Double, val y: Double, val headingRad: Double)

    /** @param lengthM 路段長度；radiusM 為 null 表示直線；turn = +1 右彎、-1 左彎。 */
    data class Segment(val lengthM: Double, val radiusM: Double? = null, val turn: Int = 0)

    val length: Double get() = pts.last().s

    fun at(s: Double): Point = pts[s.toInt().coerceIn(0, pts.size - 1)]

    companion object {
        fun build(vararg segments: Segment): SyntheticRoad = build(segments.toList())

        fun build(segments: List<Segment>): SyntheticRoad {
            val out = ArrayList<Point>()
            var x = 0.0; var y = 0.0; var h = 0.0; var s = 0.0
            out.add(Point(s, x, y, h))
            for (seg in segments) {
                repeat(seg.lengthM.toInt()) {
                    if (seg.radiusM != null) h += seg.turn * 1.0 / seg.radiusM
                    x += sin(h); y += cos(h); s += 1.0
                    out.add(Point(s, x, y, h))
                }
            }
            return SyntheticRoad(out)
        }

        /** 車輛在 p、測速點在 (cx, cy) 時的距離與夾角（0–180°）。 */
        fun relative(p: Point, cx: Double, cy: Double): Pair<Double, Double> {
            val d = hypot(cx - p.x, cy - p.y)
            val brg = Math.toDegrees(atan2(cx - p.x, cy - p.y))
            val rel = abs(((brg - Math.toDegrees(p.headingRad)) % 360.0 + 540.0) % 360.0 - 180.0)
            return d to rel
        }
    }
}
