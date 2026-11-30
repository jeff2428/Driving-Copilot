package tw.roadguard.aegis.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraKeyTest {

    private data class Vector(
        val lat: Double,
        val lng: Double,
        val direct: String,
        val limit: Int,
        val expectedKey: String
    )

    // 與 Python tests/test_camera_key.py 共用的 5 組基準測資
    private val vectors = listOf(
        Vector(25.1092, 121.7198, "南下經常出沒取締", 100, "C-ef2d93a7"),
        Vector(24.9486, 121.5762, "雙向區間測速", 40, "C-36f73f35"),
        Vector(24.1619, 120.6468, "全向科技執法", 60, "C-f5ce5ded"),
        Vector(23.164124, 120.231496, "往南", 110, "C-64df0687"),
        Vector(22.658401, 120.351199, "雙向", 40, "C-264b57d7")
    )

    @Test
    fun fiveVectorsMatchPythonCameraKeys() {
        for (v in vectors) {
            val actual = TaiwanOpenDataRepository.computeCameraKey(v.lat, v.lng, v.direct, v.limit)
            assertTrue("Format mismatch: $actual", actual.matches(Regex("^C-[0-9a-f]{8}$")))
            assertEquals(v.expectedKey, actual)
        }
    }

    @Test
    fun csvParsingUsesTenthColumnOrComputesFallbackAndIsOrderIndependent() {
        val header1 = "CityName,RegionName,Address,DeptNm,BranchNm,Longitude,Latitude,direct,limit,cameraKey"
        val header2 = "設置縣市,設置市區鄉鎮,設置地址,管轄警局,管轄分局,經度,緯度,拍攝方向,速限,識別碼"
        val rows9Col = listOf(
            "基隆市,七堵區,國道一號南下5.5K,國道警局,一隊,121.719800,25.109200,南下經常出沒取締,100",
            "新北市,新店區,北宜公路台9線19K~23.1K【區間測速】,新北警局,新店,121.576200,24.948600,雙向區間測速,40",
            "臺中市,西屯區,台灣大道與文心路口【科技執法】,臺中警局,六分局,120.646800,24.161900,全向科技執法,60"
        )
        val parsedForward = TaiwanOpenDataRepository.parseCamerasCsv(listOf(header1, header2) + rows9Col)
        val parsedReversed = TaiwanOpenDataRepository.parseCamerasCsv(listOf(header1, header2) + rows9Col.reversed())

        assertEquals(3, parsedForward.size)
        assertEquals(parsedForward.map { it.id }, parsedReversed.map { it.id }.reversed())

        // 含第 10 欄時應直接採用第 10 欄的 cameraKey
        val rows10Col = rows9Col.mapIndexed { idx, row -> "$row,${vectors[idx].expectedKey}" }
        val parsed10Col = TaiwanOpenDataRepository.parseCamerasCsv(listOf(header1, header2) + rows10Col)
        assertEquals(parsedForward.map { it.id }, parsed10Col.map { it.id })
    }
}
