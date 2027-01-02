"""Manual transfer of completed USB monitor missions."""
import json
import django.db
import concurrent.futures
import threading
import re
import uuid

from rest_framework import status
from rest_framework.authentication import SessionAuthentication
from rest_framework.decorators import api_view, authentication_classes, parser_classes, permission_classes
from rest_framework.parsers import MultiPartParser
from rest_framework.permissions import IsAuthenticated
from rest_framework.response import Response

from sensors.authentication import SensorTokenAuthentication
from sensors.models import Sensor
from sensors.scoping import scoped_sensor_ids

from .models import MonitorMission
from .monitor_import import import_safely

# A long mission writes a log of tens of MiB (13.5 MiB seen on 2026-11-11,
# which the earlier 10 MiB limit refused with 413).
MAX_LOG_BYTES = 200 * 1024 * 1024
MAX_REPORT_BYTES = 25 * 1024 * 1024
MAX_PCAP_BYTES = 200 * 1024 * 1024


def mission_data(mission):
    return {
        "id": str(mission.id),
        "sensor": mission.sensor.name if mission.sensor else "Deleted sensor",
        "uploaded_at": mission.uploaded_at,
        "report_url": mission.report.url if mission.report else None,
        "log_url": mission.log.url,
        "pcap_url": mission.pcap.url if mission.pcap else None,
        "report_bytes": mission.report.size if mission.report else 0,
        "log_bytes": mission.log.size,
        "pcap_bytes": mission.pcap.size if mission.pcap else 0,
        # USB AP readings stored as WiFi observations ("<phone>_USB").
        "imported_at": mission.imported_at,
        "import_summary": mission.import_summary,
        # 🔑 Lucky-shot results parsed from the log at upload.
        "lucky_shots": mission.lucky_shots,
    }


# Luckyshot details are "ap=... client=... ssid=... result=... [psk=...]";
# the phone writes them via Gson, whose HTML-safe mode escapes '=' as
# \u003d INSIDE the serialized value — so decode each line as JSON first
# and match the DECODED details, never the raw bytes.
_LUCKYSHOT_AP = re.compile(r"ap=(\S+)")
_LUCKYSHOT_CLIENT = re.compile(r"client=(\S+)")
_LUCKYSHOT_SSID = re.compile(r"ssid=(.*?)(?= (?:pin|psk|result|reason)=|$)")
_LUCKYSHOT_RESULT = re.compile(r"result=(\S+)")


def parse_lucky_shots(log_field):
    """Extract the lucky-shot attempts from a mission log (streamed)."""
    shots = []
    try:
        with log_field.open("rb") as f:
            for raw in f:
                if b"luckyshot" not in raw and b"wps_result" not in raw:
                    continue
                try:
                    row = json.loads(raw)
                except ValueError:
                    continue
                if row.get("event") not in ("luckyshot", "wps_result"):
                    continue
                details = row.get("details", "")

                def grab(pattern):
                    m = pattern.search(details)
                    return m.group(1) if m else None

                # Credential fields anchor at the LAST occurrence BY
                # POSITION (review round 2: a greedy regex match from an
                # earlier, SSID-injected token swallows the real one;
                # rfind cannot). The producer emits pin/psk after the SSID,
                # so the last key token is always the real field.
                is_wps = row.get("event") == "wps_result"

                def after_last(key):
                    i = details.rfind(key)
                    return details[i + len(key):] if i >= 0 else None

                if is_wps:
                    # The producer's order is pin then psk: a psk is real only
                    # when it sits AFTER the last pin (review round 3 — an
                    # SSID's ' psk=' cannot follow the producer's pin).
                    pin_i = details.rfind(" pin=")
                    psk_i = details.rfind(" psk=")
                    raw_psk = None
                    if pin_i >= 0 and psk_i > pin_i:
                        m = re.match(r"\S+", details[psk_i + 5:])
                        raw_psk = m.group(0) if m else None
                else:
                    raw_psk = after_last("result=found psk=")
                # The producer escapes the SSID (space -> %20, % -> %25) so
                # key tokens cannot be injected from it; decode for display
                # (legacy unescaped values decode unchanged).
                def unescape(value):
                    return value.replace("%20", " ").replace("%25", "%")

                shot = {
                    "at_ms": row.get("at_ms"),
                    "ap": grab(_LUCKYSHOT_AP),
                    "client": grab(_LUCKYSHOT_CLIENT),
                    "ssid": unescape(grab(_LUCKYSHOT_SSID).strip()) if grab(_LUCKYSHOT_SSID) else None,
                    "result": grab(_LUCKYSHOT_RESULT),
                    "psk": raw_psk,
                }
                if is_wps:
                    tail = after_last(" pin=") or ""
                    m = re.match(r"\d+(?= |$)", tail)
                    shot["pin"] = m.group(0) if m else None
                shots.append(shot)
    except OSError:
        return shots
    return shots


