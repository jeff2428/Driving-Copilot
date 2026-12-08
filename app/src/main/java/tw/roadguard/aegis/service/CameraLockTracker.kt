package tw.roadguard.aegis.service

import tw.roadguard.aegis.data.ApproachPathRepository.ApproachPath
import tw.roadguard.aegis.model.SpeedCamera
import kotlin.math.cos

/**
 * 測速點鎖定追蹤器（TASK-CURVE-01 / CURVE-03）。純 Kotlin，不依賴 Android，可直接單元測試。
 *
 * 舊版每次定位都重新判斷測速點是否在正前方，彎道上測速點會被前向錐形或走廊濾掉，
 * 再被「消失即通過」誤判成已通過（播叮咚並冷卻），路轉直後又重新提醒。
 *
 * 這裡改為：
 *  - 鎖定：只在第一次鎖定時檢查前向錐形與走廊（[inForwardCorridor]）。
 *  - 維持：鎖定後不再重算錐形與走廊。
 *  - 結束：只有以下四種情況才結束，只有「確認通過」會播叮咚。
 *      PASSED       曾接近到 80 m（國道／高架）或 45 m（其他）內，距離連續變大，且測速點已在車尾方向。
 *      LEFT_ROUTE   距離比最近距離多 120 m 且連續變大；或夾角 > 100°、距離 > 60 m 且從未接近到通過門檻。
 *      NOT_IN_LANE  距離 ≤ 250 m 時，車道延伸線到測速點的偏距持續 4 秒 > 80 m（O-13：寧可多報，固定 80 m）。
 *      TIMEOUT      行駛中鎖定累計超過 180 秒（停車等紅燈不計時）。
 *  - 不重複提醒：結束後記住 10 分鐘；期間只有距離比結束時再縮短 200 m 以上（例如迴轉）才能重新鎖定。
 */
internal class CameraLockTracker {

    enum class EndReason { PASSED, LEFT_ROUTE, NOT_IN_LANE, TIMEOUT, MISSING }

    /** 某一次定位時，車輛相對於測速點的幾何量。 */
    data class Observation(
        /** 車輛到測速點的直線距離（公尺）。 */
        val distanceMeters: Double,
        /** 車頭方向與「車輛→測速點」方位的夾角，0–180°。 */
        val relativeAngleDeg: Double,
        /** 車道延伸線到測速點的橫向偏距（公尺）；測速點在車尾方向時為 +∞。 */
        val residualMeters: Double
    ) {
        /** 沿車頭方向的投影距離；≤ 0 代表測速點已在車尾方向。 */
        val alongTrackMeters: Double get() = distanceMeters * cos(Math.toRadians(relativeAngleDeg))

        companion object {
            /** 以直線車道延伸線計算偏距（尚未使用曲率預測，見 TASK-CURVE-02）。 */
            fun straight(distanceMeters: Double, relativeAngleDeg: Double): Observation {
                val along = distanceMeters * cos(Math.toRadians(relativeAngleDeg))
                val residual = if (along > 0.0) {
                    kotlin.math.abs(distanceMeters * kotlin.math.sin(Math.toRadians(relativeAngleDeg)))
                } else {
                    Double.POSITIVE_INFINITY
                }
                return Observation(distanceMeters, relativeAngleDeg, residual)
            }
        }
    }

    class Lock internal constructor(
        val camera: SpeedCamera,
        val lockedAtMs: Long,
        distance: Double,
        relativeAngle: Double,
        var matchedPath: ApproachPath? = null
    ) {
        var lastDistanceMeters: Double = distance; internal set
        var lastRelativeAngleDeg: Double = relativeAngle; internal set
        var minDistanceMeters: Double = distance; internal set
        internal var increasingCount = 0
        internal var offPathCount = 0
        internal var badSinceMs: Long? = null
        internal var movingMs = 0L
        internal var lastUpdateMs = lockedAtMs
    }

    data class Ended(val camera: SpeedCamera, val reason: EndReason, val distanceMeters: Double)

    private class Memory(val endDistanceMeters: Double, val endedAtMs: Long, val reason: EndReason) {
        var stagesForgotten = false
    }

    private val locks = LinkedHashMap<String, Lock>()
    private val memory = HashMap<String, Memory>()

    fun isLocked(cameraId: String): Boolean = locks.containsKey(cameraId)

    fun lockedIds(): List<String> = locks.keys.toList()

    fun dismissDisabledAlert(cameraId: String) {
        locks.remove(cameraId)
    }

    fun lockOf(cameraId: String): Lock? = locks[cameraId]

    /** 目前距離最近的鎖定測速點（作為主要提醒對象）。 */
    fun primary(): Lock? = locks.values.minByOrNull { it.lastDistanceMeters }

    /** 沒有鎖定、且不在「不重複提醒」記憶中（或已超過 10 分鐘／離開 2 公里／已迴轉再次接近）時才能鎖定。 */
    fun canLock(cameraId: String, distanceMeters: Double, nowMs: Long): Boolean {
        if (locks.containsKey(cameraId)) return false
        val mem = memory[cameraId] ?: return true
        if (nowMs - mem.endedAtMs >= MEMORY_MS) return true
        if (distanceMeters >= COOLDOWN_DISTANCE_METERS) return true
        return distanceMeters <= mem.endDistanceMeters - RELOCK_SHRINK_METERS
    }

