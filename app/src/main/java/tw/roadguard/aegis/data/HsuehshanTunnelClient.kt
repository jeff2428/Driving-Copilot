package tw.roadguard.aegis.data

import android.util.Log
import org.json.JSONObject
import tw.roadguard.aegis.model.HsuehshanAdvice
import tw.roadguard.aegis.model.TunnelObservationStatus
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.time.OffsetDateTime
import java.util.concurrent.Executors

/**
 * 國道5號 雪山隧道即時車道建議客戶端
 * 資料來源：交通部高速公路局「交通資料庫」即時彙整 (https://hsuehshan-tunnel.pages.dev/api/tunnel)
 */
object HsuehshanTunnelClient {

    private const val TAG = "HsuehshanClient"
    private const val API_URL = "https://hsuehshan-tunnel.pages.dev/api/tunnel"
    private const val MAX_OBSERVATION_AGE_MS = 300_000L
    private const val CACHE_DURATION_MS = 25_000L // 快取 25 秒

    @Volatile
    private var cachedReport: JSONObject? = null
    @Volatile
    private var lastFetchTimestamp: Long = 0L
    @Volatile
    private var isFetching: Boolean = false
    private var lastAttemptElapsed: Long? = null

    private val executor = Executors.newSingleThreadExecutor()

