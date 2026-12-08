import gzip
import json
from pathlib import Path
import tempfile
import unittest

from scripts.build_osm_road_tiles import (
    build_tiles_from_ways,
    infer_osm_road_level,
    parse_maxspeed_kmh,
    parse_osm_xml_ways,
    tile_key,
)
from scripts.update_taiwan_road_data import infer_road_level


FIXTURE_OSM = Path(__file__).resolve().parent / "fixtures" / "osm" / "synthetic_roads.osm"


class OsmRoadTilesTest(unittest.TestCase):
    def test_infer_road_level_from_camera_address(self):
        self.assertEqual(infer_road_level("國道一號南向306.1公里", "往南", "國道一隊"), "elevated")
        self.assertEqual(infer_road_level("台64線快速道路高架段", "雙向", ""), "elevated")
        self.assertEqual(infer_road_level("國道5號雪山隧道南下20K", "南向", "國道九隊"), "tunnel")
        self.assertEqual(infer_road_level("國道5號高架橋下平面191線4K", "雙向", ""), "ground")
        self.assertEqual(infer_road_level("台北市中正區中山南路與忠孝西路口", "雙向", ""), "ground")

    def test_parse_maxspeed_returns_none_when_missing(self):
        self.assertIsNone(parse_maxspeed_kmh(None))
        self.assertIsNone(parse_maxspeed_kmh("signals"))
        self.assertEqual(parse_maxspeed_kmh("90"), 90)
        self.assertEqual(parse_maxspeed_kmh("70 km/h"), 70)

    def test_infer_osm_road_level(self):
        self.assertEqual(infer_osm_road_level({"highway": "motorway", "bridge": "yes", "layer": "1"}), "elevated")
        self.assertEqual(infer_osm_road_level({"highway": "primary", "tunnel": "yes"}), "tunnel")
        self.assertEqual(infer_osm_road_level({"highway": "primary"}), "ground")

    def test_build_tiles_from_synthetic_osm(self):
        self.assertTrue(FIXTURE_OSM.exists())
        ways = parse_osm_xml_ways(FIXTURE_OSM)
        self.assertGreater(len(ways), 0)
        with tempfile.TemporaryDirectory() as tmp:
            out_dir = Path(tmp) / "osm_tiles"
            manifest = build_tiles_from_ways(ways, out_dir)
            self.assertGreater(manifest["tileCount"], 0)
            self.assertIn("ODbL", manifest["attribution"])
            gz_files = list(out_dir.glob("*.json.gz"))
            self.assertEqual(len(gz_files), manifest["tileCount"])
            decoded = json.loads(gzip.decompress(gz_files[0].read_bytes()).decode("utf-8"))
            self.assertIn("segments", decoded)
            self.assertIn("lvl", decoded["segments"][0])

    def test_tile_key_format(self):
        self.assertEqual(tile_key(25.04, 121.53), "250_1215")


if __name__ == "__main__":
    unittest.main()