    fun lock(camera: SpeedCamera, observation: Observation, nowMs: Long): Lock {
        memory.remove(camera.id)
        val lock = Lock(camera, nowMs, observation.distanceMeters, observation.relativeAngleDeg)
        locks[camera.id] = lock
        return lock
    }

    /** TASK-OSM-04：以 OpenStreetMap 接近路段鎖定測速點，距離改用沿路剩餘距離。 */
    fun lockOnPath(camera: SpeedCamera, match: PathMatcher.PathMatch, nowMs: Long): Lock {
        memory.remove(camera.id)
        val lock = Lock(
            camera = camera,
            lockedAtMs = nowMs,
            distance = match.remainingAlongRoadMeters,
            relativeAngle = match.headingDiffDeg,
            matchedPath = match.path
        )
        locks[camera.id] = lock
        return lock
    }

    /**
     * TASK-OSM-04：更新已透過接近路段鎖定的測速點。
     *  - 投影越過路段終點 -> PASSED（播叮咚）
     *  - 偏離路段 > 60 m 或連續 3 次不在路段上 -> LEFT_ROUTE（靜默解除）
     *  - 行駛中逾時 180 秒 -> TIMEOUT（靜默解除）
     */
    fun updateOnPath(
        cameraId: String,
        match: PathMatcher.PathMatch?,
        speedKmh: Int,
        nowMs: Long
    ): Ended? {
        val lock = locks[cameraId] ?: return null
        if (match == null) return end(lock, EndReason.MISSING, lock.lastDistanceMeters, nowMs)

        val dt = (nowMs - lock.lastUpdateMs).coerceIn(0L, MAX_STEP_MS)
        if (speedKmh >= MOVING_SPEED_KMH) lock.movingMs += dt
        lock.lastUpdateMs = nowMs

        if (match.passedEndpoint) {
            lock.lastDistanceMeters = 0.0
            lock.minDistanceMeters = 0.0
            return end(lock, EndReason.PASSED, 0.0, nowMs)
        }

        val rem = match.remainingAlongRoadMeters
        lock.minDistanceMeters = minOf(lock.minDistanceMeters, rem)
        lock.lastDistanceMeters = rem
        lock.lastRelativeAngleDeg = match.headingDiffDeg

        if (match.isFarOffPath) {
            return end(lock, EndReason.LEFT_ROUTE, rem, nowMs)
        }
        if (!match.isOnPath) {
            lock.offPathCount++
            if (lock.offPathCount >= OFF_PATH_MAX_TICKS) {
                return end(lock, EndReason.LEFT_ROUTE, rem, nowMs)
            }
        } else {
            lock.offPathCount = 0
        }

        if (lock.movingMs >= TIMEOUT_MOVING_MS) {
            return end(lock, EndReason.TIMEOUT, rem, nowMs)
        }
        return null
    }

    /** TASK-OSM-04：隧道或 GPS 中斷時，以最後車速沿接近路段推估剩餘距離。 */
    fun advanceDeadReckoning(cameraId: String, speedKmh: Int, nowMs: Long) {
        val lock = locks[cameraId] ?: return
        val dtSec = (nowMs - lock.lastUpdateMs).coerceIn(0L, MAX_STEP_MS) / 1000.0
        lock.lastUpdateMs = nowMs
        if (speedKmh >= MOVING_SPEED_KMH && dtSec > 0.0) {
            val deltaM = (speedKmh / 3.6) * dtSec
            lock.lastDistanceMeters = (lock.lastDistanceMeters - deltaM).coerceAtLeast(5.0)
            lock.minDistanceMeters = minOf(lock.minDistanceMeters, lock.lastDistanceMeters)
        }
    }

