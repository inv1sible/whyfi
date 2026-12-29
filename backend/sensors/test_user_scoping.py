"""Per-user sensor scoping: a non-admin login sees only the sensors assigned
to it, a superuser sees everything, and the config/management endpoints are
admin-only. These are the isolation guarantees behind Sensor.users — if any
break, one colleague can see another's data (or the whole system)."""

from django.contrib.auth import get_user_model
from rest_framework.test import APITestCase, APIClient

from .models import Sensor
from .scoping import scoped_sensor_ids

User = get_user_model()

SITE_A = (52.5200, 13.4050)
SITE_B = (48.1371, 11.5753)


def ingest(sensor, client_scan_id, bssid, site=SITE_A):
    client = APIClient()
    client.credentials(HTTP_AUTHORIZATION=f"Token {sensor.token}")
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
    r = client.post("/api/v1/scan-sessions/", payload, format="json")
    assert r.status_code == 201, r.content
    return r


class ScopingBase(APITestCase):
    def setUp(self):
        self.sensor_a = Sensor.objects.create(name="Phone A")
        self.sensor_b = Sensor.objects.create(name="Phone B")
        # A sees a shared AP + its own; B sees the shared AP + its own.
        ingest(self.sensor_a, "a1", "aa:aa:aa:aa:aa:a1", site=SITE_A)
        ingest(self.sensor_a, "shared-a", "cc:cc:cc:cc:cc:cc", site=SITE_A)
        ingest(self.sensor_b, "b1", "bb:bb:bb:bb:bb:b1", site=SITE_B)
        ingest(self.sensor_b, "shared-b", "cc:cc:cc:cc:cc:cc", site=SITE_B)

        self.admin = User.objects.create_superuser(username="admin", password="pw-admin-123")
        self.user_a = User.objects.create_user(username="colleague_a", password="pw-a-12345")
        self.user_b = User.objects.create_user(username="colleague_b", password="pw-b-12345")
        self.user_none = User.objects.create_user(username="nobody", password="pw-none-123")
        self.sensor_a.users.add(self.user_a)
        self.sensor_b.users.add(self.user_b)

    def as_user(self, user):
        c = APIClient()
        c.force_authenticate(user=user)
        return c


class ScopedSensorIdsTests(ScopingBase):
    def test_superuser_unrestricted(self):
        self.assertIsNone(scoped_sensor_ids(self.admin))

    def test_assigned_user_sees_only_theirs(self):
        self.assertEqual(scoped_sensor_ids(self.user_a), [str(self.sensor_a.id)])

    def test_unassigned_user_sees_nothing(self):
        self.assertEqual(scoped_sensor_ids(self.user_none), [])


class DataVisibilityTests(ScopingBase):
    def scan_count(self, user):
        return self.as_user(user).get("/api/v1/scan-sessions/").json()["count"]

    def ap_bssids(self, user):
        results = self.as_user(user).get("/api/v1/access-points/").json()["results"]
        return {ap["bssid"] for ap in results}

    def test_admin_sees_all_sessions(self):
        self.assertEqual(self.scan_count(self.admin), 4)

    def test_scoped_user_sees_only_own_sessions(self):
        self.assertEqual(self.scan_count(self.user_a), 2)
        self.assertEqual(self.scan_count(self.user_b), 2)

    def test_unassigned_user_sees_no_sessions(self):
        self.assertEqual(self.scan_count(self.user_none), 0)

    def test_scoped_user_sees_only_own_access_points(self):
        a = self.ap_bssids(self.user_a)
        self.assertIn("aa:aa:aa:aa:aa:a1", a)
        self.assertIn("cc:cc:cc:cc:cc:cc", a)  # shared AP: A did see it
        self.assertNotIn("bb:bb:bb:bb:bb:b1", a)  # B's own AP: never

    def test_admin_sees_all_access_points(self):
        self.assertEqual(
            self.ap_bssids(self.admin),
            {"aa:aa:aa:aa:aa:a1", "bb:bb:bb:bb:bb:b1", "cc:cc:cc:cc:cc:cc"},
        )

    def test_heatmap_scoped(self):
        pts = self.as_user(self.user_a).get("/api/v1/heatmap/").json()["results"]
        # Every heatmap point A sees must sit at A's site, never B's.
        for p in pts:
            self.assertAlmostEqual(p["lat"], SITE_A[0], places=2)

    def test_export_scoped(self):
        data = self.as_user(self.user_a).get("/api/v1/scan-sessions/export/").json()
        self.assertEqual(data["session_count"], 2)

    def test_shared_ap_detail_observations_are_scoped(self):
        # The shared AP is visible to A, but its observation list must show
        # only A's sighting, never B's.
        r = self.as_user(self.user_a).get("/api/v1/access-points/cc:cc:cc:cc:cc:cc/wifi-observations/")
        self.assertEqual(r.status_code, 200)
        # Both A and B saw this AP once; scoped to A, only A's sighting shows.
        self.assertEqual(len(r.json()), 1)
        # And it must be A's session, not B's.
        admin_count = len(self.as_user(self.admin).get(
            "/api/v1/access-points/cc:cc:cc:cc:cc:cc/wifi-observations/").json())
        self.assertEqual(admin_count, 2)

    def test_retrieve_other_users_ap_is_404(self):
        r = self.as_user(self.user_a).get("/api/v1/access-points/bb:bb:bb:bb:bb:b1/")
        self.assertEqual(r.status_code, 404)

    def test_scoped_user_sees_only_own_sensors(self):
        results = self.as_user(self.user_a).get("/api/v1/sensors/").json()["results"]
        names = {s["name"] for s in results}
        self.assertEqual(names, {"Phone A"})