    /**
     * 非同步在背景預熱或重新拉取最新雪隧數據
     */
    @Synchronized
    fun refreshAsync(force: Boolean = false, onComplete: ((Boolean) -> Unit)? = null) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && cachedReport != null && (now - lastFetchTimestamp < CACHE_DURATION_MS)) {
            onComplete?.invoke(true)
            return
        }
        if (isFetching || (!force && lastAttemptElapsed?.let { now - it < 5_000 } == true)) {
            onComplete?.invoke(false)
            return
        }
        isFetching = true
        lastAttemptElapsed = now

        executor.execute {
            val ok = fetchSync()
            isFetching = false
            onComplete?.invoke(ok)
        }
    }

    private fun fetchSync(): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(API_URL)
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 4000
                readTimeout = 4000
                useCaches = false
                setRequestProperty("User-Agent", "RoadGuard-Aegis/2.0")
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode == 200) {
                val text = conn.inputStream.bufferedReader().use(BufferedReader::readText)
                val json = JSONObject(text)
                cachedReport = json
                lastFetchTimestamp = android.os.SystemClock.elapsedRealtime()
                Log.d(TAG, "成功取得雪隧即時車道資料: ${json.optString("updateTime")}")
                true
            } else {
                Log.w(TAG, "雪隧 API 回應非 200: ${conn.responseCode}")
                false
            }
        } catch (e: Exception) {
            Log.w(TAG, "取得雪隧資料失敗: ${e.message}")
            false
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * 取得指定行向 (S=南下往宜蘭, N=北上往台北) 的雪隧即時車道建議
     */
    fun getAdvice(
        direction: String,
        distanceMeters: Double,
        isApproaching: Boolean = distanceMeters in 350.0..2500.0
    ): HsuehshanAdvice {
        val dirKey = if (direction.equals("N", ignoreCase = true)) "N" else "S"
        val dirLabel = if (dirKey == "N") "北上 (往台北)" else "南下 (往宜蘭)"
        val towards = if (dirKey == "N") "往台北" else "往宜蘭"

        // 若資料過期，背景非同步更新
        if (android.os.SystemClock.elapsedRealtime() - lastFetchTimestamp >= CACHE_DURATION_MS) {
            refreshAsync()
        }

        val root = cachedReport
        if (root == null || android.os.SystemClock.elapsedRealtime() - lastFetchTimestamp >= CACHE_DURATION_MS) {
            return fallbackAdvice(dirKey, dirLabel, towards, distanceMeters, isApproaching,
                if (root == null) TunnelObservationStatus.UNAVAILABLE else TunnelObservationStatus.STALE)
        }

        return parseAdviceFromJson(root, dirKey, distanceMeters, isApproaching)
    }

    internal fun parseAdviceFromJson(
        root: JSONObject,
        direction: String,
        distanceMeters: Double,
        isApproaching: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): HsuehshanAdvice {
        val dirKey = if (direction.equals("N", ignoreCase = true)) "N" else "S"
        val dirLabel = if (dirKey == "N") "北上 (往台北)" else "南下 (往宜蘭)"
        val towards = if (dirKey == "N") "往台北" else "往宜蘭"
        try {
            val dirObj = root.optJSONObject(dirKey) ?: return fallbackAdvice(dirKey, dirLabel, towards, distanceMeters, isApproaching)
            val dataTimeRaw = dirObj.optString("dataTime", "")
            val observationTime = runCatching {
                OffsetDateTime.parse(dataTimeRaw).toInstant().toEpochMilli()
            }.getOrNull() ?: return fallbackAdvice(dirKey, dirLabel, towards, distanceMeters, isApproaching)

            val recObj = dirObj.optJSONObject("recommend")
            val innerObj = dirObj.optJSONObject("inner")
            val outerObj = dirObj.optJSONObject("outer")

            val recLane = recObj?.optString("lane") ?: ""
            val recReason = recObj?.optString("reason", "行車較順暢") ?: "行車較順暢"
            val diffKmh = recObj?.optInt("diffKmh", 0) ?: 0
            val isSingleSide = recObj?.optBoolean("singleSide", false) == true

            val innerSpeed = if (innerObj != null && !innerObj.isNull("avgSpeed")) innerObj.optInt("avgSpeed", -1).takeIf { it >= 0 } else null
            val outerSpeed = if (outerObj != null && !outerObj.isNull("avgSpeed")) outerObj.optInt("avgSpeed", -1).takeIf { it >= 0 } else null
            val innerMin = if (innerObj != null && !innerObj.isNull("travelMin")) innerObj.optDouble("travelMin").takeIf { it.isFinite() && it > 0 } else null
            val outerMin = if (outerObj != null && !outerObj.isNull("travelMin")) outerObj.optDouble("travelMin").takeIf { it.isFinite() && it > 0 } else null

            val events = buildList {
                val evList = root.optJSONArray("events")
                if (evList != null) {
                    for (i in 0 until evList.length()) {
                        val ev = evList.optJSONObject(i) ?: continue
                        add(
                            ParsedTunnelEvent(
                                direction = ev.optString("direction", ""),
                                inTunnel = ev.optBoolean("inTunnel", false),
                                isConstruction = ev.optBoolean("isConstruction", false),
                                description = ev.optString("description", "").trim(),
                                blockedLanes = ev.optString("blockedLanes", "").trim()
                            )
                        )
                    }
                }
            }

            return buildAdvice(
                dirKey = dirKey,
                distanceMeters = distanceMeters,
                isApproaching = isApproaching,
                dataTimeRaw = dataTimeRaw,
                observationTimeMs = observationTime,
                nowMs = nowMs,
                recLane = recLane,
                recReason = recReason,
                diffKmh = diffKmh,
                isSingleSide = isSingleSide,
                innerSpeed = innerSpeed,
                outerSpeed = outerSpeed,
                innerMin = innerMin,
                outerMin = outerMin,
                events = events
            )
        } catch (e: Exception) {
            e.printStackTrace()
            return fallbackAdvice(dirKey, dirLabel, towards, distanceMeters, isApproaching)
        }
    }

    internal data class ParsedTunnelEvent(
        val direction: String,
        val inTunnel: Boolean,
        val isConstruction: Boolean,
        val description: String,
        val blockedLanes: String
    )

    internal fun buildAdvice(
        dirKey: String,
        distanceMeters: Double,
        isApproaching: Boolean,
        dataTimeRaw: String,
        observationTimeMs: Long,
        nowMs: Long,
        recLane: String,
        recReason: String,
        diffKmh: Int,
        isSingleSide: Boolean,
        innerSpeed: Int?,
        outerSpeed: Int?,
        innerMin: Double?,
        outerMin: Double?,
        events: List<ParsedTunnelEvent>
    ): HsuehshanAdvice {
        val dirLabel = if (dirKey == "N") "北上 (往台北)" else "南下 (往宜蘭)"
        val towards = if (dirKey == "N") "往台北" else "往宜蘭"
        if (nowMs - observationTimeMs !in 0..MAX_OBSERVATION_AGE_MS) {
            return fallbackAdvice(dirKey, dirLabel, towards, distanceMeters, isApproaching, TunnelObservationStatus.STALE)
        }
        if (recLane != "inner" && recLane != "outer") {
            return fallbackAdvice(dirKey, dirLabel, towards, distanceMeters, isApproaching)
        }
        val chosenSpeed = if (recLane == "inner") innerSpeed else outerSpeed
        if (chosenSpeed == null && !(isSingleSide && (innerSpeed != null || outerSpeed != null))) {
            return fallbackAdvice(dirKey, dirLabel, towards, distanceMeters, isApproaching)
        }
        if (!isSingleSide && (innerSpeed == null || outerSpeed == null)) {
            return fallbackAdvice(dirKey, dirLabel, towards, distanceMeters, isApproaching)
        }

        val recName = if (recLane == "inner") "內側車道" else "外側車道"
        val recSide = if (recLane == "inner") "左線" else "右線"
        val reason = if (diffKmh >= 3) "時速快 $diffKmh 公里" else recReason.ifBlank { "行車較順暢" }
        val travelMin = if (recLane == "inner") innerMin else outerMin

        var alertEvent: String? = null
        var constructionAlert: String? = null
        for (ev in events) {
            if (ev.inTunnel && (ev.direction == dirKey || ev.direction == "B")) {
                val laneNote = when {
                    ev.blockedLanes.contains("0") && ev.blockedLanes.contains("1") -> "雙線管制"
                    ev.blockedLanes.contains("0") -> "內側車道管制"
                    ev.blockedLanes.contains("1") -> "外側車道管制"
                    else -> ""
                }
                val fullText = listOf(laneNote, ev.description).filter { it.isNotBlank() }.joinToString(" · ")
                if (!ev.isConstruction) {
                    alertEvent = fullText
                    break
                } else if (constructionAlert == null && fullText.isNotBlank()) {
                    constructionAlert = fullText
                }
            }
        }
        if (alertEvent == null) {
            alertEvent = constructionAlert
        }

        val dataTime = dataTimeRaw.ifBlank { "--:--" }.let {
            if (it.length >= 16) it.substring(11, 16) else it
        }

        return HsuehshanAdvice(
            direction = dirKey,
            directionLabel = dirLabel,
            towards = towards,
            distanceToEntranceMeters = distanceMeters,
            recommendedLane = recLane,
            recommendedLaneName = recName,
            recommendedLaneSide = recSide,
            reason = reason,
            diffKmh = diffKmh,
            innerSpeedKmh = innerSpeed,
            outerSpeedKmh = outerSpeed,
            innerTravelMin = innerMin,
            outerTravelMin = outerMin,
            tunnelTravelMin = travelMin,
            alertEvent = alertEvent,
            isApproachingEntrance = isApproaching,
            dataTime = dataTime,
            observationStatus = TunnelObservationStatus.VALID
        )
    }

    private fun fallbackAdvice(
        dirKey: String,
        dirLabel: String,
        towards: String,
        distanceMeters: Double,
        isApproaching: Boolean,
        status: TunnelObservationStatus = TunnelObservationStatus.UNAVAILABLE
    ): HsuehshanAdvice {
        return HsuehshanAdvice(
            direction = dirKey,
            directionLabel = dirLabel,
            towards = towards,
            distanceToEntranceMeters = distanceMeters,
            isApproachingEntrance = isApproaching,
            observationStatus = status
        )
    }
}
