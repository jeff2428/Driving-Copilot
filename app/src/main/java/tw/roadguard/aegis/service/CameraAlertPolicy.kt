package tw.roadguard.aegis.service

import tw.roadguard.aegis.model.CameraAlertGroup
import tw.roadguard.aegis.model.CameraType
import tw.roadguard.aegis.model.RoadLevel
import tw.roadguard.aegis.model.SpeedCamera
import tw.roadguard.aegis.model.VoiceAlertMode
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 測速照相警報策略與幾何判定引擎 (Camera Alert Policy & Geometry Engine)
 * 負責國道/快速/高架立體分流、向量通過門閥、科技執法細分、以及兩階段語音詞組裝。
 */
internal object CameraAlertPolicy {
    data class Thresholds(val farMeters: Double, val nearMeters: Double, val beepMeters: Double)

    enum class TechType(val label: String) {
        RED_LIGHT("取締闖紅燈"),
        PEDESTRIAN("取締未禮讓行人"),
        ILLEGAL_TURN("取締違規轉彎與標線"),
        DOUBLE_WHITE_LINE("取締跨越雙白線"),
        ILLEGAL_PARKING("取締違規停車"),
        SPECIAL_LANE("取締佔用專用道"),
        GENERAL("多功能科技執法")
    }

    private val freewayName = Regex("國道[一二三四五六七八九十0-9]|國[一二三四五六七八九十0-9]|高速公路")
    private val elevatedRegex = Regex("高架|快速|台6[1-8]|台7[2-8]|台8[2-8]|市民大道高架|建國高架|新生高架|洲美|環河快|環東|水源快速")

    fun inferRoadLevel(address: String, directText: String = "", dept: String = ""): RoadLevel {
        val text = "$address $directText".trim()
        if (text.isEmpty()) return RoadLevel.UNKNOWN
        if (address.contains("隧道") && !address.contains("隧道口") && !address.contains("隧道前")) {
            return RoadLevel.TUNNEL
        }
        if (address.contains("橋下") || address.contains("平面") || address.contains("路口") ||
            address.contains("街口") || address.contains("巷口") || address.contains("機慢車") ||
            address.contains("方向")
        ) {
            return RoadLevel.GROUND
        }
        if (freewayName.containsMatchIn(address) || elevatedRegex.containsMatchIn(address) || dept.startsWith("國道")) {
            return RoadLevel.ELEVATED
        }
        if (listOf("路", "街", "巷", "段", "縣道", "鄉道", "省道", "台").any(address::contains)) {
            return RoadLevel.GROUND
        }
        return RoadLevel.UNKNOWN
    }

    /**
     * 依 OSM 行駛路層與照相點 roadLevel 進行跨層誤報壓制；
     * 若任一方為 UNKNOWN 或未命中 OSM 路網，則降級保留提醒（寧可多報不漏報）。
     */
    fun shouldSuppressByRoadLevel(currentRoadLevel: RoadLevel?, cameraRoadLevel: RoadLevel): Boolean {
        if (currentRoadLevel == null || currentRoadLevel == RoadLevel.UNKNOWN || cameraRoadLevel == RoadLevel.UNKNOWN) {
            return false
        }
        return (currentRoadLevel == RoadLevel.ELEVATED && cameraRoadLevel == RoadLevel.GROUND) ||
            (currentRoadLevel == RoadLevel.GROUND && cameraRoadLevel == RoadLevel.ELEVATED)
    }

    fun isFreeway(camera: SpeedCamera): Boolean {
        val road = camera.address
        // 排除引道、路口與機慢車道
        if (road.contains("路口") || road.contains("機慢車") || road.contains("方向")) return false
        return freewayName.containsMatchIn(road) || camera.city.startsWith("國道")
    }

    fun isElevatedRoad(camera: SpeedCamera): Boolean {
        val road = camera.address
        if (road.contains("路口") || road.contains("街口") || road.contains("巷口") || road.contains("平面") || road.contains("機慢車") || road.contains("橋下")) return false
        return elevatedRegex.containsMatchIn(road)
    }

    fun parseTechEnforcementType(camera: SpeedCamera): TechType {
        val text = camera.address + " " + camera.directText
        return when {
            text.contains("闖紅燈") || text.contains("紅燈") -> TechType.RED_LIGHT
            text.contains("不停讓") || text.contains("未禮讓") || text.contains("行人") -> TechType.PEDESTRIAN
            text.contains("雙白線") || text.contains("跨越") -> TechType.DOUBLE_WHITE_LINE
            text.contains("標誌") || text.contains("標線") || text.contains("轉彎") || text.contains("左轉") -> TechType.ILLEGAL_TURN
            text.contains("違停") || text.contains("停車") || text.contains("臨停") -> TechType.ILLEGAL_PARKING
            text.contains("公車") || text.contains("專用道") -> TechType.SPECIAL_LANE
            else -> TechType.GENERAL
        }
    }