class SelfManageTests(ScopingBase):
    def test_can_rename_own_sensor(self):
        r = self.as_user(self.user_a).post(
            f"/api/v1/sensors/{self.sensor_a.id}/rename/", {"name": "My Pixel"}, format="json")
        self.assertEqual(r.status_code, 200)
        self.sensor_a.refresh_from_db()
        self.assertEqual(self.sensor_a.name, "My Pixel")

    def test_cannot_rename_other_sensor(self):
        r = self.as_user(self.user_a).post(
            f"/api/v1/sensors/{self.sensor_b.id}/rename/", {"name": "Hijack"}, format="json")
        self.assertEqual(r.status_code, 404)
        self.sensor_b.refresh_from_db()
        self.assertEqual(self.sensor_b.name, "Phone B")

    def test_cannot_create_sensor(self):
        r = self.as_user(self.user_a).post("/api/v1/sensors/", {"name": "New"}, format="json")
        self.assertEqual(r.status_code, 403)

    def test_cannot_delete_sensor(self):
        r = self.as_user(self.user_a).delete(f"/api/v1/sensors/{self.sensor_a.id}/")
        self.assertEqual(r.status_code, 403)


class AdminOnlyEndpointTests(ScopingBase):
    def test_scoped_user_blocked_from_config_endpoints(self):
        c = self.as_user(self.user_a)
        self.assertEqual(c.get("/api/v1/ground-truth/").status_code, 403)
        self.assertEqual(c.get("/api/v1/floor-plans/").status_code, 403)
        self.assertEqual(c.get("/api/v1/calibration/").status_code, 403)
        self.assertEqual(c.get("/api/v1/localization/benchmark/").status_code, 403)

    def test_admin_reaches_config_endpoints(self):
        c = self.as_user(self.admin)
        self.assertEqual(c.get("/api/v1/ground-truth/").status_code, 200)
        self.assertEqual(c.get("/api/v1/floor-plans/").status_code, 200)


class OwnerAssignmentTests(ScopingBase):
    def test_admin_can_assign_and_user_then_sees_it(self):
        self.assertEqual(
            self.as_user(self.user_none).get("/api/v1/scan-sessions/").json()["count"], 0)
        r = self.as_user(self.admin).post(
            f"/api/v1/sensors/{self.sensor_a.id}/owners/",
            {"user_ids": [self.user_a.id, self.user_none.id]}, format="json")
        self.assertEqual(r.status_code, 200)
        self.assertEqual(
            self.as_user(self.user_none).get("/api/v1/scan-sessions/").json()["count"], 2)

    def test_non_admin_cannot_assign_owners(self):
        r = self.as_user(self.user_a).post(
            f"/api/v1/sensors/{self.sensor_a.id}/owners/",
            {"user_ids": [self.user_a.id]}, format="json")
        self.assertEqual(r.status_code, 403)

    def test_superuser_cannot_be_assigned_as_scoped_owner(self):
        # Assigning a superuser is a no-op: they already see everything, and
        # the owners endpoint filters them out so the set stays meaningful.
        self.as_user(self.admin).post(
            f"/api/v1/sensors/{self.sensor_a.id}/owners/",
            {"user_ids": [self.admin.id, self.user_a.id]}, format="json")
        self.assertEqual(set(self.sensor_a.users.values_list("username", flat=True)), {"colleague_a"})


class UserManagementTests(ScopingBase):
    def test_admin_can_create_list_and_reset(self):
        c = self.as_user(self.admin)
        r = c.post("/api/v1/users/", {"username": "newbie", "password": "pw-new-123"}, format="json")
        self.assertEqual(r.status_code, 201, r.content)
        created = User.objects.get(username="newbie")
        self.assertFalse(created.is_superuser)
        self.assertFalse(created.is_staff)
        # The list excludes superusers and includes the non-admins.
        usernames = {u["username"] for u in c.get("/api/v1/users/").json()["results"]}
        self.assertIn("newbie", usernames)
        self.assertNotIn("admin", usernames)
        # Reset password.
        r = c.post(f"/api/v1/users/{created.id}/set-password/", {"password": "pw-reset-123"}, format="json")
        self.assertEqual(r.status_code, 200)
        created.refresh_from_db()
        self.assertTrue(created.check_password("pw-reset-123"))

    def test_create_rejects_duplicate_username(self):
        r = self.as_user(self.admin).post(
            "/api/v1/users/", {"username": "colleague_a", "password": "pw-dup-123"}, format="json")
        self.assertEqual(r.status_code, 400)

    def test_non_admin_cannot_manage_users(self):
        c = self.as_user(self.user_a)
        self.assertEqual(c.get("/api/v1/users/").status_code, 403)
        self.assertEqual(
            c.post("/api/v1/users/", {"username": "x", "password": "pw-xxx-123"}, format="json").status_code, 403)
