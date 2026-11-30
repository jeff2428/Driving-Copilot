package tw.roadguard.aegis.data

import android.content.Context
import tw.roadguard.aegis.model.GeoUtils
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * TASK-OSM-03：OpenStreetMap 測速點接近路段載入、快取、折線解碼與 0.005° 格網索引。
 */
class ApproachPathRepository(private val context: Context) {

    data class ApproachPath(
        val cameraKey: String,
        val travelBearing: Int,
        val roadClass: String,
        val roadRef: String,
        val isBridge: Boolean,
        val lengthM: Int,
        val snapDistM: Double,
        val lats: DoubleArray,
        val lngs: DoubleArray,
        /** 由上游起點（index 0）起算的累積沿路距離（公尺），最後一點即測速點貼點位置。 */
        val cumDistMeters: DoubleArray
    ) {
        val totalPolyLengthMeters: Double
            get() = if (cumDistMeters.isNotEmpty()) cumDistMeters.last() else lengthM.toDouble()
    }

    class ApproachPathIndex(
        val schema: Int,
        val builtAt: String,
        val osmTimestamp: String,
        val cameraDataVersion: String,
        val attribution: String,
        val paths: List<ApproachPath>,
        private val grid: Map<Long, List<ApproachPath>>,
        private val byCameraKey: Map<String, List<ApproachPath>>
    ) {
        /** 以 0.005° 格網查詢車輛周遭 3x3 格內的候選接近路段。 */
        fun queryNearby(lat: Double, lng: Double): List<ApproachPath> {
            val rCenter = floor(lat / GRID_CELL_DEG).toInt()
            val cCenter = floor(lng / GRID_CELL_DEG).toInt()
            val result = ArrayList<ApproachPath>()
            val seen = HashSet<ApproachPath>()
            for (dr in -1..1) {
                for (dc in -1..1) {
                    val key = packCell(rCenter + dr, cCenter + dc)
                    val cellPaths = grid[key] ?: continue
                    for (p in cellPaths) {
                        if (seen.add(p)) {
                            result.add(p)
                        }
                    }
                }
            }
            return result
        }

        fun pathsForCamera(cameraKey: String): List<ApproachPath> =
            byCameraKey[cameraKey].orEmpty()

        fun hasPathForCamera(cameraKey: String): Boolean =
            byCameraKey.containsKey(cameraKey)
    }

    @Volatile
    var currentIndex: ApproachPathIndex = emptyIndex()
        private set

    private val cacheFile = android.util.AtomicFile(File(context.filesDir, CACHE_FILE_NAME))

    @Synchronized
    fun initializeFromLocalAssets() {
        val cachedJson = try {
            cacheFile.openRead().bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Exception) {
            null
        }
        if (cachedJson != null) {
            val parsed = parseIndexOrNull(cachedJson)
            if (parsed != null) {
                currentIndex = parsed
                return
            }
        }
        val seedJson = try {
            context.assets.open(SEED_ASSET_NAME).bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Exception) {
            null
        }
        if (seedJson != null) {
            currentIndex = parseIndexOrFallback(seedJson, currentIndex)
        }
    }

    @Synchronized
    fun syncFromCloud(repoSlug: String = TaiwanOpenDataRepository.DEFAULT_REPO): Boolean {
        val slug = repoSlug.trim().removePrefix("https://github.com/").trim('/')
        if (!slug.contains("/")) return false
        val bases = listOf(
            "https://cdn.jsdelivr.net/gh/$slug@main/cloud_data",
            "https://raw.githubusercontent.com/$slug/main/cloud_data"
        )
        for (base in bases) {
            try {
                val raw = fetchUrlText("$base/$CLOUD_FILE_NAME", 15000)
                val parsed = parseIndexOrNull(raw) ?: continue
                val stream = cacheFile.startWrite()
                try {
                    stream.write(raw.toByteArray(Charsets.UTF_8))
                    cacheFile.finishWrite(stream)
                } catch (e: Exception) {
                    cacheFile.failWrite(stream)
                    throw e
                }
                currentIndex = parsed
                return true
            } catch (_: Exception) {
                // 嘗試下一個 CDN 來源
            }
        }
        return false
    }

