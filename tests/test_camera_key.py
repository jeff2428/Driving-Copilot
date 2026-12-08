import unittest

from scripts.update_taiwan_road_data import compute_camera_key


class TestCameraKey(unittest.TestCase):
    ## 與 Kotlin CameraKeyTest 共用的 5 組基準測資
    VECTORS = [
        (25.1092, 121.7198, "南下經常出沒取締", 100, "C-ef2d93a7"),
        (24.9486, 121.5762, "雙向區間測速", 40, "C-36f73f35"),
        (24.1619, 120.6468, "全向科技執法", 60, "C-f5ce5ded"),
        (23.164124, 120.231496, "往南", 110, "C-64df0687"),
        (22.658401, 120.351199, "雙向", 40, "C-264b57d7"),
    ]

    def test_five_vectors_produce_stable_camera_keys(self):
        for lat, lng, direct, limit, expected in self.VECTORS:
            key = compute_camera_key(lat, lng, direct, limit)
            self.assertRegex(key, r"^C-[0-9a-f]{8}$")
            self.assertEqual(expected, key)

    def test_rounding_to_5_decimal_places_is_consistent(self):
        ## 四捨五入至小數點後 5 位相同時，產出相同 key
        k1 = compute_camera_key(23.164124, 120.231496, "往南", 110)
        k2 = compute_camera_key(23.16412, 120.23150, "往南", 110)
        self.assertEqual(k1, k2)

    def test_reordering_does_not_change_keys(self):
        forward = [compute_camera_key(lat, lng, d, lim) for lat, lng, d, lim, _ in self.VECTORS]
        backward = [
            compute_camera_key(lat, lng, d, lim) for lat, lng, d, lim, _ in reversed(self.VECTORS)
        ]
        self.assertEqual(forward, list(reversed(backward)))


if __name__ == "__main__":
    unittest.main()
