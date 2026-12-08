package tw.roadguard.aegis.data

import org.junit.Assert.*
import org.junit.Test
import tw.roadguard.aegis.model.RoadLevel
import tw.roadguard.aegis.service.CameraAlertPolicy

class OsmTileRepositoryTest {

    @Test
    fun roadLevelSuppressionIsolatesElevatedAndGroundWithoutDroppingUnknown() {
        assertTrue(CameraAlertPolicy.shouldSuppressByRoadLevel(RoadLevel.ELEVATED, RoadLevel.GROUND))
        assertTrue(CameraAlertPolicy.shouldSuppressByRoadLevel(RoadLevel.GROUND, RoadLevel.ELEVATED))
        assertFalse(CameraAlertPolicy.shouldSuppressByRoadLevel(RoadLevel.ELEVATED, RoadLevel.ELEVATED))
        assertFalse(CameraAlertPolicy.shouldSuppressByRoadLevel(RoadLevel.GROUND, RoadLevel.GROUND))
        assertFalse(CameraAlertPolicy.shouldSuppressByRoadLevel(RoadLevel.ELEVATED, RoadLevel.UNKNOWN))
        assertFalse(CameraAlertPolicy.shouldSuppressByRoadLevel(null, RoadLevel.GROUND))
    }

    @Test
    fun inferRoadLevelClassifiesFreewayElevatedTunnelAndGround() {
        assertEquals(RoadLevel.ELEVATED, CameraAlertPolicy.inferRoadLevel("國道一號南向306.1公里", "往南", "國道一隊"))
        assertEquals(RoadLevel.ELEVATED, CameraAlertPolicy.inferRoadLevel("台64線快速道路高架段"))
        assertEquals(RoadLevel.TUNNEL, CameraAlertPolicy.inferRoadLevel("國道5號雪山隧道南下20K"))
        assertEquals(RoadLevel.GROUND, CameraAlertPolicy.inferRoadLevel("國道5號高架橋下191線4K"))
        assertEquals(RoadLevel.GROUND, CameraAlertPolicy.inferRoadLevel("台北市中正區中山南路與忠孝西路口"))
    }

    @Test
    fun parseTileAndMatchSegmentsRespectsExplicitMaxspeedOnly() {
        val segWithSpeed = OsmTileRepository.OsmRoadSegment(
            highway = "motorway",
            roadLevel = RoadLevel.ELEVATED,
            maxspeedKmh = 90,
            oneway = true,
            points = listOf(25.0400 to 121.5300, 25.0450 to 121.5300)
        )
        val segNoSpeed = OsmTileRepository.OsmRoadSegment(
            highway = "primary",
            roadLevel = RoadLevel.GROUND,
            maxspeedKmh = null,
            oneway = false,
            points = listOf(25.0400 to 121.5301, 25.0450 to 121.5301)
        )

        // 行駛於高架（正北 0°）靠近 segWithSpeed
        val m1 = OsmTileRepository.matchSegments(listOf(segWithSpeed), 25.0420, 121.5300, 0f)
        assertNotNull(m1)
        assertEquals(RoadLevel.ELEVATED, m1!!.roadLevel)
        assertEquals(90, m1.maxspeedKmh)

        // 行駛於無 maxspeed 標註路段 -> maxspeedKmh 必須為 null，絕不猜測
        val m2 = OsmTileRepository.matchSegments(listOf(segNoSpeed), 25.0420, 121.5301, 180f)
        assertNotNull(m2)
        assertEquals(RoadLevel.GROUND, m2!!.roadLevel)
        assertNull(m2.maxspeedKmh)
    }

    @Test
    fun tileKeyMatchesPythonFormula() {
        assertEquals("250_1215", OsmTileRepository.tileKey(25.04, 121.53))
    }
}