    private fun fetchUrlText(urlStr: String, timeoutMs: Int): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = true
            requestMethod = "GET"
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14; TWRoadGuardAegis/2.0)")
        }
        return try {
            check(conn.responseCode == 200) { "HTTP ${conn.responseCode}" }
            conn.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        const val GRID_CELL_DEG = 0.005
        const val SUPPORTED_SCHEMA = 1
        private const val CACHE_FILE_NAME = "camera_approach_paths_v1.json"
        private const val SEED_ASSET_NAME = "camera_approach_paths_seed.json"
        private const val CLOUD_FILE_NAME = "camera_approach_paths.json"

        fun emptyIndex(): ApproachPathIndex = ApproachPathIndex(
            schema = SUPPORTED_SCHEMA,
            builtAt = "",
            osmTimestamp = "",
            cameraDataVersion = "",
            attribution = "© OpenStreetMap contributors",
            paths = emptyList(),
            grid = emptyMap(),
            byCameraKey = emptyMap()
        )

        private fun packCell(r: Int, c: Int): Long =
            (r.toLong() shl 32) or (c.toLong() and 0xFFFFFFFFL)

        fun buildIndexFromPaths(
            paths: List<ApproachPath>,
            builtAt: String = "",
            osmTimestamp: String = "",
            cameraDataVersion: String = "",
            attribution: String = "© OpenStreetMap contributors"
        ): ApproachPathIndex {
            val grid = HashMap<Long, MutableList<ApproachPath>>(paths.size * 2)
            val byKey = HashMap<String, MutableList<ApproachPath>>(paths.size)
            for (path in paths) {
                byKey.getOrPut(path.cameraKey) { ArrayList(2) }.add(path)
                val addedCells = HashSet<Long>()
                for (i in 0 until path.lats.size - 1) {
                    val minLat = minOf(path.lats[i], path.lats[i + 1])
                    val maxLat = maxOf(path.lats[i], path.lats[i + 1])
                    val minLng = minOf(path.lngs[i], path.lngs[i + 1])
                    val maxLng = maxOf(path.lngs[i], path.lngs[i + 1])
                    val r0 = floor(minLat / GRID_CELL_DEG).toInt()
                    val r1 = floor(maxLat / GRID_CELL_DEG).toInt()
                    val c0 = floor(minLng / GRID_CELL_DEG).toInt()
                    val c1 = floor(maxLng / GRID_CELL_DEG).toInt()
                    for (r in r0..r1) {
                        for (c in c0..c1) {
                            val cellKey = packCell(r, c)
                            if (addedCells.add(cellKey)) {
                                grid.getOrPut(cellKey) { ArrayList(4) }.add(path)
                            }
                        }
                    }
                }
            }
            return ApproachPathIndex(
                schema = SUPPORTED_SCHEMA,
                builtAt = builtAt,
                osmTimestamp = osmTimestamp,
                cameraDataVersion = cameraDataVersion,
                attribution = attribution,
                paths = paths,
                grid = grid,
                byCameraKey = byKey
            )
        }

        fun createApproachPath(
            cameraKey: String,
            travelBearing: Int,
            roadClass: String,
            roadRef: String,
            isBridge: Boolean,
            lengthM: Int,
            snapDistM: Double,
            points: List<Pair<Double, Double>>
        ): ApproachPath {
            val n = points.size
            val lats = DoubleArray(n)
            val lngs = DoubleArray(n)
            val cum = DoubleArray(n)
            var acc = 0.0
            for (i in 0 until n) {
                lats[i] = points[i].first
                lngs[i] = points[i].second
                if (i > 0) {
                    acc += GeoUtils.distanceMeters(lats[i - 1], lngs[i - 1], lats[i], lngs[i])
                }
                cum[i] = acc
            }
            return ApproachPath(
                cameraKey = cameraKey,
                travelBearing = ((travelBearing % 360) + 360) % 360,
                roadClass = roadClass,
                roadRef = roadRef,
                isBridge = isBridge,
                lengthM = lengthM,
                snapDistM = snapDistM,
                lats = lats,
                lngs = lngs,
                cumDistMeters = cum
            )
        }

        /** 解碼 Google 折線編碼（精度 1e-5）。 */
        fun decodePolyline(encoded: String): List<Pair<Double, Double>> {
            val points = ArrayList<Pair<Double, Double>>()
            var index = 0
            val len = encoded.length
            var lat = 0
            var lng = 0
            while (index < len) {
                var shift = 0
                var result = 0
                while (true) {
                    if (index >= len) throw IllegalArgumentException("Truncated polyline")
                    val b = encoded[index++].code - 63
                    result = result or ((b and 0x1F) shl shift)
                    shift += 5
                    if (b < 0x20) break
                }
                val dLat = if ((result and 1) != 0) (result shr 1).inv() else (result shr 1)
                lat += dLat

                shift = 0
                result = 0
                while (true) {
                    if (index >= len) throw IllegalArgumentException("Truncated polyline")
                    val b = encoded[index++].code - 63
                    result = result or ((b and 0x1F) shl shift)
                    shift += 5
                    if (b < 0x20) break
                }
                val dLng = if ((result and 1) != 0) (result shr 1).inv() else (result shr 1)
                lng += dLng

                points.add((lat / 1e5) to (lng / 1e5))
            }
            return points
        }

        /** Google 折線編碼（精度 1e-5，供測試與合成路線使用）。 */
        fun encodePolyline(points: List<Pair<Double, Double>>): String {
            val sb = StringBuilder()
            var prevLat = 0
            var prevLng = 0
            for ((lat, lng) in points) {
                val iLat = (lat * 1e5).roundToInt()
                val iLng = (lng * 1e5).roundToInt()
                encodeSigned(iLat - prevLat, sb)
                encodeSigned(iLng - prevLng, sb)
                prevLat = iLat
                prevLng = iLng
            }
            return sb.toString()
        }

        private fun encodeSigned(num: Int, sb: StringBuilder) {
            var s = num shl 1
            if (num < 0) s = s.inv()
            while (s >= 0x20) {
                sb.append(((0x20 or (s and 0x1F)) + 63).toChar())
                s = s ushr 5
            }
            sb.append((s + 63).toChar())
        }

        /**
         * 解析 `camera_approach_paths.json`。
         * 為確保在 JVM 單元測試與 Android 執行期皆高速穩定，採用無外部依賴的輕量 JSON 解析器。
         * 當格式損壞或 `schema != 1` 時回傳 null，絕不拋出未捕捉例外。
         */
        fun parseIndexOrNull(rawJson: String): ApproachPathIndex? {
            return try {
                if (rawJson.isBlank()) return null
                val root = SimpleJsonReader(rawJson).readObject()
                val schema = (root["schema"] as? Number)?.toInt() ?: -1
                if (schema != SUPPORTED_SCHEMA) return null
                val builtAt = root["builtAt"] as? String ?: ""
                val osmTimestamp = root["osmTimestamp"] as? String ?: ""
                val cameraDataVersion = root["cameraDataVersion"] as? String ?: ""
                val attribution = root["attribution"] as? String ?: "© OpenStreetMap contributors"
                val pathsRaw = root["paths"] as? List<*> ?: return null
                val paths = ArrayList<ApproachPath>(pathsRaw.size)
                for (item in pathsRaw) {
                    val obj = item as? Map<*, *> ?: return null
                    val cameraKey = obj["cameraKey"] as? String ?: return null
                    val travelBearing = (obj["travelBearing"] as? Number)?.toInt() ?: return null
                    val roadClass = obj["roadClass"] as? String ?: return null
                    val roadRef = obj["roadRef"] as? String ?: ""
                    val isBridge = obj["isBridge"] as? Boolean ?: false
                    val lengthM = (obj["lengthM"] as? Number)?.toInt() ?: return null
                    val snapDistM = (obj["snapDistM"] as? Number)?.toDouble() ?: 0.0
                    val poly = obj["poly"] as? String ?: return null
                    val pts = decodePolyline(poly)
                    if (pts.size < 2) return null
                    paths.add(
                        createApproachPath(
                            cameraKey = cameraKey,
                            travelBearing = travelBearing,
                            roadClass = roadClass,
                            roadRef = roadRef,
                            isBridge = isBridge,
                            lengthM = lengthM,
                            snapDistM = snapDistM,
                            points = pts
                        )
                    )
                }
                buildIndexFromPaths(paths, builtAt, osmTimestamp, cameraDataVersion, attribution)
            } catch (_: Exception) {
                null
            }
        }

        fun parseIndexOrFallback(rawJson: String, fallback: ApproachPathIndex?): ApproachPathIndex =
            parseIndexOrNull(rawJson) ?: fallback ?: emptyIndex()
    }

    /** 輕量純 Kotlin JSON 解析器（不依賴 Android stub `org.json`）。 */
    private class SimpleJsonReader(private val s: String) {
        private var pos = 0
        private val len = s.length

        private fun skipWhitespace() {
            while (pos < len && s[pos] <= ' ') pos++
        }

        private fun expect(ch: Char) {
            skipWhitespace()
            if (pos >= len || s[pos] != ch) throw IllegalArgumentException("Expected '$ch' at $pos")
            pos++
        }

        fun readValue(): Any? {
            skipWhitespace()
            if (pos >= len) throw IllegalArgumentException("Unexpected EOF")
            return when (val c = s[pos]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't', 'f' -> readBoolean()
                'n' -> readNull()
                '-', in '0'..'9' -> readNumber()
                else -> throw IllegalArgumentException("Unexpected char '$c' at $pos")
            }
        }

        fun readObject(): Map<String, Any?> {
            expect('{')
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (pos < len && s[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                val key = readString()
                expect(':')
                map[key] = readValue()
                skipWhitespace()
                if (pos < len && s[pos] == ',') {
                    pos++
                } else {
                    expect('}')
                    break
                }
            }
            return map
        }

        private fun readArray(): List<Any?> {
            expect('[')
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (pos < len && s[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(readValue())
                skipWhitespace()
                if (pos < len && s[pos] == ',') {
                    pos++
                } else {
                    expect(']')
                    break
                }
            }
            return list
        }

        private fun readString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < len) {
                val c = s[pos++]
                if (c == '"') return sb.toString()
                if (c == '\\') {
                    if (pos >= len) throw IllegalArgumentException("Unterminated escape")
                    when (val esc = s[pos++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (pos + 4 > len) throw IllegalArgumentException("Bad unicode escape")
                            sb.append(s.substring(pos, pos + 4).toInt(16).toChar())
                            pos += 4
                        }
                        else -> sb.append(esc)
                    }
                } else {
                    sb.append(c)
                }
            }
            throw IllegalArgumentException("Unterminated string")
        }

        private fun readBoolean(): Boolean {
            if (s.startsWith("true", pos)) {
                pos += 4
                return true
            }
            if (s.startsWith("false", pos)) {
                pos += 5
                return false
            }
            throw IllegalArgumentException("Invalid boolean at $pos")
        }

        private fun readNull(): Any? {
            if (s.startsWith("null", pos)) {
                pos += 4
                return null
            }
            throw IllegalArgumentException("Invalid null at $pos")
        }

        private fun readNumber(): Number {
            val start = pos
            while (pos < len && s[pos] in "-+0123456789.eE") pos++
            val token = s.substring(start, pos)
            return if ('.' in token || 'e' in token || 'E' in token) {
                token.toDouble()
            } else {
                token.toLong()
            }
        }
    }
}
