package tw.roadguard.aegis.service

import tw.roadguard.aegis.data.ApproachPathRepository.ApproachPath
import tw.roadguard.aegis.data.ApproachPathRepository.ApproachPathIndex
import tw.roadguard.aegis.model.GeoUtils
import kotlin.math.cos

/**
 * TASK-OSM-04：將車輛即時定位與航向比對 OpenStreetMap 測速點接近路段，
 * 計算精確的「沿路剩餘距離」並判定是否仍在路段上或已越過終點。
 */
internal object PathMatcher {

    const val ON_PATH_DISTANCE_M = 25.0
    const val OFF_PATH_RELEASE_DISTANCE_M = 60.0
    const val MAX_HEADING_DIFF_DEG = 35.0
    const val MIN_RELIABLE_HEADING_SPEED_KMH = 10

    data class PathMatch(
        val cameraKey: String,
        val path: ApproachPath,
        val lateralDistanceMeters: Double,
        val remainingAlongRoadMeters: Double,
        val segmentBearingDeg: Double,
        val headingDiffDeg: Double,
        val isOnPath: Boolean,
        val isFarOffPath: Boolean,
        val passedEndpoint: Boolean
    )

    /**
     * 從格網索引找出目前車輛所在的所有有效接近路段（已在路段上、航向相符且尚未越過終點）。
     * 若同一支測速點有多條接近路段（例如雙向），只回傳橫向距離最近的一條。
     */
    fun findCandidateMatches(
        index: ApproachPathIndex,
        lat: Double,
        lng: Double,
        bearingDeg: Float,
        speedKmh: Int,
        accuracyMeters: Float = 0f
    ): List<PathMatch> {
        val nearby = index.queryNearby(lat, lng)
        if (nearby.isEmpty()) return emptyList()

        val byCamera = LinkedHashMap<String, PathMatch>()
        for (path in nearby) {
            val match = evaluatePath(
                path = path,
                lat = lat,
                lng = lng,
                bearingDeg = bearingDeg,
                speedKmh = speedKmh,
                accuracyMeters = accuracyMeters,
                requireHeadingForInitialMatch = true
            )
            if (!match.isOnPath || match.passedEndpoint) continue
            val prev = byCamera[path.cameraKey]
            if (prev == null || match.lateralDistanceMeters < prev.lateralDistanceMeters) {
                byCamera[path.cameraKey] = match
            }
        }
        return byCamera.values.sortedBy { it.remainingAlongRoadMeters }
    }

