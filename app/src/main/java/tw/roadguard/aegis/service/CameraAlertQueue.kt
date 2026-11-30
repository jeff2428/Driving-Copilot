package tw.roadguard.aegis.service

import tw.roadguard.aegis.model.CameraAlertGroup
import tw.roadguard.aegis.model.CameraType
import tw.roadguard.aegis.model.GeoUtils
import tw.roadguard.aegis.model.ScoredCamera
import tw.roadguard.aegis.model.SpeedCamera
import kotlin.math.abs

/**
 * TASK-MULTI-01：選出同時提醒的測速點群組（純 Kotlin，不依賴 Android）。
 *  - 合併：同方向且相距 <= 60 公尺的點合為一組，速限取較低者，類型文字以「＋」串接。
 *  - 第一組：最近、且在 lockRadiusMeters 內（或已鎖定）的群組。
 *  - 第二組：第一組之後的下一個群組，且距離在它自己的 thresholds().farMeters 內（O-10 = 最多 2 支，O-11）。
 */
internal object CameraAlertQueue {

    const val MERGE_DISTANCE_METERS = 60.0
    const val MAX_ALERT_GROUPS = 2

    fun displayTypeLabel(type: CameraType): String = when (type) {
        CameraType.HOTSPOT -> "警察駐點"
        CameraType.FIXED -> "固定測速"
        CameraType.TECH -> "科技執法"
        CameraType.INTERVAL -> "區間測速"
        CameraType.CUSTOM -> "自訂測速點"
    }

    fun selectAlertGroups(
        candidates: List<ScoredCamera>,
        speedKmh: Int,
        lockedIds: Set<String> = emptySet()
    ): List<CameraAlertGroup> {
        if (candidates.isEmpty()) return emptyList()
        val sorted = candidates.sortedBy { it.distanceMeters }

        // 1. 將相距 <= 60 公尺的候選點合併為群組
        val buckets = ArrayList<MutableList<ScoredCamera>>()
        for (sc in sorted) {
            val existingBucket = buckets.firstOrNull { bucket ->
                val head = bucket.first()
                isWithinMergeRadius(head, sc)
            }
            if (existingBucket != null) {
                existingBucket.add(sc)
            } else {
                buckets.add(mutableListOf(sc))
            }
        }

        val groups = buckets.map { bucket ->
            val primary = bucket.first()
            val minLimit = bucket.minOf { it.camera.speedLimit }
            val mergedLabel = bucket.map { displayTypeLabel(it.camera.type) }.distinct().joinToString("＋")
            CameraAlertGroup(
                primaryCamera = primary.camera,
                memberIds = bucket.map { it.camera.id },
                distanceMeters = primary.distanceMeters,
                relativeAngleDeg = primary.relativeAngleDeg,
                speedLimit = minLimit,
                typeLabel = mergedLabel
            )
        }

        // 2. 第一組：最近且在 lockRadiusMeters 內（或已鎖定）的群組
        val firstIdx = groups.indexOfFirst { g ->
            g.memberIds.any { it in lockedIds } ||
                g.distanceMeters <= CameraAlertPolicy.lockRadiusMeters(g.primaryCamera, speedKmh)
        }
        if (firstIdx < 0) return emptyList()

        val firstGroup = groups[firstIdx]
        val result = ArrayList<CameraAlertGroup>(MAX_ALERT_GROUPS)
        result.add(firstGroup)

        // 3. 第二組：第一組之後的下一個群組，且距離在它自己的第一階段預警距離 farMeters 內（O-11）
        if (firstIdx + 1 < groups.size) {
            val nextGroup = groups[firstIdx + 1]
            val nextFar = CameraAlertPolicy.thresholds(nextGroup.primaryCamera, speedKmh).farMeters
            if (nextGroup.memberIds.any { it in lockedIds } || nextGroup.distanceMeters <= nextFar) {
                result.add(nextGroup)
            }
        }
        return result
    }

    /**
     * 計算目前生效的超速判定速限（TASK-MULTI-02 / 10.4 情境 6）：
     * - 已進入第二階段距離（distanceMeters <= thresholds.nearMeters）的群組中，取最低速限；
     * - 若尚無任何群組進入第二階段，則以第一組的速限為準。
     */
    fun effectiveSpeedLimit(groups: List<CameraAlertGroup>, speedKmh: Int): Int? {
        if (groups.isEmpty()) return null
        val inStage2 = groups.filter { g ->
            g.distanceMeters <= CameraAlertPolicy.thresholds(g.primaryCamera, speedKmh).nearMeters
        }
        return if (inStage2.isNotEmpty()) {
            inStage2.minOf { it.speedLimit }
        } else {
            groups.first().speedLimit
        }
    }

    private fun isWithinMergeRadius(a: ScoredCamera, b: ScoredCamera): Boolean {
        val distDiff = abs(a.distanceMeters - b.distanceMeters)
        val coordDist = GeoUtils.distanceMeters(a.camera.lat, a.camera.lng, b.camera.lat, b.camera.lng)
        val sep = if (coordDist < 0.1 && distDiff > 0.1) distDiff else maxOf(coordDist, distDiff)
        return sep <= MERGE_DISTANCE_METERS
    }
}
