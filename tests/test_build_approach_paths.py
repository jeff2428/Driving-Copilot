from pathlib import Path
import unittest

from scripts.build_approach_paths import (
    build_approach_paths,
    decode_polyline,
    format_approach_paths_report,
    validate_approach_paths_schema,
)
from scripts.update_taiwan_road_data import compute_camera_key

FIXTURE_OSM = Path(__file__).resolve().parent / "fixtures" / "osm" / "synthetic_roads.osm"


def make_camera(address: str, lat: float, lng: float, direct: str, limit: int, cam_type: str = "FIXED") -> dict:
    key = compute_camera_key(lat, lng, direct, limit)
    return {
        "id": key,
        "cameraKey": key,
        "city": "測試市",
        "region": "測試區",
        "address": address,
        "dept": "測試警局",
        "lat": lat,
        "lng": lng,
        "direct": direct,
        "limit": limit,
        "type": cam_type,
    }


class TestBuildApproachPaths(unittest.TestCase):
    def setUp(self):
        self.assertTrue(FIXTURE_OSM.is_file(), f"Missing synthetic OSM fixture: {FIXTURE_OSM}")

    def test_all_six_synthetic_scenarios_and_contract_validation(self):
        cam_bidir_local = make_camera("台1線中正路雙向測速", 25.00500, 121.50002, "雙向", 60)
        cam_freeway_south = make_camera("國道1號南向35.2公里", 25.02200, 121.50998, "南下", 100)
        cam_freeway_north = make_camera("國道1號北向35.2公里", 25.03200, 121.51022, "北上", 100)
        cam_ramp = make_camera("國道1號五股交流道出口匝道", 25.02500, 121.51120, "北上", 60)
        cam_parallel_side = make_camera("新五路二段與中興路口", 25.02200, 121.50972, "南下", 50)
        cam_elevated = make_camera("市民大道高架東向12K", 25.06000, 121.53001, "北上", 80)
        cam_surface = make_camera("市民大道平面車道與延吉街口", 25.06000, 121.53004, "北上", 50)
        cam_scurve = make_camera("台9線北宜公路26.2K", 24.90850, 121.59960, "北上", 40)
        cam_unmatched = make_camera("偏遠無道路測試點", 24.50000, 121.00000, "北上", 60)

        cameras = [
            cam_bidir_local,
            cam_freeway_south,
            cam_freeway_north,
            cam_ramp,
            cam_parallel_side,
            cam_elevated,
            cam_surface,
            cam_scurve,
            cam_unmatched,
        ]

        result = build_approach_paths(
            osm_path=FIXTURE_OSM,
            cameras=cameras,
            camera_data_version="2026.11.23.0215",
            built_at="2026/11/23 02:15",
        )

        # 驗證 12.3 JSON Schema 契約
        validate_approach_paths_schema(result)
        self.assertEqual(1, result["schema"])
        self.assertEqual("ODbL-1.0", result["license"])
        self.assertEqual("© OpenStreetMap contributors", result["attribution"])

        by_key = {}
        for p in result["paths"]:
            by_key.setdefault(p["cameraKey"], []).append(p)

        # 1. 雙向一般道路：應產生南北兩個方向的接近路段
        bidir_paths = by_key.get(cam_bidir_local["cameraKey"], [])
        self.assertEqual(2, len(bidir_paths))
        bearings = sorted(p["travelBearing"] for p in bidir_paths)
        self.assertTrue(bearings[0] <= 15 or bearings[0] >= 345)
        self.assertTrue(165 <= bearings[1] <= 195)
        for p in bidir_paths:
            self.assertEqual("primary", p["roadClass"])
            self.assertEqual("台1線", p["roadRef"])

        # 2. 雙向分隔國道：南下與北上各自貼到對應單行車道，且南下上游在岔路選國道1號主幹 (非入口匝道)
        fw_s_paths = by_key.get(cam_freeway_south["cameraKey"], [])
        self.assertEqual(1, len(fw_s_paths))
        fw_s = fw_s_paths[0]
        self.assertEqual("motorway", fw_s["roadClass"])
        self.assertEqual("國道1號", fw_s["roadRef"])
        self.assertTrue(165 <= fw_s["travelBearing"] <= 195)
        fw_s_pts = decode_polyline(fw_s["poly"])
        # 上游起點應來自國道主幹 (lng ~ 121.5100)，而非入口匝道 (lng 121.5085)
        self.assertAlmostEqual(121.5100, fw_s_pts[0][1], places=3)
        self.assertGreater(fw_s["lengthM"], 1000)

        fw_n_paths = by_key.get(cam_freeway_north["cameraKey"], [])
        self.assertEqual(1, len(fw_n_paths))
        fw_n = fw_n_paths[0]
        self.assertEqual("motorway", fw_n["roadClass"])
        self.assertTrue(fw_n["travelBearing"] <= 15 or fw_n["travelBearing"] >= 345)

        # 3. 匝道：貼到 motorway_link
        ramp_paths = by_key.get(cam_ramp["cameraKey"], [])
        self.assertEqual(1, len(ramp_paths))
        self.assertEqual("motorway_link", ramp_paths[0]["roadClass"])

        # 4. 30m 外的平行側車道：不可貼到國道主線，必須貼到 secondary (市道107甲)
        side_paths = by_key.get(cam_parallel_side["cameraKey"], [])
        self.assertEqual(1, len(side_paths))
        self.assertEqual("secondary", side_paths[0]["roadClass"])
        self.assertEqual("市道107甲", side_paths[0]["roadRef"])

        # 5. 高架與其下方平面道路：高架貼到 bridge=True 的 trunk，平面貼到 bridge=False 的 primary
        elev_paths = by_key.get(cam_elevated["cameraKey"], [])
        self.assertEqual(1, len(elev_paths))
        self.assertEqual("trunk", elev_paths[0]["roadClass"])
        self.assertTrue(elev_paths[0]["isBridge"])

        surf_paths = by_key.get(cam_surface["cameraKey"], [])
        self.assertEqual(1, len(surf_paths))
        self.assertEqual("primary", surf_paths[0]["roadClass"])
        self.assertFalse(surf_paths[0]["isBridge"])

        # 6. S 彎：折線解碼後保留彎道折點，且沿路長度大於起終點直線距離
        scurve_paths = by_key.get(cam_scurve["cameraKey"], [])
        self.assertEqual(1, len(scurve_paths))
        scurve_pts = decode_polyline(scurve_paths[0]["poly"])
        self.assertGreaterEqual(len(scurve_pts), 4)
        self.assertGreater(scurve_paths[0]["lengthM"], 700)

        # 7. 未匹配點應記錄於 unmatched 且原因為 NO_ROAD_WITHIN_40M
        unmatched_map = {u["cameraKey"]: u["reason"] for u in result["unmatched"]}
        self.assertEqual("NO_ROAD_WITHIN_40M", unmatched_map.get(cam_unmatched["cameraKey"]))

        # 8. 報告格式檢查
        report = format_approach_paths_report(result, cameras)
        self.assertIn("OpenStreetMap 測速點接近路段建檔報告", report)
        self.assertIn("NO_ROAD_WITHIN_40M", report)

    def test_unmatched_reasons_class_mismatch_direction_and_too_short(self):
        # 國道測速點座標卻落在一般平面道路 (台1線中正路) -> CLASS_MISMATCH
        cam_class_mismatch = make_camera("國道3號南向100公里", 25.00500, 121.50001, "南下", 110)
        # 在單行北上的市民大道平面車道上標記「南下」 -> DIRECTION_AMBIGUOUS
        cam_dir_mismatch = make_camera("市民大道平面車道", 25.05600, 121.53005, "南下", 50)
        # 距離單行道起點 (25.05000) 僅約 55 公尺 (< 200m) -> TOO_SHORT
        cam_too_short = make_camera("市民大道平面車道起點", 25.05050, 121.53005, "北上", 50)

        cameras = [cam_class_mismatch, cam_dir_mismatch, cam_too_short]
        result = build_approach_paths(
            osm_path=FIXTURE_OSM,
            cameras=cameras,
            camera_data_version="2026.11.23.0215",
            built_at="2026/11/23 02:15",
        )
        validate_approach_paths_schema(result)
        self.assertEqual(0, len(result["paths"]))
        unmatched_map = {u["cameraKey"]: u["reason"] for u in result["unmatched"]}
        self.assertEqual("CLASS_MISMATCH", unmatched_map.get(cam_class_mismatch["cameraKey"]))
        self.assertEqual("DIRECTION_AMBIGUOUS", unmatched_map.get(cam_dir_mismatch["cameraKey"]))
        self.assertEqual("TOO_SHORT", unmatched_map.get(cam_too_short["cameraKey"]))


if __name__ == "__main__":
    unittest.main()