    /**
     * 評估車輛相對於單一接近路段的投影狀態。
     * @param requireHeadingForInitialMatch 第一次鎖定時即使低速也要求航向一致；已鎖定時低於 10 km/h 不因航向亂跳而解除。
     */
    fun evaluatePath(
        path: ApproachPath,
        lat: Double,
        lng: Double,
        bearingDeg: Float,
        speedKmh: Int,
        accuracyMeters: Float = 0f,
        requireHeadingForInitialMatch: Boolean = false
    ): PathMatch {
        val n = path.lats.size
        require(n >= 2) { "ApproachPath must have at least 2 vertices" }

        val thresholdM = maxOf(ON_PATH_DISTANCE_M, accuracyMeters.toDouble())
        val headingReliable = requireHeadingForInitialMatch || speedKmh >= MIN_RELIABLE_HEADING_SPEED_KMH

        // 1. 先檢查各折線段的投影，挑出橫向距離最近（且優先滿足航向差 <= 35°）的線段
        var bestAlignedLatDist = Double.POSITIVE_INFINITY
        var bestAlignedRemDist = Double.POSITIVE_INFINITY
        var bestAlignedSegBrg = path.travelBearing.toDouble()
        var bestAlignedHdgDiff = 180.0

        var bestAnyLatDist = Double.POSITIVE_INFINITY
        var bestAnyRemDist = Double.POSITIVE_INFINITY
        var bestAnySegBrg = path.travelBearing.toDouble()
        var bestAnyHdgDiff = 180.0

        val totalLen = path.totalPolyLengthMeters

        for (i in 0 until n - 1) {
            val aLat = path.lats[i]
            val aLng = path.lngs[i]
            val bLat = path.lats[i + 1]
            val bLng = path.lngs[i + 1]
            val segLen = (path.cumDistMeters[i + 1] - path.cumDistMeters[i]).coerceAtLeast(0.0)

            val cosLat = cos(Math.toRadians((aLat + bLat) * 0.5))
            val dx = (bLng - aLng) * cosLat
            val dy = bLat - aLat
            val lenSq = dx * dx + dy * dy
            val rawT = if (lenSq <= 1e-16) {
                0.0
            } else {
                val px = (lng - aLng) * cosLat
                val py = lat - aLat
                (px * dx + py * dy) / lenSq
            }

            // 若是最後一段且投影已越過終點 (rawT > 1.0)
            if (i == n - 2 && rawT > 1.0 && segLen > 0.0) {
                val overshootM = (rawT - 1.0) * segLen
                val extLat = aLat + rawT * (bLat - aLat)
                val extLng = aLng + rawT * (bLng - aLng)
                val perpDist = GeoUtils.distanceMeters(lat, lng, extLat, extLng)
                val segBrg = GeoUtils.bearingDeg(aLat, aLng, bLat, bLng)
                val hdgDiff = GeoUtils.angleDiff(bearingDeg.toDouble(), segBrg)
                if (overshootM in 0.5..120.0 && perpDist <= OFF_PATH_RELEASE_DISTANCE_M) {
                    return PathMatch(
                        cameraKey = path.cameraKey,
                        path = path,
                        lateralDistanceMeters = perpDist,
                        remainingAlongRoadMeters = 0.0,
                        segmentBearingDeg = segBrg,
                        headingDiffDeg = hdgDiff,
                        isOnPath = false,
                        isFarOffPath = perpDist > OFF_PATH_RELEASE_DISTANCE_M,
                        passedEndpoint = true
                    )
                }
            }

            val t = rawT.coerceIn(0.0, 1.0)
            val projLat = aLat + t * (bLat - aLat)
            val projLng = aLng + t * (bLng - aLng)
            val latDist = GeoUtils.distanceMeters(lat, lng, projLat, projLng)
            val alongFromStart = path.cumDistMeters[i] + t * segLen
            val remDist = (totalLen - alongFromStart).coerceAtLeast(0.0)
            val segBrg = GeoUtils.bearingDeg(aLat, aLng, bLat, bLng)
            val hdgDiff = GeoUtils.angleDiff(bearingDeg.toDouble(), segBrg)

            if (latDist < bestAnyLatDist) {
                bestAnyLatDist = latDist
                bestAnyRemDist = remDist
                bestAnySegBrg = segBrg
                bestAnyHdgDiff = hdgDiff
            }
            if (hdgDiff <= MAX_HEADING_DIFF_DEG && latDist < bestAlignedLatDist) {
                bestAlignedLatDist = latDist
                bestAlignedRemDist = remDist
                bestAlignedSegBrg = segBrg
                bestAlignedHdgDiff = hdgDiff
            }
        }

        val useAligned = bestAlignedLatDist <= thresholdM
        val finalLatDist = if (useAligned) bestAlignedLatDist else bestAnyLatDist
        val finalRemDist = if (useAligned) bestAlignedRemDist else bestAnyRemDist
        val finalSegBrg = if (useAligned) bestAlignedSegBrg else bestAnySegBrg
        val finalHdgDiff = if (useAligned) bestAlignedHdgDiff else bestAnyHdgDiff

        val isOnPath = finalLatDist <= thresholdM && (!headingReliable || finalHdgDiff <= MAX_HEADING_DIFF_DEG)
        return PathMatch(
            cameraKey = path.cameraKey,
            path = path,
            lateralDistanceMeters = finalLatDist,
            remainingAlongRoadMeters = finalRemDist,
            segmentBearingDeg = finalSegBrg,
            headingDiffDeg = finalHdgDiff,
            isOnPath = isOnPath,
            isFarOffPath = finalLatDist > OFF_PATH_RELEASE_DISTANCE_M,
            passedEndpoint = false
        )
    }
}
