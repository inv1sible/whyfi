"""Manual transfer of completed USB monitor missions."""
import json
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

                # Credential fields anchor on the LAST occurrence (review):
                # the producer emits pin/psk after the SSID, so a spoofed
                # SSID containing " pin="/" psk=" only ever produces an
                # EARLIER match — the real fields are the last. The psk
                # anchor stays event-aware (luckyshot psks round-trip spaces,
                # wps psks are space-bounded).
                is_wps = row.get("event") == "wps_result"

                def last(pattern):
                    ms = list(re.finditer(pattern, details))
                    return ms[-1] if ms else None

                # luckyshot's psk follows 'result=found' (the producer's
                # order); an SSID's earlier 'result=found psk=' cannot win
                # because the real one is later.
                psk_m = last(r" psk=(\S+)$") if is_wps else last(r"result=found psk=(.+)$")
                shot = {
                    "at_ms": row.get("at_ms"),
                    "ap": grab(_LUCKYSHOT_AP),
                    "client": grab(_LUCKYSHOT_CLIENT),
                    "ssid": grab(_LUCKYSHOT_SSID).strip() if grab(_LUCKYSHOT_SSID) else None,
                    "result": grab(_LUCKYSHOT_RESULT),
                    "psk": psk_m.group(1) if psk_m else None,
                }
                if is_wps:
                    m = last(r" pin=(\d+)(?= |$)")
                    shot["pin"] = m.group(1) if m else None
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
    import_safely(mission, force=existing is not None)
    mission.refresh_from_db()
    return Response(mission_data(mission), status=status.HTTP_200_OK if existing else status.HTTP_201_CREATED)
