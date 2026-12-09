package tw.roadguard.aegis.data

import tw.roadguard.aegis.model.GeoUtils

/**
 * 台灣國道主要長隧道靜態註冊表。
 * 統一管理雪山隧道（使用 hsuehshan-tunnel.pages.dev 即時車道資料）與其餘 9 座國道多車道長隧道（使用高公局 VD Live + 警廣單車道施工/事故融合）。
 */
object FreewayTunnelRegistry {

    data class EntranceSpec(
        val direction: String, // "S" (南下/東行) 或 "N" (北上/西行)
        val lat: Double,
        val lng: Double,
        val bearingDeg: Float,
        val directionLabel: String,
        val towardsLabel: String,
        val exitNote: String = ""
    )

    data class FreewayTunnelSpec(
        val id: String,
        val name: String,
        val freewayName: String,
        val lengthMeters: Int,
        val laneCount: Int, // 2 或 3
        val prohibitsLaneChange: Boolean,
        val southEntrance: EntranceSpec,
        val northEntrance: EntranceSpec,
        val southVdPrefixes: List<String> = emptyList(),
        val northVdPrefixes: List<String> = emptyList(),
        val eventKeywords: List<String> = emptyList()
    ) {
        fun entranceFor(direction: String): EntranceSpec =
            if (direction == "N") northEntrance else southEntrance

        fun vdPrefixesFor(direction: String): List<String> =
            if (direction == "N") northVdPrefixes else southVdPrefixes

        val centerLat: Double get() = (southEntrance.lat + northEntrance.lat) / 2.0
        val centerLng: Double get() = (southEntrance.lng + northEntrance.lng) / 2.0
    }

    data class ApproachMatch(
        val tunnel: FreewayTunnelSpec,
        val entrance: EntranceSpec,
        val distanceMeters: Double
    )

    data class NearestTunnelMatch(
        val tunnel: FreewayTunnelSpec,
        val suggestedDirection: String,
        val distanceMeters: Double
    )