    /**
     * 以最新定位更新一支已鎖定的測速點。回傳非 null 代表鎖定結束（呼叫端依 reason 決定是否播叮咚）。
     *
     * @param observation null 代表圖資中已找不到這支測速點。
     * @param headingReliable 車速太低或沒有航向時為 false，此時不依夾角與偏距判定結束。
     * @param corridorMeters 這支測速點原本的橫向走廊寬度（國道警察點 35 m 等）。
     */
    fun update(
        cameraId: String,
        observation: Observation?,
        speedKmh: Int,
        isFreewayOrElevated: Boolean,
        corridorMeters: Double,
        headingReliable: Boolean,
        nowMs: Long
    ): Ended? {
        val lock = locks[cameraId] ?: return null
        if (observation == null) return end(lock, EndReason.MISSING, lock.lastDistanceMeters, nowMs)

        val d = observation.distanceMeters
        val dt = (nowMs - lock.lastUpdateMs).coerceIn(0L, MAX_STEP_MS)
        if (speedKmh >= MOVING_SPEED_KMH) lock.movingMs += dt
        lock.lastUpdateMs = nowMs

        when {
            d < lock.minDistanceMeters - 1.0 -> lock.increasingCount = 0
            d > lock.minDistanceMeters + 3.0 -> lock.increasingCount++
        }
        lock.minDistanceMeters = minOf(lock.minDistanceMeters, d)
        lock.lastDistanceMeters = d
        lock.lastRelativeAngleDeg = observation.relativeAngleDeg

        val passLimit = if (isFreewayOrElevated) PASS_LIMIT_FREEWAY else PASS_LIMIT_OTHER
        val neverApproached = lock.minDistanceMeters > passLimit

        if (headingReliable) {
            val offLane = d <= NOT_IN_LANE_RADIUS &&
                observation.residualMeters > maxOf(NOT_IN_LANE_RESIDUAL, corridorMeters)
            lock.badSinceMs = if (offLane) (lock.badSinceMs ?: nowMs) else null
        }

        return when {
            !neverApproached && lock.increasingCount >= 2 && observation.alongTrackMeters <= 0.0 ->
                end(lock, EndReason.PASSED, d, nowMs)
            headingReliable && lock.badSinceMs != null && nowMs - lock.badSinceMs!! >= NOT_IN_LANE_MS ->
                end(lock, EndReason.NOT_IN_LANE, d, nowMs)
            (d > lock.minDistanceMeters + LEFT_ROUTE_EXTRA && lock.increasingCount >= 3) ||
                (headingReliable && observation.relativeAngleDeg > 100.0 && d > 60.0 && neverApproached) ->
                end(lock, EndReason.LEFT_ROUTE, d, nowMs)
            lock.movingMs >= TIMEOUT_MOVING_MS -> end(lock, EndReason.TIMEOUT, d, nowMs)
            else -> null
        }
    }

    private fun end(lock: Lock, reason: EndReason, distance: Double, nowMs: Long): Ended {
        locks.remove(lock.camera.id)
        memory[lock.camera.id] = Memory(distance, nowMs, reason)
        return Ended(lock.camera, reason, distance)
    }

    /** 已確認通過、且尚未清除語音階段記憶的測速點 id（呼叫端在離開 500 m 以上後清除）。 */
    fun passedAwaitingStageForget(): List<String> =
        memory.filter { it.value.reason == EndReason.PASSED && !it.value.stagesForgotten }.keys.toList()

    fun markStagesForgotten(cameraId: String) {
        memory[cameraId]?.stagesForgotten = true
    }

    /** 移除過期記憶（滿 10 分鐘或已離開 2 公里），回傳過期的 id（呼叫端應同步清除這些測速點的語音階段記憶）。 */
    fun expireMemory(nowMs: Long, currentLat: Double? = null, currentLng: Double? = null, cameraLookup: ((String) -> SpeedCamera?)? = null): List<String> {
        val expired = memory.filter { (id, mem) ->
            val timeExpired = nowMs - mem.endedAtMs >= MEMORY_MS
            val distanceExpired = if (currentLat != null && currentLng != null && cameraLookup != null) {
                val cam = cameraLookup(id)
                cam != null && tw.roadguard.aegis.model.GeoUtils.distanceMeters(currentLat, currentLng, cam.lat, cam.lng) >= COOLDOWN_DISTANCE_METERS
            } else false
            timeExpired || distanceExpired
        }.keys.toList()
        expired.forEach { memory.remove(it) }
        return expired
    }

    fun reset() {
        locks.clear()
        memory.clear()
    }

    companion object {
        const val PASS_LIMIT_FREEWAY = 80.0
        const val PASS_LIMIT_OTHER = 45.0
        const val LEFT_ROUTE_EXTRA = 120.0
        const val NOT_IN_LANE_RADIUS = 250.0
        const val NOT_IN_LANE_RESIDUAL = 80.0
        const val NOT_IN_LANE_MS = 4_000L
        const val TIMEOUT_MOVING_MS = 180_000L
        const val MEMORY_MS = 600_000L
        const val COOLDOWN_DISTANCE_METERS = 2_000.0
        const val RELOCK_SHRINK_METERS = 200.0
        const val STAGE_FORGET_DISTANCE = 500.0
        const val MOVING_SPEED_KMH = 5
        const val OFF_PATH_MAX_TICKS = 3
        private const val MAX_STEP_MS = 5_000L

        /** 前向錐形角度上限（與 v2.0.23 相同）。 */
        fun maxConeAngle(distanceMeters: Double): Double = when {
            distanceMeters <= 350.0 -> 35.0
            distanceMeters <= 750.0 -> 40.0
            else -> 45.0
        }

        /** 第一次鎖定的條件：在前向錐形內，且橫向偏距在走廊內。 */
        fun inForwardCorridor(camera: SpeedCamera, distanceMeters: Double, relativeAngleDeg: Double, crossTrackMeters: Double): Boolean =
            relativeAngleDeg <= maxConeAngle(distanceMeters) &&
                crossTrackMeters <= CameraAlertPolicy.maxCrossTrackMeters(camera, distanceMeters)

        fun isFreewayOrElevated(camera: SpeedCamera): Boolean =
            CameraAlertPolicy.isFreeway(camera) || CameraAlertPolicy.isElevatedRoad(camera)
    }
}