    fun thresholds(camera: SpeedCamera, speedKmh: Int): Thresholds = when {
        isFreeway(camera) -> Thresholds(1000.0, 400.0, 550.0)
        camera.speedLimit >= 80 || speedKmh >= 80 -> Thresholds(900.0, 380.0, 550.0)
        camera.speedLimit >= 60 || speedKmh >= 60 -> Thresholds(600.0, 260.0, 400.0)
        else -> Thresholds(420.0, 180.0, 280.0)
    }

    fun lockRadiusMeters(camera: SpeedCamera, speedKmh: Int): Double {
        val originalRadius = when {
            camera.speedLimit >= 80 || speedKmh >= 82 -> 1150.0
            camera.speedLimit >= 60 || speedKmh >= 58 -> 750.0
            else -> 500.0
        }
        return maxOf(originalRadius, thresholds(camera, speedKmh).farMeters)
    }

    fun isOnNavigationCorridor(cameraDistance: Double?, vehicleDistance: Double?): Boolean =
        cameraDistance != null && vehicleDistance != null && cameraDistance <= 45.0 && vehicleDistance <= 55.0

    fun excludeAtLowSpeed(
        camera: SpeedCamera, speedKmh: Int, simulating: Boolean, insideTunnel: Boolean,
        alreadyApproaching: Boolean, onNavigationCorridor: Boolean
    ): Boolean {
        val isRamp = listOf("匝道", "出口", "入口", "交流道").any(camera.address::contains)
        return !simulating && !insideTunnel && speedKmh in 1..48 && camera.speedLimit >= 100 &&
            camera.address.contains("國道") && !isRamp && !alreadyApproaching && !onNavigationCorridor
    }

    /**
     * 法向量通過門閥 (Vector Pass Gate)：
     * 利用沿行進方向之投影距離 (alongTrack) 與橫向偏距 (crossTrack)，
     * 只有在車輛曾真實接近至特定門檻半徑且跨越垂直法平面 (alongTrack <= -5m) 時才判定通過，
     * 徹底杜絕山路急彎 (夾角瞬間轉為 >72°) 之提早誤鳴。
     */
    fun isCameraPassedByVector(
        currentDist: Double,
        relAngleDeg: Double,
        minApproachedDist: Double,
        isFreewayOrElevated: Boolean
    ): Boolean {
        val approachLimit = if (isFreewayOrElevated) 80.0 else 45.0
        // 車輛必須曾在有效物理門檻內逼近該相機
        if (minApproachedDist > approachLimit) return false

        val rad = Math.toRadians(relAngleDeg)
        val alongTrack = currentDist * cos(rad)
        val crossTrack = currentDist * sin(rad)

        // 1. 沿車頭行進方向已越過法平面 (<= -5.0m 在車尾方向) 且橫向偏距在道路寬度內 (<= 40m)
        val passedOrthogonal = alongTrack <= -5.0 && abs(crossTrack) <= 40.0
        // 2. 或極近距離 (<= 35m) 角度已完全轉向至側後方 (> 95度)
        val passedSide = relAngleDeg > 95.0 && currentDist <= 35.0

        return passedOrthogonal || passedSide
    }

    fun isFreewayPoliceHotspot(camera: SpeedCamera): Boolean {
        val text = camera.address + " " + camera.directText
        val hasHotspotKeyword = text.contains("經常出沒") || text.contains("雷射") ||
                text.contains("移動") || text.contains("流動") || text.contains("避車彎") || text.contains("三腳架")
        return (camera.type == CameraType.HOTSPOT && (isFreeway(camera) || hasHotspotKeyword)) ||
                (isFreeway(camera) && hasHotspotKeyword)
    }

    fun maxCrossTrackMeters(camera: SpeedCamera, distanceMeters: Double): Double {
        if (isFreewayPoliceHotspot(camera)) {
            return 35.0
        }
        return when {
            distanceMeters <= 350.0 -> 48.0
            distanceMeters <= 750.0 -> 75.0
            else -> 105.0
        }
    }

    fun distanceLabel(distanceMeters: Double): String = if (distanceMeters >= 1000.0) {
        String.format(Locale.TAIWAN, "前方 %.1f 公里", distanceMeters / 1000.0)
    } else {
        "前方 ${distanceMeters.roundToInt().coerceAtLeast(0)} 公尺"
    }