    val ALL_TUNNELS: List<FreewayTunnelSpec> = listOf(
        FreewayTunnelSpec(
            id = "hsuehshan",
            name = "雪山隧道",
            freewayName = "國道5號",
            lengthMeters = 12_950,
            laneCount = 2,
            prohibitsLaneChange = true,
            southEntrance = EntranceSpec(
                direction = "S",
                lat = 24.9410,
                lng = 121.7200,
                bearingDeg = 145f,
                directionLabel = "雪山隧道南下",
                towardsLabel = "頭城・宜蘭",
                exitNote = "若要下頭城交流道，建議靠外側車道"
            ),
            northEntrance = EntranceSpec(
                direction = "N",
                lat = 24.8555,
                lng = 121.8152,
                bearingDeg = 325f,
                directionLabel = "雪山隧道北上",
                towardsLabel = "坪林・台北",
                exitNote = "若要下坪林交流道，建議靠外側車道"
            ),
            eventKeywords = listOf("雪山隧道", "雪隧")
        ),
        FreewayTunnelSpec(
            id = "pengshan",
            name = "彭山隧道",
            freewayName = "國道5號",
            lengthMeters = 3_861,
            laneCount = 2,
            prohibitsLaneChange = true,
            southEntrance = EntranceSpec(
                direction = "S",
                lat = 24.9768,
                lng = 121.6626,
                bearingDeg = 130f,
                directionLabel = "彭山隧道南下",
                towardsLabel = "坪林・宜蘭"
            ),
            northEntrance = EntranceSpec(
                direction = "N",
                lat = 24.9478,
                lng = 121.6938,
                bearingDeg = 310f,
                directionLabel = "彭山隧道北上",
                towardsLabel = "石碇・台北"
            ),
            southVdPrefixes = listOf("VD-N5-S-7.", "VD-N5-S-8.", "VD-N5-S-9.", "VD-N5-S-10.", "VD-N5-S-11."),
            northVdPrefixes = listOf("VD-N5-N-7.", "VD-N5-N-8.", "VD-N5-N-9.", "VD-N5-N-10.", "VD-N5-N-11."),
            eventKeywords = listOf("彭山隧道")
        ),
        FreewayTunnelSpec(
            id = "baguashan",
            name = "八卦山隧道",
            freewayName = "台76／國3",
            lengthMeters = 4_935,
            laneCount = 2,
            prohibitsLaneChange = true,
            southEntrance = EntranceSpec(
                direction = "S",
                lat = 23.9565,
                lng = 120.6062,
                bearingDeg = 90f,
                directionLabel = "八卦山隧道東行",
                towardsLabel = "草屯・國道3號"
            ),
            northEntrance = EntranceSpec(
                direction = "N",
                lat = 23.9612,
                lng = 120.6540,
                bearingDeg = 270f,
                directionLabel = "八卦山隧道西行",
                towardsLabel = "員林・彰化"
            ),
            southVdPrefixes = listOf("VD-T76-E-2", "VD-T76-E-3", "VD-E76-E-2", "VD-E76-E-3"),
            northVdPrefixes = listOf("VD-T76-W-2", "VD-T76-W-3", "VD-E76-W-2", "VD-E76-W-3"),
            eventKeywords = listOf("八卦山隧道")
        ),
        FreewayTunnelSpec(
            id = "zhongliao",
            name = "中寮隧道",
            freewayName = "國道3號",
            lengthMeters = 1_853,
            laneCount = 3,
            prohibitsLaneChange = false,
            southEntrance = EntranceSpec(
                direction = "S",
                lat = 22.8422,
                lng = 120.4150,
                bearingDeg = 165f,
                directionLabel = "中寮隧道南下",
                towardsLabel = "燕巢・屏東"
            ),
            northEntrance = EntranceSpec(
                direction = "N",
                lat = 22.8258,
                lng = 120.4196,
                bearingDeg = 345f,
                directionLabel = "中寮隧道北上",
                towardsLabel = "田寮・台南"
            ),
            southVdPrefixes = listOf("VD-N3-S-378.", "VD-N3-S-379.", "VD-N3-S-380."),
            northVdPrefixes = listOf("VD-N3-N-378.", "VD-N3-N-379.", "VD-N3-N-380."),
            eventKeywords = listOf("中寮隧道")
        ),
        FreewayTunnelSpec(
            id = "fude",
            name = "福德隧道",
            freewayName = "國道3號",
            lengthMeters = 1_762,
            laneCount = 3,
            prohibitsLaneChange = false,
            southEntrance = EntranceSpec(
                direction = "S",
                lat = 25.0398,
                lng = 121.6138,
                bearingDeg = 205f,
                directionLabel = "福德隧道南下",
                towardsLabel = "木柵・新店"
            ),
            northEntrance = EntranceSpec(
                direction = "N",
                lat = 25.0252,
                lng = 121.6062,
                bearingDeg = 25f,
                directionLabel = "福德隧道北上",
                towardsLabel = "南港・汐止"
            ),
            southVdPrefixes = listOf("VD-N3-S-16.", "VD-N3-S-17.", "VD-N3-S-18."),
            northVdPrefixes = listOf("VD-N3-N-16.", "VD-N3-N-17.", "VD-N3-N-18."),
            eventKeywords = listOf("福德隧道")
        ),
        FreewayTunnelSpec(
            id = "muzha",
            name = "木柵隧道",
            freewayName = "國道3號",
            lengthMeters = 1_848,
            laneCount = 3,
            prohibitsLaneChange = false,
            southEntrance = EntranceSpec(
                direction = "S",
                lat = 25.0124,
                lng = 121.5948,
                bearingDeg = 225f,
                directionLabel = "木柵隧道南下",
                towardsLabel = "新店・安坑"
            ),
            northEntrance = EntranceSpec(
                direction = "N",
                lat = 24.9998,
                lng = 121.5822,
                bearingDeg = 45f,
                directionLabel = "木柵隧道北上",
                towardsLabel = "南港・國道5號"
            ),
            southVdPrefixes = listOf("VD-N3-S-21.", "VD-N3-S-22.", "VD-N3-S-23."),
            northVdPrefixes = listOf("VD-N3-N-21.", "VD-N3-N-22.", "VD-N3-N-23."),
            eventKeywords = listOf("木柵隧道")
        ),
        FreewayTunnelSpec(
            id = "lantan",
            name = "蘭潭隧道",
            freewayName = "國道3號",
            lengthMeters = 1_255,
            laneCount = 3,
            prohibitsLaneChange = false,
            southEntrance = EntranceSpec(
                direction = "S",
                lat = 23.4658,
                lng = 120.4910,
                bearingDeg = 190f,
                directionLabel = "蘭潭隧道南下",
                towardsLabel = "中埔・台南"
            ),
            northEntrance = EntranceSpec(
                direction = "N",
                lat = 23.4545,
                lng = 120.4888,
                bearingDeg = 10f,
                directionLabel = "蘭潭隧道北上",
                towardsLabel = "竹崎・嘉義"
            ),
            southVdPrefixes = listOf("VD-N3-S-293.", "VD-N3-S-294.", "VD-N3-S-295."),
            northVdPrefixes = listOf("VD-N3-N-293.", "VD-N3-N-294.", "VD-N3-N-295."),
            eventKeywords = listOf("蘭潭隧道")
        ),
        FreewayTunnelSpec(
            id = "keelung",
            name = "基隆隧道",
            freewayName = "國道3號",
            lengthMeters = 1_280,
            laneCount = 3,
            prohibitsLaneChange = false,
            southEntrance = EntranceSpec(
                direction = "S",
                lat = 25.1342,
                lng = 121.7010,
                bearingDeg = 215f,
                directionLabel = "基隆隧道南下",
                towardsLabel = "瑪東・汐止"
            ),
            northEntrance = EntranceSpec(
                direction = "N",
                lat = 25.1242,
                lng = 121.6938,
                bearingDeg = 35f,
                directionLabel = "基隆隧道北上",
                towardsLabel = "基金・基隆"
            ),
            southVdPrefixes = listOf("VD-N3-S-1.", "VD-N3-S-2.", "VD-N3-S-3."),
            northVdPrefixes = listOf("VD-N3-N-1.", "VD-N3-N-2.", "VD-N3-N-3."),
            eventKeywords = listOf("基隆隧道")
        ),
        FreewayTunnelSpec(
            id = "guoxing1",
            name = "國姓一號隧道",
            freewayName = "國道6號",
            lengthMeters = 2_464,
            laneCount = 2,
            prohibitsLaneChange = true,
            southEntrance = EntranceSpec(
                direction = "S",
                lat = 24.0278,
                lng = 120.8408,
                bearingDeg = 85f,
                directionLabel = "國姓一號隧道東行",
                towardsLabel = "埔里・霧社"
            ),
            northEntrance = EntranceSpec(
                direction = "N",
                lat = 24.0298,
                lng = 120.8648,
                bearingDeg = 265f,
                directionLabel = "國姓一號隧道西行",
                towardsLabel = "國姓・霧峰"
            ),
            southVdPrefixes = listOf("VD-N6-E-19.", "VD-N6-E-20.", "VD-N6-E-21."),
            northVdPrefixes = listOf("VD-N6-W-19.", "VD-N6-W-20.", "VD-N6-W-21."),
            eventKeywords = listOf("國姓一號隧道", "國姓1號隧道")
        ),
        FreewayTunnelSpec(
            id = "puli",
            name = "埔里隧道",
            freewayName = "國道6號",
            lengthMeters = 1_300,
            laneCount = 2,
            prohibitsLaneChange = true,
            southEntrance = EntranceSpec(
                direction = "S",
                lat = 23.9985,
                lng = 120.9165,
                bearingDeg = 115f,
                directionLabel = "埔里隧道東行",
                towardsLabel = "埔里端"
            ),
            northEntrance = EntranceSpec(
                direction = "N",
                lat = 23.9935,
                lng = 120.9282,
                bearingDeg = 295f,
                directionLabel = "埔里隧道西行",
                towardsLabel = "國姓・草屯"
            ),
            southVdPrefixes = listOf("VD-N6-E-27.", "VD-N6-E-28.", "VD-N6-E-29."),
            northVdPrefixes = listOf("VD-N6-W-27.", "VD-N6-W-28.", "VD-N6-W-29."),
            eventKeywords = listOf("埔里隧道")
        )
    )

