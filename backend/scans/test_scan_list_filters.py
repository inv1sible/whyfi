"""The Manage scans list and "last N scans" with the focus area (user,
2026-11-11: a location and date/time filter on scans, and the two combined).
"""
from django.contrib.auth import get_user_model
from django.test import TestCase
from rest_framework.test import APIClient

from sensors.models import Sensor

CENTRE = (48.1351, 11.582)
# Two sites ~2.2 km apart, scanned alternately over a morning.
SITE_A = (48.1351, 11.5820)
SITE_B = (48.1551, 11.5820)
AREA_A = f"area_lat={CENTRE[0]}&area_lng={CENTRE[1]}&area_radius_m=300"


class ScanListFilterTests(TestCase):
    def setUp(self):
        self.sensor = Sensor.objects.create(name="Test Phone")
        ingest = APIClient()
        ingest.credentials(HTTP_AUTHORIZATION=f"Token {self.sensor.token}")
        self.scans = []
        plan = [
            ("a1", "08:00", SITE_A), ("b1", "09:00", SITE_B), ("a2", "10:00", SITE_A),
            ("b2", "11:00", SITE_B), ("a3", "12:00", SITE_A), ("b3", "13:00", SITE_B),
            ("nowhere", "14:00", None),
        ]
        for name, hour, site in plan:
            payload = {
                "client_scan_id": name,
                "started_at": f"2026-07-16T{hour}:00Z",
                "completed_at": f"2026-07-16T{hour}:03Z",
                "wifi_observations": [
                    {"bssid": f"aa:bb:cc:dd:ee:{len(self.scans):02x}", "ssid": name.upper(), "rssi": -50,
                     "frequency_mhz": 2437, "capabilities": "[ESS]"},
                ],
            }
            if site:
                payload["latitude"], payload["longitude"] = site
            response = ingest.post("/api/v1/scan-sessions/", payload, format="json")
            self.assertEqual(response.status_code, 201, response.content)
            self.scans.append(name)
        self.user = get_user_model().objects.create_superuser(username="operator", password="test-pass-123")
        self.client = APIClient()
        self.client.force_authenticate(user=self.user)

    def names(self, query=""):
        body = self.client.get(f"/api/v1/scan-sessions/?{query}").json()
        return [row["started_at"][11:16] for row in body["results"]]

    def test_without_filters_every_scan_is_listed(self):
        self.assertEqual(self.names(), ["14:00", "13:00", "12:00", "11:00", "10:00", "09:00", "08:00"])

    def test_area_keeps_the_scans_recorded_inside_it(self):
        # The unpositioned scan is never inside an area.
        self.assertEqual(self.names(AREA_A), ["12:00", "10:00", "08:00"])

    def test_date_range_bounds_the_scan_start(self):
        self.assertEqual(
            self.names("since=2026-07-16T09:30:00Z&until=2026-07-16T12:30:00Z"),
            ["12:00", "11:00", "10:00"],
        )

    def test_date_range_and_area_combine(self):
        self.assertEqual(self.names(f"since=2026-07-16T09:30:00Z&until=2026-07-16T12:30:00Z&{AREA_A}"), ["12:00", "10:00"])

    def test_last_n_scans_inside_the_area(self):
        # Last 2 scans overall are 14:00 and 13:00; inside the area they are
        # 12:00 and 10:00 — the whole point of combining the two filters.
        self.assertEqual(self.names("session_limit=2"), ["14:00", "13:00"])
        self.assertEqual(self.names(f"session_limit=2&{AREA_A}"), ["12:00", "10:00"])

    def test_last_n_scans_on_a_device_list_count_only_scans_inside_the_area(self):
        # Without an area, "last 1 scan" is the unpositioned 14:00 scan and the
        # coverage map (which needs positions) is empty. With the area it is
        # the 12:00 scan at site A.
        body = self.client.get("/api/v1/access-points/coverage/?session_limit=1").json()
        self.assertEqual([e["ssid"] for e in body["results"]], [])
        body = self.client.get(f"/api/v1/access-points/coverage/?session_limit=1&{AREA_A}").json()
        self.assertEqual([e["ssid"] for e in body["results"]], ["A3"])

    def test_export_follows_the_same_filters(self):
        body = self.client.get(f"/api/v1/scan-sessions/export/?session_limit=2&{AREA_A}").json()
        self.assertEqual(sorted(s["client_scan_id"] for s in body["sessions"]), ["a2", "a3"])
        body = self.client.get("/api/v1/scan-sessions/export/?since=2026-07-16T12:30:00Z").json()
        self.assertEqual(sorted(s["client_scan_id"] for s in body["sessions"]), ["b3", "nowhere"])


