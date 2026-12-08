package tw.roadguard.aegis.data

import android.content.Context
import org.json.JSONObject
import tw.roadguard.aegis.model.GeoUtils
import tw.roadguard.aegis.model.RoadLevel
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream
import kotlin.math.floor

/**
 * M4：0.1° 離線 OSM 幹道瓦片倉儲與即時路段比對（ODbL 1.0 獨立層）
 * - 優先讀取本機更新目錄（filesDir/osm_tiles/，預留遠端 R2 / GitHub Releases 更新介面），
 *   若無則讀取 APK 內建資產（assets/osm_tiles/）。
 * - 僅回傳有明確標註之 maxspeed（無標註為 null，絕不猜測）。
 */
class OsmTileRepository(private val context: Context) {

    data class OsmRoadSegment(
        val highway: String,
        val roadLevel: RoadLevel,
        val maxspeedKmh: Int?,
        val oneway: Boolean,
        val points: List<Pair<Double, Double>>
    )

    data class MatchedOsmRoad(
        val roadLevel: RoadLevel,
        val maxspeedKmh: Int?,
        val distanceMeters: Double,
        val highway: String
    )

    private val tileCache = ConcurrentHashMap<String, List<OsmRoadSegment>>()
    private val localTilesDir = File(context.filesDir, "osm_tiles")

    /** 預留遠端瓦片版本更新介面（未來可設定為 R2 或 GitHub Releases URL）。 */
    @Volatile
    var remoteTilesBaseUrl: String? = null

    fun saveRemoteTileGzip(tileKey: String, gzBytes: ByteArray) {
        if (!localTilesDir.exists()) localTilesDir.mkdirs()
        File(localTilesDir, "$tileKey.json.gz").writeBytes(gzBytes)
        tileCache.remove(tileKey)
    }

    fun matchCurrentRoad(lat: Double, lng: Double, bearingDeg: Float): MatchedOsmRoad? {
        val centerLatIdx = floor(lat / TILE_DEG).toInt()
        val centerLngIdx = floor(lng / TILE_DEG).toInt()
        val candidates = ArrayList<OsmRoadSegment>()
        for (dLat in -1..1) {
            for (dLng in -1..1) {
                val key = "${centerLatIdx + dLat}_${centerLngIdx + dLng}"
                candidates.addAll(loadTile(key))
            }
        }
        if (candidates.isEmpty()) return null
        return matchSegments(candidates, lat, lng, bearingDeg)
    }

    private fun loadTile(tileKey: String): List<OsmRoadSegment> {
        tileCache[tileKey]?.let { return it }
        val loaded = try {
            val localFile = File(localTilesDir, "$tileKey.json.gz")
            if (localFile.exists()) {
                GZIPInputStream(localFile.inputStream()).bufferedReader(Charsets.UTF_8).use {
                    parseTileJson(it.readText())
                }
            } else {
                context.assets.open("osm_tiles/$tileKey.json.gz").use { raw ->
                    GZIPInputStream(raw).bufferedReader(Charsets.UTF_8).use {
                        parseTileJson(it.readText())
                    }
                }
            }
        } catch (_: Throwable) {
            emptyList()
        }
        if (tileCache.size > 24) tileCache.clear()
        tileCache[tileKey] = loaded
        return loaded
    }

    companion object {
        const val TILE_DEG = 0.1
        const val HIGH_CONFIDENCE_RADIUS_M = 35.0
        const val FALLBACK_RADIUS_M = 50.0

        fun tileKey(lat: Double, lng: Double): String {
            val latIdx = floor(lat / TILE_DEG).toInt()
            val lngIdx = floor(lng / TILE_DEG).toInt()
            return "${latIdx}_${lngIdx}"
        }

        fun parseTileJson(jsonText: String): List<OsmRoadSegment> {
            val root = JSONObject(jsonText)
            val arr = root.optJSONArray("segments") ?: return emptyList()
            val out = ArrayList<OsmRoadSegment>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val poly = obj.optString("poly", "")
                val pts = decodePolyline(poly)
                if (pts.size < 2) continue
                val spd = if (obj.isNull("spd")) null else obj.optInt("spd", -1).takeIf { it in 15..130 }
                out.add(
                    OsmRoadSegment(
                        highway = obj.optString("hw", ""),
                        roadLevel = RoadLevel.fromString(obj.optString("lvl", "unknown")),
                        maxspeedKmh = spd,
                        oneway = obj.optBoolean("ow", false),
                        points = pts
                    )
                )
            }
            return out
        }

        fun matchSegments(
            segments: List<OsmRoadSegment>,
            lat: Double,
            lng: Double,
            bearingDeg: Float
        ): MatchedOsmRoad? {
            var best: MatchedOsmRoad? = null
            var bestScore = Double.MAX_VALUE

            for (seg in segments) {
                var minDist = Double.MAX_VALUE
                var segBearing = 0.0
                for (i in 0 until seg.points.size - 1) {
                    val (aLat, aLng) = seg.points[i]
                    val (bLat, bLng) = seg.points[i + 1]
                    val d = GeoUtils.pointToSegmentMeters(lat, lng, aLat, aLng, bLat, bLng)
                    if (d < minDist) {
                        minDist = d
                        segBearing = GeoUtils.bearingDeg(aLat, aLng, bLat, bLng)
                    }
                }
                if (minDist > FALLBACK_RADIUS_M) continue

                val forwardDiff = GeoUtils.angleDiff(bearingDeg.toDouble(), segBearing)
                val reverseDiff = GeoUtils.angleDiff(bearingDeg.toDouble(), (segBearing + 180.0) % 360.0)
                val effectiveDiff = if (seg.oneway) forwardDiff else minOf(forwardDiff, reverseDiff)
                if (effectiveDiff > 55.0) continue

                val score = minDist + (effectiveDiff * 0.4)
                if (score < bestScore) {
                    bestScore = score
                    best = MatchedOsmRoad(
                        roadLevel = seg.roadLevel,
                        maxspeedKmh = seg.maxspeedKmh,
                        distanceMeters = minDist,
                        highway = seg.highway
                    )
                }
            }
            return best
        }

        fun decodePolyline(encoded: String): List<Pair<Double, Double>> {
            if (encoded.isEmpty()) return emptyList()
            val poly = ArrayList<Pair<Double, Double>>()
            var index = 0
            val len = encoded.length
            var lat = 0
            var lng = 0
            while (index < len) {
                var b: Int
                var shift = 0
                var result = 0
                do {
                    if (index >= len) return poly
                    b = encoded[index++].code - 63
                    result = result or ((b and 0x1f) shl shift)
                    shift += 5
                } while (b >= 0x20)
                val dlat = if ((result and 1) != 0) (result shr 1).inv() else (result shr 1)
                lat += dlat

                shift = 0
                result = 0
                do {
                    if (index >= len) return poly
                    b = encoded[index++].code - 63
                    result = result or ((b and 0x1f) shl shift)
                    shift += 5
                } while (b >= 0x20)
                val dlng = if ((result and 1) != 0) (result shr 1).inv() else (result shr 1)
                lng += dlng

                poly.add((lat / 1e5) to (lng / 1e5))
            }
            return poly
        }
    }
}