    fun byId(id: String): FreewayTunnelSpec? = ALL_TUNNELS.firstOrNull { it.id == id }

    /**
     * 找出距離車頭入口 <= maxDistMeters 且行進航向對準入口的隧道（提前判斷並告知最順暢車道）。
     */
    fun findApproaching(
        lat: Double,
        lng: Double,
        bearingDeg: Float,
        maxDistMeters: Double = 2_200.0
    ): ApproachMatch? {
        var best: ApproachMatch? = null
        for (tunnel in ALL_TUNNELS) {
            for (entrance in listOf(tunnel.southEntrance, tunnel.northEntrance)) {
                val dist = GeoUtils.distanceMeters(lat, lng, entrance.lat, entrance.lng)
                if (dist > maxDistMeters || dist < 30.0) continue
                val bearingToEntrance = GeoUtils.bearingDeg(lat, lng, entrance.lat, entrance.lng)
                val alignToEntrance = GeoUtils.angleDiff(bearingDeg.toDouble(), bearingToEntrance)
                val alignToTunnel = GeoUtils.angleDiff(bearingDeg.toDouble(), entrance.bearingDeg.toDouble())
                if (alignToEntrance <= 55.0 && alignToTunnel <= 65.0) {
                    if (best == null || dist < best.distanceMeters) {
                        best = ApproachMatch(tunnel, entrance, dist)
                    }
                }
            }
        }
        return best
    }

    /**
     * 找出距離車輛最近的國道隧道（用於「附近」頁自動展開或收合看板，門檻預設 15 公里）。
     */
    fun findNearestWithin(
        lat: Double,
        lng: Double,
        maxDistMeters: Double = 15_000.0
    ): NearestTunnelMatch? {
        var best: NearestTunnelMatch? = null
        for (tunnel in ALL_TUNNELS) {
            val dSouth = GeoUtils.distanceMeters(lat, lng, tunnel.southEntrance.lat, tunnel.southEntrance.lng)
            val dNorth = GeoUtils.distanceMeters(lat, lng, tunnel.northEntrance.lat, tunnel.northEntrance.lng)
            val dCenter = GeoUtils.distanceMeters(lat, lng, tunnel.centerLat, tunnel.centerLng)
            val minDist = minOf(dSouth, dNorth, dCenter)
            if (minDist <= maxDistMeters && (best == null || minDist < best.distanceMeters)) {
                val suggestedDir = if (dSouth <= dNorth) "S" else "N"
                best = NearestTunnelMatch(tunnel, suggestedDir, minDist)
            }
        }
        return best
    }
}
