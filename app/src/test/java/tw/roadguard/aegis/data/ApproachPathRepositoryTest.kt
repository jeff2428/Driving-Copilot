package tw.roadguard.aegis.data

import org.junit.Assert.*
import org.junit.Test

class ApproachPathRepositoryTest {

    @Test
    fun decodePolylineHandlesPositiveAndNegativeDeltas() {
        // Google 官方折線範例與含負座標差（往南、往西）的台灣座標折線
        val points = listOf(
            25.03500 to 121.51000,
            25.02800 to 121.50950,
            25.02000 to 121.50820
        )
        val encoded = ApproachPathRepository.encodePolyline(points)
        val decoded = ApproachPathRepository.decodePolyline(encoded)
        assertEquals(3, decoded.size)
        for (i in points.indices) {
            assertEquals(points[i].first, decoded[i].first, 1e-5)
            assertEquals(points[i].second, decoded[i].second, 1e-5)
        }
    }

    @Test
    fun parseAndGridIndexLookupFindsNearbyPaths() {
        val polyNorth = ApproachPathRepository.encodePolyline(
            listOf(25.00000 to 121.50000, 25.00500 to 121.50000)
        )
        val polyFar = ApproachPathRepository.encodePolyline(
            listOf(24.16000 to 120.64000, 24.16500 to 120.64000)
        )
        val json = """
            {
              "schema": 1,
              "builtAt": "2026/11/23 02:15",
              "osmTimestamp": "2026-11-22T21:21:25Z",
              "cameraDataVersion": "2026.11.23.0215",
              "license": "ODbL-1.0",
              "licenseUrl": "https://opendatacommons.org/licenses/odbl/1-0/",
              "attribution": "© OpenStreetMap contributors",
              "paths": [
                {
                  "cameraKey": "C-ef2d93a7",
                  "travelBearing": 0,
                  "roadClass": "primary",
                  "roadRef": "台1線",
                  "isBridge": false,
                  "lengthM": 556,
                  "snapDistM": 2.1,
                  "poly": "$polyNorth"
                },
                {
                  "cameraKey": "C-f5ce5ded",
                  "travelBearing": 0,
                  "roadClass": "trunk",
                  "roadRef": "台74線",
                  "isBridge": true,
                  "lengthM": 556,
                  "snapDistM": 4.5,
                  "poly": "$polyFar"
                }
              ],
              "unmatched": [
                { "cameraKey": "C-264b57d7", "reason": "NO_ROAD_WITHIN_40M" }
              ]
            }
        """.trimIndent()

        val index = ApproachPathRepository.parseIndexOrNull(json)
        assertNotNull(index)
        index!!
        assertEquals(2, index.paths.size)
        assertEquals("2026.11.23.0215", index.cameraDataVersion)

        val nearTaipei = index.queryNearby(25.00250, 121.50010)
        assertEquals(1, nearTaipei.size)
        assertEquals("C-ef2d93a7", nearTaipei[0].cameraKey)
        assertFalse(nearTaipei[0].isBridge)

        val nearTaichung = index.queryNearby(24.16200, 120.64000)
        assertEquals(1, nearTaichung.size)
        assertEquals("C-f5ce5ded", nearTaichung[0].cameraKey)
        assertTrue(nearTaichung[0].isBridge)

        val nearNothing = index.queryNearby(22.60000, 120.30000)
        assertTrue(nearNothing.isEmpty())
    }

    @Test
    fun corruptJsonOrUnsupportedSchemaFallsBackGracefullyWithoutCrash() {
        val previousGoodPoly = ApproachPathRepository.encodePolyline(
            listOf(25.00000 to 121.50000, 25.00500 to 121.50000)
        )
        val goodJson = """
            {
              "schema": 1,
              "builtAt": "2026/11/23 02:15",
              "osmTimestamp": "2026-11-22T21:21:25Z",
              "cameraDataVersion": "v1",
              "license": "ODbL-1.0",
              "licenseUrl": "https://opendatacommons.org/licenses/odbl/1-0/",
              "attribution": "© OpenStreetMap contributors",
              "paths": [
                {
                  "cameraKey": "C-ef2d93a7",
                  "travelBearing": 0,
                  "roadClass": "primary",
                  "roadRef": "台1線",
                  "isBridge": false,
                  "lengthM": 556,
                  "snapDistM": 2.1,
                  "poly": "$previousGoodPoly"
                }
              ],
              "unmatched": []
            }
        """.trimIndent()

        val unknownSchemaJson = """{"schema": 99, "paths": []}"""
        val corruptJson = """{"schema": 1, "paths": [INVALID"""

        assertNull(ApproachPathRepository.parseIndexOrNull(unknownSchemaJson))
        assertNull(ApproachPathRepository.parseIndexOrNull(corruptJson))
        assertNull(ApproachPathRepository.parseIndexOrNull(""))

        val fallback = ApproachPathRepository.parseIndexOrFallback(
            rawJson = unknownSchemaJson,
            fallback = ApproachPathRepository.parseIndexOrNull(goodJson)
        )
        assertEquals(1, fallback.paths.size)
        assertEquals("C-ef2d93a7", fallback.paths[0].cameraKey)
    }

    @Test
    fun benchmarkRealistic2610PathsLoadTimeAndMemory() {
        // 模擬全台 2,610 條接近路段（每條約 25 個折點，總計約 65,250 點）量測載入時間與記憶體
        val sb = StringBuilder(1_200_000)
        sb.append("""{"schema":1,"builtAt":"2026/11/23 02:15","osmTimestamp":"2026-11-22T21:21:25Z","cameraDataVersion":"2026.11.23.0215","license":"ODbL-1.0","licenseUrl":"https://opendatacommons.org/licenses/odbl/1-0/","attribution":"© OpenStreetMap contributors","paths":[""")
        for (i in 0 until 2610) {
            if (i > 0) sb.append(',')
            val baseLat = 22.0 + (i % 300) * 0.01
            val baseLng = 120.2 + (i / 300) * 0.15
            val pts = (0 until 25).map { k -> (baseLat + k * 0.0004) to (baseLng + (k % 3) * 0.00005) }
            val poly = ApproachPathRepository.encodePolyline(pts)
            val key = "C-%08x".format(i)
            sb.append("""{"cameraKey":"$key","travelBearing":180,"roadClass":"motorway","roadRef":"國道1號","isBridge":false,"lengthM":1300,"snapDistM":3.2,"poly":"$poly"}""")
        }
        sb.append("""],"unmatched":[]}""")
        val fullJson = sb.toString()

        val rt = Runtime.getRuntime()
        System.gc()
        val memBefore = rt.totalMemory() - rt.freeMemory()
        val t0 = System.nanoTime()
        val index = ApproachPathRepository.parseIndexOrNull(fullJson)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
        System.gc()
        val memAfter = rt.totalMemory() - rt.freeMemory()
        val usedKb = ((memAfter - memBefore).coerceAtLeast(0L)) / 1024

        assertNotNull(index)
        assertEquals(2610, index!!.paths.size)
        println(
            "■ [BENCHMARK] 2,610 條接近路段 (JSON ${fullJson.length / 1024} KB)：" +
                "載入與建索引耗時 ${"%.1f".format(elapsedMs)} ms，記憶體增長約 $usedKb KB"
        )
        assertTrue("載入時間應低於 1000 ms (實際 ${elapsedMs} ms)", elapsedMs < 1000.0)
    }
}