class SensorFilterTests(TestCase):
    """The global sensor filter: repeated ?sensor=<uuid> (single, multiple, or
    none = all) narrows the scan list, the heatmap and the device aggregates
    to the selected sensors. See apply_sensor_filter / parse_sensor_ids."""

    def _ingest(self, sensor, client_scan_id, bssid, site=SITE_A):
        ingest = APIClient()
        ingest.credentials(HTTP_AUTHORIZATION=f"Token {sensor.token}")
        payload = {
            "client_scan_id": client_scan_id,
            "started_at": "2026-07-16T08:00:00Z",
            "completed_at": "2026-07-16T08:03:00Z",
            "latitude": site[0],
            "longitude": site[1],
            "wifi_observations": [
                {"bssid": bssid, "ssid": client_scan_id.upper(), "rssi": -50,
                 "frequency_mhz": 2437, "capabilities": "[ESS]"},
            ],
        }
        r = ingest.post("/api/v1/scan-sessions/", payload, format="json")
        self.assertEqual(r.status_code, 201, r.content)

    def setUp(self):
        self.a = Sensor.objects.create(name="Phone A")
        self.b = Sensor.objects.create(name="Phone B")
        self._ingest(self.a, "a1", "aa:aa:aa:aa:aa:a1")
        self._ingest(self.a, "a2", "aa:aa:aa:aa:aa:a2")
        self._ingest(self.b, "b1", "bb:bb:bb:bb:bb:b1", site=SITE_B)
        self.user = get_user_model().objects.create_superuser(username="operator", password="test-pass-123")
        self.client = APIClient()
        self.client.force_authenticate(user=self.user)

    def scan_count(self, query=""):
        return self.client.get(f"/api/v1/scan-sessions/?{query}").json()["count"]

    def test_no_param_lists_all_sensors(self):
        self.assertEqual(self.scan_count(), 3)

    def test_single_sensor(self):
        self.assertEqual(self.scan_count(f"sensor={self.a.id}"), 2)
        self.assertEqual(self.scan_count(f"sensor={self.b.id}"), 1)

    def test_multiple_sensors(self):
        self.assertEqual(self.scan_count(f"sensor={self.a.id}&sensor={self.b.id}"), 3)

    def test_invalid_uuid_is_ignored_not_500(self):
        # Tolerant: a mistyped id falls back to "all", never a 500.
        self.assertEqual(self.scan_count("sensor=not-a-uuid"), 3)

    def test_heatmap_filters_by_sensor(self):
        # A scanned SITE_A (x2), B scanned SITE_B — distinct heatmap points.
        a = self.client.get(f"/api/v1/heatmap/?source=wifi&sensor={self.a.id}").json()["results"]
        b = self.client.get(f"/api/v1/heatmap/?source=wifi&sensor={self.b.id}").json()["results"]
        self.assertEqual({(round(p["lat"], 3), round(p["lng"], 3)) for p in a}, {(round(SITE_A[0], 3), round(SITE_A[1], 3))})
        self.assertEqual({(round(p["lat"], 3), round(p["lng"], 3)) for p in b}, {(round(SITE_B[0], 3), round(SITE_B[1], 3))})

    def test_access_point_aggregate_filters_by_sensor(self):
        a = {ap["bssid"] for ap in self.client.get(f"/api/v1/access-points/?sensor={self.a.id}").json()["results"]}
        self.assertEqual(a, {"aa:aa:aa:aa:aa:a1", "aa:aa:aa:aa:aa:a2"})
        both = self.client.get(f"/api/v1/access-points/?sensor={self.a.id}&sensor={self.b.id}").json()["count"]
        self.assertEqual(both, 3)

    def test_export_filters_by_sensor(self):
        body = self.client.get(f"/api/v1/scan-sessions/export/?sensor={self.a.id}").json()
        ids = {s["client_scan_id"] for s in body["sessions"]}
        self.assertEqual(ids, {"a1", "a2"})
        both = self.client.get(f"/api/v1/scan-sessions/export/?sensor={self.a.id}&sensor={self.b.id}").json()
        self.assertEqual(len({s["client_scan_id"] for s in both["sessions"]}), 3)
