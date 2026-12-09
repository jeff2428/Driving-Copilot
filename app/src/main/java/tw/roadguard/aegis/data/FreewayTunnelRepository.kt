package tw.roadguard.aegis.data

import tw.roadguard.aegis.model.GeoUtils
import tw.roadguard.aegis.model.HsuehshanAdvice
import tw.roadguard.aegis.model.RoadEvent
import tw.roadguard.aegis.model.TunnelObservationStatus
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream
import kotlin.math.roundToInt

/**
 * 國道多隧道即時車道資訊整合層：
 * - 雪山隧道 (hsuehshan)：直接串接 https://hsuehshan-tunnel.pages.dev/api/tunnel (HsuehshanTunnelClient)
 * - 其餘 9 座國道長隧道：直連高公局 VD Live (VDLive_0000.xml.gz，60 秒快取) 取得各車道即時速率，
 *   並融合即時警廣 RoadEvent 的單車道施工／事故封閉情報。
 * - 若無即時 VD 資料且無單車道事件，絕不猜測推薦車道（只回傳 UNAVAILABLE 與禁止變換提醒）。
 */
class FreewayTunnelRepository(
    private val vdFetcher: () -> String? = { fetchFreewayVdLiveXml() }
) {
    companion object {
        private const val FREEWAY_VD_LIVE_URL =
            "https://tisvcloud.freeway.gov.tw/history/motc20/VDLive.xml"
        private const val VD_CACHE_TTL_MS = 60_000L
        private const val MEDIUM_TUNNEL_MIN_DIFF_KMH = 8
        private const val MEDIUM_TUNNEL_MIN_DIFF_RATIO = 0.12

        val shared = FreewayTunnelRepository()

        fun fetchFreewayVdLiveXml(): String? {
            return try {
                val conn = (URL(FREEWAY_VD_LIVE_URL).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5_000
                    readTimeout = 8_000
                    instanceFollowRedirects = true
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14; TWRoadGuardAegis/2.0)")
                    setRequestProperty("Accept-Encoding", "gzip")
                }
                try {
                    if (conn.responseCode != 200) return null
                    val rawBytes = conn.inputStream.use { it.readBytes() }
                    val isGzip = conn.contentEncoding.equals("gzip", ignoreCase = true) ||
                        (rawBytes.size >= 2 && rawBytes[0] == 0x1f.toByte() && rawBytes[1] == 0x8b.toByte())
                    if (isGzip) {
                        GZIPInputStream(ByteArrayInputStream(rawBytes))
                            .bufferedReader(Charsets.UTF_8)
                            .use { it.readText() }
                    } else {
                        rawBytes.toString(Charsets.UTF_8)
                    }
                } finally {
                    conn.disconnect()
                }
            } catch (_: Exception) {
                null
            }
        }
    }

    data class LaneSpeeds(
        val innerKmh: Int?,
        val middleKmh: Int?,
        val outerKmh: Int?
    )

    private val executor = Executors.newSingleThreadExecutor()

    @Volatile
    private var cachedVdMap: Map<String, LaneSpeeds> = emptyMap()

    @Volatile
    private var lastVdFetchMs: Long = 0L

    @Volatile
    private var isFetchingVd: Boolean = false

    @Volatile
    private var lastVdClock: String = "--:--"

    /**
     * 非同步刷新高公局 VD 與雪隧即時資料（不會阻塞主執行緒）。
     */
    fun refreshAsync(force: Boolean = false, onComplete: ((Boolean) -> Unit)? = null) {
        HsuehshanTunnelClient.refreshAsync(force = force)
        val now = System.currentTimeMillis()
        if (!force && cachedVdMap.isNotEmpty() && now - lastVdFetchMs < VD_CACHE_TTL_MS) {
            onComplete?.invoke(true)
            return
        }
        if (isFetchingVd) {
            onComplete?.invoke(false)
            return
        }
        isFetchingVd = true
        executor.execute {
            val ok = refreshVdSync(force = force)
            isFetchingVd = false
            onComplete?.invoke(ok)
        }
    }

    fun refreshVdSync(force: Boolean = false, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!force && cachedVdMap.isNotEmpty() && nowMs - lastVdFetchMs < VD_CACHE_TTL_MS) {
            return true
        }
        synchronized(this) {
            if (!force && cachedVdMap.isNotEmpty() && nowMs - lastVdFetchMs < VD_CACHE_TTL_MS) {
                return true
            }
            val xml = vdFetcher()
            if (!xml.isNullOrBlank()) {
                val parsed = parseVdLiveXml(xml)
                if (parsed.isNotEmpty()) {
                    cachedVdMap = parsed
                    lastVdFetchMs = nowMs
                    lastVdClock = SimpleDateFormat("HH:mm", Locale.TAIWAN).apply {
                        timeZone = TimeZone.getTimeZone("Asia/Taipei")
                    }.format(Date(nowMs))
                    return true
                }
            }
            return false
        }
    }

    /**
     * 立即從記憶體快取取得指定隧道與方向的車道建議（不進行同步網路 I/O）。
     */
    fun getAdvice(
        tunnelId: String,
        direction: String,
        distanceMeters: Double = 0.0,
        isApproaching: Boolean = false,
        roadEvents: List<RoadEvent> = emptyList()
    ): HsuehshanAdvice? {
        val spec = FreewayTunnelRegistry.byId(tunnelId) ?: return null
        val entrance = spec.entranceFor(direction)
        if (spec.id == "hsuehshan") {
            val base = HsuehshanTunnelClient.getAdvice(direction, distanceMeters, isApproaching)
            return base.copy(
                tunnelId = spec.id,
                tunnelName = spec.name,
                laneCount = spec.laneCount,
                prohibitsLaneChange = spec.prohibitsLaneChange,
                dataSourceLabel = "hsuehshan-tunnel.pages.dev"
            )
        }

        val speeds = aggregateLaneSpeeds(spec, direction, cachedVdMap)
        val blockedLanes = detectBlockedLanesFromEvents(spec, direction, roadEvents)
        return buildTunnelAdvice(
            spec = spec,
            direction = direction,
            speeds = speeds,
            blockedLanes = blockedLanes,
            updatedClock = lastVdClock,
            distanceMeters = distanceMeters,
            isApproaching = isApproaching
        )
    }

    internal fun parseVdLiveXml(xml: String): Map<String, LaneSpeeds> {
        val out = LinkedHashMap<String, LaneSpeeds>()
        val vdBlockRegex = Regex("<VDLive>([\\s\\S]*?)</VDLive>")
        val vdIdRegex = Regex("<VDID>([^<]+)</VDID>")
        val laneBlockRegex = Regex("<Lane>([\\s\\S]*?)</Lane>")
        val laneIdRegex = Regex("<LaneID>(\\d+)</LaneID>")
        val speedRegex = Regex("<Speed>(-?\\d+(?:\\.\\d+)?)</Speed>")

        for (vdMatch in vdBlockRegex.findAll(xml)) {
            val block = vdMatch.groupValues[1]
            val vdId = vdIdRegex.find(block)?.groupValues?.get(1)?.trim() ?: continue
            if (!vdId.contains("-M-", ignoreCase = true)) continue
            val relevant = FreewayTunnelRegistry.ALL_TUNNELS.any { t ->
                t.southVdPrefixes.any { vdId.startsWith(it, ignoreCase = true) } ||
                    t.northVdPrefixes.any { vdId.startsWith(it, ignoreCase = true) }
            }
            if (!relevant) continue

            val laneSpeeds = mutableMapOf<Int, Int>()
            for (laneMatch in laneBlockRegex.findAll(block)) {
                val laneXml = laneMatch.groupValues[1]
                val laneId = laneIdRegex.find(laneXml)?.groupValues?.get(1)?.toIntOrNull() ?: continue
                val spd = speedRegex.find(laneXml)?.groupValues?.get(1)?.toDoubleOrNull()?.roundToInt() ?: continue
                if (spd in 5..140) {
                    laneSpeeds[laneId] = spd
                }
            }
            if (laneSpeeds.isEmpty()) continue
            val maxLaneId = laneSpeeds.keys.maxOrNull() ?: 0
            val inner = laneSpeeds[0]
            val middle = if (maxLaneId >= 2) laneSpeeds[1] else null
            val outer = if (maxLaneId >= 1) laneSpeeds[maxLaneId] else null
            out[vdId] = LaneSpeeds(inner, middle, outer)
        }
        return out
    }

    internal fun aggregateLaneSpeeds(
        spec: FreewayTunnelRegistry.FreewayTunnelSpec,
        direction: String,
        vdMap: Map<String, LaneSpeeds>
    ): LaneSpeeds? {
        val prefixes = spec.vdPrefixesFor(direction)
        if (prefixes.isEmpty() || vdMap.isEmpty()) return null
        val matched = vdMap.entries.filter { (vdId, _) ->
            prefixes.any { vdId.startsWith(it, ignoreCase = true) }
        }.map { it.value }
        if (matched.isEmpty()) return null

        val innerList = matched.mapNotNull { it.innerKmh }
        val middleList = matched.mapNotNull { it.middleKmh }
        val outerList = matched.mapNotNull { it.outerKmh }
        if (innerList.isEmpty() && middleList.isEmpty() && outerList.isEmpty()) return null

        return LaneSpeeds(
            innerKmh = if (innerList.isNotEmpty()) innerList.average().roundToInt() else null,
            middleKmh = if (spec.laneCount >= 3 && middleList.isNotEmpty()) middleList.average().roundToInt() else null,
            outerKmh = if (outerList.isNotEmpty()) outerList.average().roundToInt() else null
        )
    }

    internal fun detectBlockedLanesFromEvents(
        spec: FreewayTunnelRegistry.FreewayTunnelSpec,
        direction: String,
        roadEvents: List<RoadEvent>
    ): Set<String> {
        val blocked = mutableSetOf<String>()
        val entrance = spec.entranceFor(direction)
        for (ev in roadEvents) {
            if (ev.isCleared || !ev.isActiveNow) continue
            val text = "${ev.roadName} ${ev.direction} ${ev.rawComment}"
            val keywordHit = spec.eventKeywords.any { text.contains(it) }
            val geoHit = if (ev.lat != 0.0 && ev.lng != 0.0) {
                GeoUtils.distanceMeters(ev.lat, ev.lng, spec.centerLat, spec.centerLng) <= (spec.lengthMeters / 2.0 + 1_200.0) ||
                    GeoUtils.distanceMeters(ev.lat, ev.lng, entrance.lat, entrance.lng) <= 1_200.0
            } else {
                false
            }
            if (!keywordHit && !geoHit) continue

            val dirText = "${ev.direction} ${ev.rawComment}"
            val isOpposite = when (direction) {
                "S" -> (dirText.contains("北上") || dirText.contains("北向") || dirText.contains("西行") || dirText.contains("西向")) &&
                    !(dirText.contains("南下") || dirText.contains("南向") || dirText.contains("東行") || dirText.contains("東向") || dirText.contains("雙向"))
                else -> (dirText.contains("南下") || dirText.contains("南向") || dirText.contains("東行") || dirText.contains("東向")) &&
                    !(dirText.contains("北上") || dirText.contains("北向") || dirText.contains("西行") || dirText.contains("西向") || dirText.contains("雙向"))
            }
            if (isOpposite) continue

            val isIncidentOrWork = text.contains("施工") || text.contains("封閉") || text.contains("事故") ||
                text.contains("佔用") || text.contains("占用") || text.contains("故障") || text.contains("散落")
            if (!isIncidentOrWork) continue

            if (text.contains("內側") || text.contains("內線")) blocked += "inner"
            if (text.contains("中線") || text.contains("中間")) blocked += "middle"
            if (text.contains("外側") || text.contains("外線")) blocked += "outer"
        }
        return blocked
    }

    internal fun buildTunnelAdvice(
        spec: FreewayTunnelRegistry.FreewayTunnelSpec,
        direction: String,
        speeds: LaneSpeeds?,
        blockedLanes: Set<String>,
        updatedClock: String,
        distanceMeters: Double = 0.0,
        isApproaching: Boolean = false
    ): HsuehshanAdvice {
        val entrance = spec.entranceFor(direction)
        val availableLanes = if (spec.laneCount >= 3) listOf("inner", "middle", "outer") else listOf("inner", "outer")
        val lenKm = spec.lengthMeters / 1000.0
        val innerMin = speeds?.innerKmh?.takeIf { it > 0 }?.let { lenKm / it * 60.0 }
        val outerMin = speeds?.outerKmh?.takeIf { it > 0 }?.let { lenKm / it * 60.0 }

        // 情況 1：有即時單車道施工/事故封閉（警廣），優先避開受阻車道
        val openLanes = availableLanes.filterNot { it in blockedLanes }
        if (blockedLanes.isNotEmpty() && openLanes.isNotEmpty()) {
            val bestOpen = openLanes.maxByOrNull { lane ->
                when (lane) {
                    "inner" -> speeds?.innerKmh ?: 70
                    "middle" -> speeds?.middleKmh ?: 68
                    else -> speeds?.outerKmh ?: 66
                }
            } ?: openLanes.first()
            val blockedLabel = blockedLanes.joinToString("、") { laneLabel(it) }
            val alertText = "${blockedLabel}施工／事故"
            return HsuehshanAdvice(
                direction = direction,
                directionLabel = entrance.directionLabel,
                towards = entrance.towardsLabel,
                distanceToEntranceMeters = distanceMeters,
                recommendedLane = bestOpen,
                recommendedLaneName = laneLabel(bestOpen),
                recommendedLaneSide = laneSide(bestOpen),
                reason = "$alertText，建議提前切入${laneLabel(bestOpen)}",
                diffKmh = 0,
                innerSpeedKmh = speeds?.innerKmh,
                outerSpeedKmh = speeds?.outerKmh,
                innerTravelMin = innerMin,
                outerTravelMin = outerMin,
                tunnelTravelMin = listOfNotNull(innerMin, outerMin).average().takeIf { !it.isNaN() },
                alertEvent = alertText,
                isApproachingEntrance = isApproaching,
                dataTime = updatedClock,
                observationStatus = TunnelObservationStatus.VALID,
                tunnelId = spec.id,
                tunnelName = spec.name,
                laneCount = spec.laneCount,
                middleSpeedKmh = speeds?.middleKmh,
                prohibitsLaneChange = spec.prohibitsLaneChange,
                dataSourceLabel = if (speeds != null) "高公局 VD＋警廣即時" else "警廣即時路況"
            )
        }

        // 情況 2：無即時 VD 資料（且無單車道事件）→ 絕不猜測推薦車道
        val laneValues = buildList {
            speeds?.innerKmh?.let { add("inner" to it) }
            if (spec.laneCount >= 3) speeds?.middleKmh?.let { add("middle" to it) }
            speeds?.outerKmh?.let { add("outer" to it) }
        }
        if (laneValues.size < 2) {
            return HsuehshanAdvice(
                direction = direction,
                directionLabel = entrance.directionLabel,
                towards = entrance.towardsLabel,
                distanceToEntranceMeters = distanceMeters,
                recommendedLane = "",
                recommendedLaneName = "",
                recommendedLaneSide = "",
                reason = if (spec.prohibitsLaneChange) {
                    "暫無即時車道速率，隧道內禁止變換車道"
                } else {
                    "暫無即時車道速率，請依現場車流安全行駛"
                },
                diffKmh = 0,
                innerSpeedKmh = speeds?.innerKmh,
                outerSpeedKmh = speeds?.outerKmh,
                innerTravelMin = innerMin,
                outerTravelMin = outerMin,
                tunnelTravelMin = null,
                alertEvent = null,
                isApproachingEntrance = isApproaching,
                dataTime = updatedClock,
                observationStatus = TunnelObservationStatus.UNAVAILABLE,
                tunnelId = spec.id,
                tunnelName = spec.name,
                laneCount = spec.laneCount,
                middleSpeedKmh = speeds?.middleKmh,
                prohibitsLaneChange = spec.prohibitsLaneChange,
                dataSourceLabel = "高公局 VD Live"
            )
        }

        // 情況 3：有 2~3 車道即時 VD 速率 → 套用中長隧道動態門檻（速差 >= 8 km/h 或 >= 12%）
        val sorted = laneValues.sortedByDescending { it.second }
        val fastest = sorted.first()
        val second = sorted[1]
        val diff = fastest.second - second.second
        val baseSpeed = second.second.coerceAtLeast(1)
        val ratio = diff.toDouble() / baseSpeed.toDouble()
        val avgSpeed = laneValues.map { it.second }.average()
        val hasClearWinner = diff >= MEDIUM_TUNNEL_MIN_DIFF_KMH || ratio >= MEDIUM_TUNNEL_MIN_DIFF_RATIO

        val chosenLane = if (hasClearWinner) fastest.first else ""
        val reason = if (hasClearWinner) {
            "${laneLabel(chosenLane)}較快 ${diff} km/h (${fastest.second} km/h)"
        } else {
            "各車道均速約 ${avgSpeed.roundToInt()} km/h，車速相當"
        }

        return HsuehshanAdvice(
            direction = direction,
            directionLabel = entrance.directionLabel,
            towards = entrance.towardsLabel,
            distanceToEntranceMeters = distanceMeters,
            recommendedLane = chosenLane,
            recommendedLaneName = if (chosenLane.isNotBlank()) laneLabel(chosenLane) else "",
            recommendedLaneSide = if (chosenLane.isNotBlank()) laneSide(chosenLane) else "",
            reason = reason,
            diffKmh = diff,
            innerSpeedKmh = speeds?.innerKmh,
            outerSpeedKmh = speeds?.outerKmh,
            innerTravelMin = innerMin,
            outerTravelMin = outerMin,
            tunnelTravelMin = lenKm / avgSpeed.coerceAtLeast(1.0) * 60.0,
            alertEvent = null,
            isApproachingEntrance = isApproaching,
            dataTime = updatedClock,
            observationStatus = TunnelObservationStatus.VALID,
            tunnelId = spec.id,
            tunnelName = spec.name,
            laneCount = spec.laneCount,
            middleSpeedKmh = speeds?.middleKmh,
            prohibitsLaneChange = spec.prohibitsLaneChange,
            dataSourceLabel = "高公局 VD Live"
        )
    }

    private fun laneLabel(lane: String): String = when (lane) {
        "inner" -> "內側車道"
        "middle" -> "中線車道"
        "outer" -> "外側車道"
        else -> ""
    }

    private fun laneSide(lane: String): String = when (lane) {
        "inner" -> "左側"
        "middle" -> "中間"
        "outer" -> "右側"
        else -> ""
    }
}
