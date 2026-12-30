import tempfile
import uuid

from django.contrib.auth import get_user_model
from django.core.files.uploadedfile import SimpleUploadedFile
from django.test import TestCase, override_settings
from rest_framework.test import APIClient

from sensors.models import Sensor

from .models import MonitorMission


class MonitorMissionTests(TestCase):
    def setUp(self):
        self.media_dir = tempfile.TemporaryDirectory()
        self.addCleanup(self.media_dir.cleanup)
        override = override_settings(MEDIA_ROOT=self.media_dir.name)
        override.enable()
        self.addCleanup(override.disable)
        self.sensor = Sensor.objects.create(name="Field phone")
        self.phone = APIClient()
        self.phone.credentials(HTTP_AUTHORIZATION=f"Token {self.sensor.token}")
        self.operator = APIClient()
        self.operator.force_authenticate(user=get_user_model().objects.create_superuser("operator", password="pass"))
        self.mission_id = uuid.uuid4()

    def upload(self, client=None, mission_id=None, pdf=b"%PDF-1.4\nreport", pcap=True):
        data = {
            "id": str(mission_id or self.mission_id),
            "report": SimpleUploadedFile("report.pdf", pdf, content_type="application/pdf"),
            "log": SimpleUploadedFile("mission.jsonl", b'{"event":"monitor_finished"}\n', content_type="application/x-ndjson"),
        }
        if pcap:
            data["pcap"] = SimpleUploadedFile("capture.pcap", bytes.fromhex("d4c3b2a1") + b"\0" * 20,
                                               content_type="application/vnd.tcpdump.pcap")
        return (client or self.phone).post("/api/v1/monitor-missions/upload/", data, format="multipart")

    def test_upload_preserves_all_files_and_is_idempotent(self):
        response = self.upload()
        self.assertEqual(response.status_code, 201)
        mission = MonitorMission.objects.get(id=self.mission_id)
        self.assertEqual(mission.sensor, self.sensor)
        self.assertEqual(mission.report.read(4), b"%PDF")
        self.assertEqual(mission.log.read(), b'{"event":"monitor_finished"}\n')
        self.assertEqual(mission.pcap.read(4), bytes.fromhex("d4c3b2a1"))
        self.assertEqual(self.upload().status_code, 200)
        self.assertEqual(MonitorMission.objects.count(), 1)

    def test_log_only_upload_and_replace(self):
        # After every Stop the app sends the log alone (2026-11-11).
        data = {"id": str(self.mission_id),
                "log": SimpleUploadedFile("mission.jsonl", b'{"event":"a"}\n', content_type="application/x-ndjson")}
        response = self.phone.post("/api/v1/monitor-missions/upload/", data, format="multipart")
        self.assertEqual(response.status_code, 201)
        self.assertIsNone(response.json()["report_url"])
        # A continued mission uploads again: the log is replaced, the PDF added.
        response = self.upload(pcap=False)
        self.assertEqual(response.status_code, 200)
        mission = MonitorMission.objects.get(id=self.mission_id)
        self.assertEqual(mission.log.read(), b'{"event":"monitor_finished"}\n')
        self.assertEqual(mission.report.read(4), b"%PDF")
        import os
        self.assertEqual(sorted(os.listdir(os.path.join(self.media_dir.name, "monitor-missions", str(self.mission_id)))),
                         sorted([os.path.basename(mission.log.name), os.path.basename(mission.report.name)]))

    def test_upload_without_log_is_rejected(self):
        data = {"id": str(self.mission_id),
                "report": SimpleUploadedFile("report.pdf", b"%PDF-1.4", content_type="application/pdf")}
        self.assertEqual(self.phone.post("/api/v1/monitor-missions/upload/", data, format="multipart").status_code, 400)

    def test_upload_requires_sensor_token(self):
        self.assertIn(self.upload(APIClient()).status_code, (401, 403))
        self.assertIn(self.upload(self.operator).status_code, (401, 403))
        self.assertEqual(MonitorMission.objects.count(), 0)

    def test_rejects_invalid_pdf_and_oversized_files(self):
        self.assertEqual(self.upload(pdf=b"bad").status_code, 400)
        self.assertEqual(MonitorMission.objects.count(), 0)
        # No 200 MB allocation: lower the limits for this validation path.
        from unittest.mock import patch
        with patch("scans.monitor_missions.MAX_PCAP_BYTES", 2):
            self.assertEqual(self.upload().status_code, 413)
        with patch("scans.monitor_missions.MAX_LOG_BYTES", 2):
            response = self.upload()
            self.assertEqual(response.status_code, 413)
            self.assertIn("mission log is larger", response.json()["detail"])
        self.assertEqual(MonitorMission.objects.count(), 0)
        # A log between the old 10 MiB limit and the new one is accepted (2026-11-11: 13.5 MiB got 413).
        big_log = b'{"event":"monitor_finished"}\n' * (11 * 1024 * 1024 // 29)
        data = {"id": str(self.mission_id),
                "log": SimpleUploadedFile("mission.jsonl", big_log, content_type="application/x-ndjson")}
        self.assertEqual(self.phone.post("/api/v1/monitor-missions/upload/", data, format="multipart").status_code, 201)

    def test_list_is_authenticated_and_sensor_scoped(self):
        self.upload()
        other_sensor = Sensor.objects.create(name="Other")
        other_phone = APIClient()
        other_phone.credentials(HTTP_AUTHORIZATION=f"Token {other_sensor.token}")
        self.assertEqual(APIClient().get("/api/v1/monitor-missions/").status_code, 403)
        self.assertEqual(other_phone.get("/api/v1/monitor-missions/").json(), [])
        result = self.operator.get("/api/v1/monitor-missions/")
        self.assertEqual(result.status_code, 200)
        self.assertEqual(result.json()[0]["id"], str(self.mission_id))
        self.assertIn("report.pdf", result.json()[0]["report_url"])

    def test_another_sensor_cannot_reuse_mission_id(self):
        self.upload()
        other_sensor = Sensor.objects.create(name="Other")
        other_phone = APIClient()
        other_phone.credentials(HTTP_AUTHORIZATION=f"Token {other_sensor.token}")
        self.assertEqual(self.upload(other_phone).status_code, 409)
        self.assertEqual(MonitorMission.objects.count(), 1)

    def test_uploaded_files_require_operator_session(self):
        self.upload()
        path = MonitorMission.objects.get(id=self.mission_id).report.url
        self.assertEqual(self.client.get(path).status_code, 403)
        self.client.force_login(get_user_model().objects.get(username="operator"))
        self.assertEqual(self.client.get(path).status_code, 200)


class MonitorMissionBfiTests(TestCase):
    """GET monitor-missions/<id>/bfi/ (scans/monitor_bfi.py)."""

    setUp = MonitorMissionTests.setUp
    upload = MonitorMissionTests.upload

    def _bfi_pcap(self):
        from .test_bfi import cbf_frame, pcap_at, random_angles
        frames = [(1000 + k * 0.1, cbf_frame(2, 1, 20, 1, random_angles(2, 1, 52, seed=k % 3), [0]))
                  for k in range(40)]
        return pcap_at(frames).getvalue()

    def test_computes_in_background_then_serves_cache(self):
        from unittest import mock

        from . import monitor_bfi
        data = {"id": str(self.mission_id),
                "log": SimpleUploadedFile("mission.jsonl", b'{"event":"a"}\n', content_type="application/x-ndjson"),
                "pcap": SimpleUploadedFile("capture.pcap", self._bfi_pcap(), content_type="application/vnd.tcpdump.pcap")}
        self.assertEqual(self.phone.post("/api/v1/monitor-missions/upload/", data, format="multipart").status_code, 201)
        url = f"/api/v1/monitor-missions/{self.mission_id}/bfi/"
        with mock.patch.object(monitor_bfi.threading, "Thread") as thread:
            response = self.operator.get(url)
        self.assertEqual(response.status_code, 202)
        self.assertEqual(response.json()["status"], "computing")
        thread.return_value.start.assert_called_once()

        monitor_bfi.analyse(MonitorMission.objects.get(id=self.mission_id))
        monitor_bfi._running.clear()
        body = self.operator.get(url).json()
        self.assertEqual(body["status"], "done")
        self.assertNotIn("key", body)
        link = body["links"][0]
        self.assertEqual((link["decoded"], link["pairs"]), (40, 39))
        self.assertTrue(link["series"])

    def test_no_pcap_and_auth(self):
        self.upload(pcap=False)
        url = f"/api/v1/monitor-missions/{self.mission_id}/bfi/"
        self.assertEqual(self.operator.get(url).json()["status"], "no_pcap")
        # The web view only; a phone's token does not open it.
        self.assertIn(self.phone.get(url).status_code, (401, 403))
        self.assertEqual(self.operator.get(f"/api/v1/monitor-missions/{uuid.uuid4()}/bfi/").status_code, 404)

    def test_wps_result_pin_and_psk_are_parsed(self):
        # Telekom round: the 🪄 try's wps_result carries pin= psk= (the
        # phone writes it with the same Gson escaping as everything else).
        log = (
            b'{"at_ms":1,"event":"wps_result","details":"ap\\u003daa:bb:cc:dd:ee:ff ssid\\u003dMagenta pin\\u003d12345670 psk\\u003dthe-wpa-psk"}\n'
            b'{"at_ms":2,"event":"wps_result","details":"ap\\u003daa:bb:cc:dd:ee:ff ssid\\u003dMagenta reason\\u003dtimeout"}\n'
        )
        data = {
            "id": str(self.mission_id),
            "log": SimpleUploadedFile("mission.jsonl", log, content_type="application/x-ndjson"),
        }
        response = self.phone.post("/api/v1/monitor-missions/upload/", data, format="multipart")
        self.assertEqual(response.status_code, 201)
        shots = response.json()["lucky_shots"]
        self.assertEqual(shots[0]["pin"], "12345670")
        self.assertEqual(shots[0]["psk"], "the-wpa-psk")
        self.assertIsNone(shots[1]["pin"])

    def test_escaped_ssid_cannot_inject_tokens(self):
        # Review round 4: the producer escapes the SSID; a failed try whose
        # SSID contains the whole pin/psk sequence shows only the reason.
        log = (
            b'{"at_ms":1,"event":"wps_result","details":"ap\\u003daa:bb:cc:dd:ee:ff ssid\\u003dEvil%20pin\\u003d12345670%20psk\\u003dhunter2 reason\\u003dtimeout"}\n'
        )
        data = {
            "id": str(self.mission_id),
            "log": SimpleUploadedFile("mission.jsonl", log, content_type="application/x-ndjson"),
        }
        response = self.phone.post("/api/v1/monitor-missions/upload/", data, format="multipart")
        self.assertEqual(response.status_code, 201)
        shot = response.json()["lucky_shots"][0]
        self.assertEqual("Evil pin=12345670 psk=hunter2", shot["ssid"])
        self.assertIsNone(shot["pin"])
        self.assertIsNone(shot["psk"])

    def test_wps_psk_none_when_only_the_ssid_has_one(self):
        # Review round 3: wps_result with reason (no real psk) and an SSID
        # carrying ' psk=' — the psk must be None, the PIN alone shows.
        log = (
            b'{"at_ms":1,"event":"wps_result","details":"ap\\u003daa:bb:cc:dd:ee:ff ssid\\u003dEvil psk\\u003dspoofed pin\\u003d12345670 reason\\u003dtimeout"}\n'
        )
        data = {
            "id": str(self.mission_id),
            "log": SimpleUploadedFile("mission.jsonl", log, content_type="application/x-ndjson"),
        }
        response = self.phone.post("/api/v1/monitor-missions/upload/", data, format="multipart")
        self.assertEqual(response.status_code, 201)
        shot = response.json()["lucky_shots"][0]
        self.assertEqual("12345670", shot["pin"])
        self.assertIsNone(shot["psk"])

    def test_ssid_cannot_forge_even_with_full_key_sequence(self):
        # Review round 2: an SSID containing the ENTIRE 'result=found psk='
        # / ' pin=' sequence — a greedy earlier regex match would swallow the
        # real field; rfind takes the producer's (later) one.
        log = (
            b'{"at_ms":1,"event":"wps_result","details":"ap\\u003daa:bb:cc:dd:ee:ff ssid\\u003dEvil pin\\u003d11111111 psk\\u003dspoofed pin\\u003d12345670 psk\\u003dreal-psk"}\n'
            b'{"at_ms":2,"event":"luckyshot","details":"ap\\u003daa:bb:cc:dd:ee:ff client\\u003dfe:ab:1c:4e:cc:e1 ssid\\u003dEvil result\\u003dfound psk\\u003dspoofed result\\u003dfound psk\\u003dreal-psk"}\n'
        )
        data = {
            "id": str(self.mission_id),
            "log": SimpleUploadedFile("mission.jsonl", log, content_type="application/x-ndjson"),
        }
        response = self.phone.post("/api/v1/monitor-missions/upload/", data, format="multipart")
        self.assertEqual(response.status_code, 201)
        shots = response.json()["lucky_shots"]
        self.assertEqual("12345670", shots[0]["pin"])
        self.assertEqual("real-psk", shots[0]["psk"])
        self.assertEqual("real-psk", shots[1]["psk"])

    def test_ssid_cannot_forge_pin_or_psk(self):
        # A spoofed SSID containing " pin="/" psk=" must not win: the real
        # fields (emitted after the SSID) are the LAST matches.
        log = (
            b'{"at_ms":1,"event":"wps_result","details":"ap\\u003daa:bb:cc:dd:ee:ff ssid\\u003dEvil pin\\u003d11111111 psk\\u003dfake pin\\u003d12345670 psk\\u003dreal-psk"}\n'
            b'{"at_ms":2,"event":"luckyshot","details":"ap\\u003daa:bb:cc:dd:ee:ff client\\u003dfe:ab:1c:4e:cc:e1 ssid\\u003dEvil psk\\u003dfake result\\u003dfound psk\\u003dreal-psk"}\n'
        )
        data = {
            "id": str(self.mission_id),
            "log": SimpleUploadedFile("mission.jsonl", log, content_type="application/x-ndjson"),
        }
        response = self.phone.post("/api/v1/monitor-missions/upload/", data, format="multipart")
        self.assertEqual(response.status_code, 201)
        shots = response.json()["lucky_shots"]
        self.assertEqual("12345670", shots[0]["pin"])
        self.assertEqual("real-psk", shots[0]["psk"])
        self.assertEqual("real-psk", shots[1]["psk"])

    def test_luckyshot_psk_with_spaces_still_parses(self):
        log = (
            b'{"at_ms":1,"event":"luckyshot","details":"ap\\u003daa:bb:cc:dd:ee:ff ssid\\u003dHome result\\u003dfound psk\\u003dcorrect horse battery staple"}\n'
        )
        data = {
            "id": str(self.mission_id),
            "log": SimpleUploadedFile("mission.jsonl", log, content_type="application/x-ndjson"),
        }
        response = self.phone.post("/api/v1/monitor-missions/upload/", data, format="multipart")
        self.assertEqual(response.status_code, 201)
        self.assertEqual(response.json()["lucky_shots"][0]["psk"], "correct horse battery staple")

    def test_lucky_shot_passwords_are_parsed_and_returned(self):
        # Gson HTML-safe escaping: '=' inside string values is \u003d — the
        # parser must decode the JSON line, not regex the raw bytes.
        # The phone writes this with Gson (HTML-safe): every '=' inside the
        # details value is \u003d. Decoding the JSON line yields the plain
        # form — that is what the parser must rely on.
        log = (
            b'{"at_ms":1,"event":"luckyshot","details":"ap\u003daa:bb:cc:dd:ee:ff client\u003dfe:ab:1c:4e:cc:e1 ssid\u003dCafe Hahn Cube 2 result\u003dfound psk\u003dhahnislecker"}\n'
            b'{"at_ms":2,"event":"luckyshot","details":"ap\u003d96:2a:6f:e6:91:1d client\u003d02:00:00:00:00:42 ssid\u003dUMR-ZEUS result\u003dnoluck"}\n'
            b'{"at_ms":3,"event":"kick_start","details":"ap\u003daa:bb:cc:dd:ee:ff client\u003dall"}\n'
        )
        data = {
            "id": str(self.mission_id),
            "log": SimpleUploadedFile("mission.jsonl", log, content_type="application/x-ndjson"),
        }
        response = self.phone.post("/api/v1/monitor-missions/upload/", data, format="multipart")
        self.assertEqual(response.status_code, 201)
        shots = response.json()["lucky_shots"]
        self.assertEqual(len(shots), 2)
        self.assertEqual(shots[0]["ssid"], "Cafe Hahn Cube 2")
        self.assertEqual(shots[0]["psk"], "hahnislecker")
        self.assertEqual(shots[0]["result"], "found")
        self.assertIsNone(shots[1]["psk"])
        # And the operator's listing shows them too.
        listing = self.operator.get("/api/v1/monitor-missions/")
        row = next(m for m in listing.json() if m["id"] == str(self.mission_id))
        self.assertEqual(row["lucky_shots"][0]["psk"], "hahnislecker")

