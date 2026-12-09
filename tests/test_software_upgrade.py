import hashlib
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from scripts import update_taiwan_road_data as crawler

ROOT = Path(__file__).resolve().parents[1]


class SoftwareUpgradeTest(unittest.TestCase):
    def test_tunnel_requires_valid_observation_before_speech(self):
        for path, guard in (
            ("ios/RoadGuard/Services/VoiceAlertEngine.swift", "guard advice.hasLaneRecommendation"),
            ("app/src/main/java/tw/roadguard/aegis/service/VoiceAlertEngine.kt", "if (!advice.hasLaneRecommendation) return"),
        ):
            text = (ROOT / path).read_text(encoding="utf-8")
            self.assertIn(guard, text)
            self.assertNotIn("?? 9" if path.endswith(".swift") else "?: 9", text)

    def test_release_build_has_no_debug_signer_fallback(self):
        build = (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
        self.assertNotIn('signingConfigs.getByName("debug")', build)

    def test_bundled_road_data_is_identical(self):
        android = ROOT / "app/src/main/assets"
        ios = ROOT / "ios/RoadGuard/Resources"
        for file in ("cloud_manifest.json", "taiwan_cameras_seed.csv", "taiwan_road_events_seed.json"):
            with self.subTest(file=file):
                self.assertEqual(hashlib.sha256((android / file).read_bytes()).digest(),
                                 hashlib.sha256((ios / file).read_bytes()).digest())

    def test_source_failure_preserves_freshness_and_empty_event_feed_is_valid(self):
        old_date = "2026/11/15 14:30"
        new_date = "2026/11/29 20:00"
        camera = b"previous-camera-data"
        previous = json.loads((ROOT / "cloud_data/manifest.json").read_bytes())
        previous.update(updatedAt=old_date, camerasFetchedAt=old_date, sha256Cameras=hashlib.sha256(camera).hexdigest())
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            cloud = root / "cloud_data"
            android = root / "app/src/main/assets"
            ios = root / "ios/RoadGuard/Resources"
            cloud.mkdir()
            ios.mkdir(parents=True)
            (cloud / "manifest.json").write_text(json.dumps(previous), encoding="utf-8")
            (cloud / "taiwan_cameras_latest.csv").write_bytes(camera)
            with (
                patch.object(crawler, "CLOUD_DIR", cloud),
                patch.object(crawler, "ASSETS_DIR", android),
                patch.object(crawler, "now_tw_iso", return_value=new_date),
                patch.object(crawler, "update_cameras", side_effect=OSError("offline")),
                patch.object(crawler, "fetch_url_text", return_value='{"result": []}'),
            ):
                self.assertEqual(crawler.main(), 0)
            result = json.loads((cloud / "manifest.json").read_bytes())
            self.assertEqual(result["camerasFetchedAt"], old_date)
            self.assertEqual(result["camerasAttemptedAt"], new_date)
            self.assertFalse(result["camerasUpdated"])
            self.assertEqual(result["eventsFetchedAt"], new_date)
            self.assertEqual(result["eventCount"], 0)
            self.assertEqual((ios / "taiwan_cameras_seed.csv").read_bytes(), camera)
            self.assertEqual((android / "taiwan_road_events_seed.json").read_bytes(),
                             (ios / "taiwan_road_events_seed.json").read_bytes())

    def test_malformed_events_are_not_treated_as_a_successful_empty_feed(self):
        with patch.object(crawler, "fetch_url_text", return_value='{"status": "unavailable"}'):
            with self.assertRaises(ValueError):
                crawler.update_road_events()