    /** 語音用距離：已取整到 50 公尺；1 公里以上講「1 公里」「1.5 公里」，不講「1.0 公里」。 */
    fun spokenDistance(roundedMeters: Int): String {
        if (roundedMeters < 1000) return "$roundedMeters 公尺"
        val km = roundedMeters / 1000.0
        val text = if (roundedMeters % 1000 == 0) "${roundedMeters / 1000}" else String.format(Locale.TAIWAN, "%.1f", km)
        return "$text 公里"
    }

    fun message(camera: SpeedCamera, stage: Int, distanceMeters: Double, isOver: Boolean): String {
        val meters = ((distanceMeters / 50).toInt() * 50).coerceAtLeast(50)
        val isFreewayHotspot = isFreewayPoliceHotspot(camera)
        if (isFreewayHotspot) {
            val dist = spokenDistance(meters)
            val speedStr = if (camera.speedLimit > 0) "，速限 ${camera.speedLimit}" else ""
            return when {
                isOver -> "警告！您已超速，前方 ${dist}警察駐點$speedStr，請立即減速！"
                stage == 1 -> "注意，前方 $dist，國道警察經常駐點$speedStr。"
                else -> "接近警察駐點，前方 $dist$speedStr。"
            }
        }
        val kind = when (camera.type) {
            CameraType.HOTSPOT -> "經常出沒移動式測速"
            CameraType.TECH -> {
                val techType = parseTechEnforcementType(camera)
                if (techType == TechType.GENERAL) "多功能科技執法" else "科技執法，${techType.label}"
            }
            CameraType.INTERVAL -> "區間測速"
            else -> camera.type.label
        }
        val prefix = if (stage == 1) "注意，" else if (isOver) "警告！" else "接近，"
        val warning = if (stage == 2 && isOver) "，您目前已超速，請立即減速！" else ""
        val speedStr = if (camera.speedLimit > 0) "，速限 ${camera.speedLimit} 公里" else ""
        return "${prefix}前方 $meters 公尺，$kind$speedStr$warning"
    }

    /**
     * TASK-MULTI-03：兩支測速群組同時出現時的合併語音句型（O-12）。
     *  - 速限相同：「注意，前方連續兩處取締，速限 100：400 公尺固定測速，700 公尺警察駐點。」
     *  - 速限不同：「注意，前方連續兩處取締：400 公尺固定測速，速限 110；700 公尺警察駐點，速限 90。」
     *  - 超速時開頭改為「警告！您已超速，」。
     */
    fun combinedMessage(first: CameraAlertGroup, second: CameraAlertGroup, isOver: Boolean): String {
        val m1 = ((first.distanceMeters / 50).toInt() * 50).coerceAtLeast(50)
        val m2 = ((second.distanceMeters / 50).toInt() * 50).coerceAtLeast(50)
        val d1 = spokenDistance(m1)
        val d2 = spokenDistance(m2)
        val prefix = if (isOver) "警告！您已超速，" else "注意，"
        return if (first.speedLimit == second.speedLimit) {
            "${prefix}前方連續兩處取締，速限 ${first.speedLimit}：$d1${first.typeLabel}，$d2${second.typeLabel}。"
        } else {
            "${prefix}前方連續兩處取締：$d1${first.typeLabel}，速限 ${first.speedLimit}；$d2${second.typeLabel}，速限 ${second.speedLimit}。"
        }
    }

    data class VoiceAction(
        val playTone: Boolean,
        val urgentTone: Boolean,
        val speechText: String?
    )

    fun isSpeedCameraType(type: CameraType): Boolean =
        type != CameraType.TECH

    fun conciseTechMessage(camera: SpeedCamera, distanceMeters: Double, isOver: Boolean): String {
        val meters = ((distanceMeters / 50).toInt() * 50).coerceAtLeast(50)
        val dist = spokenDistance(meters)
        val techType = parseTechEnforcementType(camera)
        val kind = if (techType == TechType.GENERAL) "科技執法" else techType.label
        val tail = if (isOver) "，請減速" else "，請注意"
        return "前方 $dist，$kind$tail"
    }