@api_view(["GET"])
@authentication_classes([SessionAuthentication, SensorTokenAuthentication])
@permission_classes([IsAuthenticated])
def monitor_missions(request):
    missions = MonitorMission.objects.select_related("sensor")
    if isinstance(request.user, Sensor):
        missions = missions.filter(sensor=request.user)
    else:
        # A scoped human sees only missions from the sensors assigned to them;
        # a superuser sees all (scoped_sensor_ids returns None).
        ids = scoped_sensor_ids(request.user)
        if ids is not None:
            missions = missions.filter(sensor_id__in=ids)
    return Response([mission_data(mission) for mission in missions])



# Background mission imports: bounded, DB-hygienic (security review 14).
_IMPORT_EXECUTOR = concurrent.futures.ThreadPoolExecutor(
    max_workers=1, thread_name_prefix="mission-import")


def _import_in_thread(mission: MonitorMission, force: bool) -> None:
    try:
        import_safely(mission, force=force)
    finally:
        django.db.close_old_connections()


@api_view(["POST"])
@authentication_classes([SensorTokenAuthentication])
@permission_classes([IsAuthenticated])
@parser_classes([MultiPartParser])
def upload_monitor_mission(request):
    if not isinstance(request.user, Sensor):
        return Response({"detail": "A sensor token is required."}, status=status.HTTP_403_FORBIDDEN)
    try:
        mission_id = uuid.UUID(str(request.data.get("id", "")))
    except ValueError:
        return Response({"detail": "A valid mission id is required."}, status=status.HTTP_400_BAD_REQUEST)
    existing = MonitorMission.objects.filter(id=mission_id).first()
    if existing and existing.sensor_id != request.user.id:
        return Response({"detail": "Mission id already belongs to another sensor."}, status=status.HTTP_409_CONFLICT)

    # The log is what the server needs (scans/monitor_import.py); the PDF and
    # PCAP are optional, so the app can upload after every Stop (2026-11-11).
    report = request.FILES.get("report")
    log = request.FILES.get("log")
    pcap = request.FILES.get("pcap")
    if not log:
        return Response({"detail": "The mission log is required."}, status=status.HTTP_400_BAD_REQUEST)
    for name, upload, limit in (("log", log, MAX_LOG_BYTES), ("report", report, MAX_REPORT_BYTES), ("PCAP", pcap, MAX_PCAP_BYTES)):
        if upload and upload.size > limit:
            return Response({"detail": f"The mission {name} is larger than the server accepts ({limit // (1024 * 1024)} MiB)."},
                            status=status.HTTP_413_REQUEST_ENTITY_TOO_LARGE)
    if report:
        if report.read(4) != b"%PDF":
            return Response({"detail": "Invalid PDF report."}, status=status.HTTP_400_BAD_REQUEST)
        report.seek(0)
    if pcap:
        if pcap.read(4) not in (bytes.fromhex("d4c3b2a1"), bytes.fromhex("a1b2c3d4")):
            return Response({"detail": "Invalid PCAP capture."}, status=status.HTTP_400_BAD_REQUEST)
        pcap.seek(0)

    # A new upload of the same mission (continued, or re-sent) replaces the
    # files it carries; files it leaves out are kept.
    mission = existing or MonitorMission(id=mission_id, sensor=request.user)
    replaced, written = [], []
    try:
        for field_name, upload, filename in (("report", report, "report.pdf"), ("log", log, "mission.jsonl"),
                                             ("pcap", pcap, "capture.pcap")):
            if not upload:
                continue
            field = getattr(mission, field_name)
            if field.name:
                replaced.append(field.name)
            field.save(filename, upload, save=False)
            written.append(field)
        mission.save()
    except Exception:
        # Storage writes happen before the DB insert. Keep a failed transfer
        # retryable without leaving partially written files behind.
        for field in written:
            if field.name:
                field.delete(save=False)
        raise
    storage = mission.log.storage
    current = {mission.report.name, mission.log.name, mission.pcap.name}
    for name in replaced:
        if name not in current:
            storage.delete(name)
    # 🔑 Lucky-shot results ride in the log (maintainer 2026-12-30):
    # parse them out so the PWA can show found passwords per mission.
    if log:
        mission.lucky_shots = parse_lucky_shots(mission.log)
        mission.save(update_fields=["lucky_shots"])
    # Import in the background (the karma bench: a 42 MB log's import
    # outran gunicorn's sync worker — HTTP 500 at the phone, 2027-01-02).
    # The response returns "importing"; the pool stores the real summary.
    # One worker: bounded (unbounded stacking impossible) and a drain
# barrier genuinely means the last import finished
    # (security review 14); a crashed run self-heals — the next upload of
    # the same mission forces a re-import (imported_at stays NULL).
    MonitorMission.objects.filter(pk=mission.pk).update(
        import_summary={"status": "importing"})
    _IMPORT_EXECUTOR.submit(_import_in_thread, mission, existing is not None)
    mission.refresh_from_db()
    return Response(mission_data(mission), status=status.HTTP_200_OK if existing else status.HTTP_201_CREATED)