    /**
     * 依語音模式（精簡／完整／僅提示音）決定本次階段切換要播放的提示音與語音內容。
     */
    fun resolveVoiceAction(
        mode: VoiceAlertMode,
        camera: SpeedCamera,
        stage: Int,
        distanceMeters: Double,
        isOver: Boolean,
        fullMessage: String
    ): VoiceAction {
        if (stage <= 0) return VoiceAction(playTone = false, urgentTone = false, speechText = null)
        return when (mode) {
            VoiceAlertMode.BEEP_ONLY -> VoiceAction(playTone = true, urgentTone = isOver, speechText = null)
            VoiceAlertMode.FULL -> VoiceAction(playTone = true, urgentTone = isOver, speechText = fullMessage)
            VoiceAlertMode.CONCISE -> {
                if (isSpeedCameraType(camera.type)) {
                    when {
                        isOver -> VoiceAction(playTone = true, urgentTone = true, speechText = "請減速！")
                        stage == 1 -> VoiceAction(playTone = true, urgentTone = false, speechText = null)
                        else -> VoiceAction(playTone = false, urgentTone = false, speechText = null)
                    }
                } else {
                    VoiceAction(
                        playTone = true,
                        urgentTone = isOver,
                        speechText = conciseTechMessage(camera, distanceMeters, isOver)
                    )
                }
            }
        }
    }
}

/**
 * 連續超速防抖確認器：須持續超速達指定時間（預設 3 秒）才確認為超速，防止單次 GPS 跳點誤報。
 */
internal class OverspeedDebouncer(private val confirmDurationMs: Long = 3_000L) {
    private var overspeedStartMs: Long? = null

    fun update(rawOverspeed: Boolean, nowMs: Long, immediate: Boolean = false): Boolean {
        if (!rawOverspeed) {
            overspeedStartMs = null
            return false
        }
        if (immediate) {
            if (overspeedStartMs == null) overspeedStartMs = nowMs
            return true
        }
        val start = overspeedStartMs ?: run {
            overspeedStartMs = nowMs
            nowMs
        }
        return (nowMs - start) >= confirmDurationMs
    }

    fun reset() {
        overspeedStartMs = null
    }
}

/**
 * A null result suppresses all alerts; zero allows a recurring overspeed beep without repeating speech.
 *
 * TASK-CURVE-04：是否「正在遠離」改看趨勢——距離連續 3 次變大（每次 > 1 m），或比最近距離多 30 m 以上才略過。
 * 舊版「比上次多 6 m 就整次略過」會被彎道與單次 GPS 抖動觸發，連嗶聲一起消失。
 */
internal class CameraAlertTracker {
    private val stages = ConcurrentHashMap<String, Int>()
    private val distances = ConcurrentHashMap<String, Double>()
    private val minDistances = ConcurrentHashMap<String, Double>()
    private val increases = ConcurrentHashMap<String, Int>()

    fun update(camera: SpeedCamera, distanceMeters: Double, speedKmh: Int): Int? {
        val previousDistance = distances.put(camera.id, distanceMeters)
        val minDistance = minOf(minDistances[camera.id] ?: distanceMeters, distanceMeters)
        minDistances[camera.id] = minDistance
        val increasing = if (previousDistance != null && distanceMeters > previousDistance + 1.0) {
            (increases[camera.id] ?: 0) + 1
        } else 0
        increases[camera.id] = increasing
        if (increasing >= 3 || distanceMeters > minDistance + 30.0) return null
        val thresholds = CameraAlertPolicy.thresholds(camera, speedKmh)
        val stage = when {
            distanceMeters <= thresholds.nearMeters -> 2
            distanceMeters <= thresholds.farMeters -> 1
            else -> return null
        }
        if (stage <= (stages[camera.id] ?: 0)) return 0
        stages[camera.id] = stage
        return stage
    }

    fun currentStage(cameraId: String): Int = stages[cameraId] ?: 0

    /**
     * TASK-MULTI-03：第一組播報合併語音時，將第二組標記為已播第一階段（之後只再播第二階段，不重複）。
     */
    fun markStage1Announced(cameraId: String, distanceMeters: Double) {
        stages.compute(cameraId) { _, prev -> maxOf(prev ?: 0, 1) }
        distances[cameraId] = distanceMeters
        minDistances[cameraId] = minOf(minDistances[cameraId] ?: distanceMeters, distanceMeters)
        increases[cameraId] = 0
    }

    /** 清除單一測速點的播報記憶（確認通過並離開後、或不重複提醒記憶到期時呼叫）。 */
    fun forget(cameraId: String) {
        stages.remove(cameraId)
        distances.remove(cameraId)
        minDistances.remove(cameraId)
        increases.remove(cameraId)
    }

    fun clear() {
        stages.clear()
        distances.clear()
        minDistances.clear()
        increases.clear()
    }
}
