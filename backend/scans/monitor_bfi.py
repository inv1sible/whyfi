"""Beamforming feedback (BFI) of one uploaded monitor mission, for the WebUI.

GET monitor-missions/<id>/bfi/ answers with the per-link report counts and
motion series from scans/bfi.py. A 200 MB PCAP takes a while in pure Python,
so the first request starts the analysis in a background thread and answers
202 {"status": "computing"}; the page polls until the result is stored next
to the capture as bfi.json. The cache is keyed by the PCAP's name and size
and by ANALYSIS_VERSION, so a re-uploaded capture or a changed analysis is
computed again.
"""
import json
import logging
import threading

from django.core.files.base import ContentFile
from rest_framework import status
from rest_framework.authentication import SessionAuthentication
from rest_framework.decorators import api_view, authentication_classes, permission_classes
from rest_framework.permissions import IsAuthenticated
from rest_framework.response import Response

from sensors.scoping import scoped_sensor_ids

from . import bfi
from .models import MonitorMission

log = logging.getLogger(__name__)

ANALYSIS_VERSION = 1
_running: set[str] = set()
_running_lock = threading.Lock()


def _cache_name(mission: MonitorMission) -> str:
    return f"monitor-missions/{mission.id}/bfi.json"


def _cache_key(mission: MonitorMission) -> dict:
    return {"version": ANALYSIS_VERSION, "pcap": mission.pcap.name, "pcap_bytes": mission.pcap.size}


def read_cached(mission: MonitorMission) -> dict | None:
    storage = mission.pcap.storage
    name = _cache_name(mission)
    if not storage.exists(name):
        return None
    try:
        with storage.open(name, "rb") as f:
            data = json.load(f)
    except (OSError, ValueError):
        return None
    return data if data.get("key") == _cache_key(mission) else None


def analyse(mission: MonitorMission) -> dict:
    key = _cache_key(mission)
    try:
        with mission.pcap.open("rb") as f:
            result = {"status": "done", **bfi.motion_by_link(f)}
    except bfi.PcapError as exc:
        result = {"status": "failed", "reason": str(exc)}
    result["key"] = key
    storage = mission.pcap.storage
    name = _cache_name(mission)
    if storage.exists(name):
        storage.delete(name)
    storage.save(name, ContentFile(json.dumps(result).encode()))
    return result


def _run(mission_id: str) -> None:
    try:
        mission = MonitorMission.objects.get(pk=mission_id)
        analyse(mission)
    except Exception:  # noqa: BLE001 - logged; the page shows "failed" via the next poll
        log.exception("BFI analysis of mission %s failed", mission_id)
    finally:
        with _running_lock:
            _running.discard(mission_id)


@api_view(["GET"])
@authentication_classes([SessionAuthentication])
@permission_classes([IsAuthenticated])
def monitor_mission_bfi(request, mission_id):
    mission = MonitorMission.objects.select_related("sensor").filter(pk=mission_id).first()
    if mission is None:
        return Response({"detail": "Mission not found."}, status=status.HTTP_404_NOT_FOUND)
    # A scoped viewer may only open a mission from one of their own sensors;
    # anyone else's reads as not found (never "forbidden", which would confirm
    # it exists). Superusers (scoped_sensor_ids is None) see every mission.
    visible = scoped_sensor_ids(request.user)
    if visible is not None and (mission.sensor_id is None or str(mission.sensor_id) not in set(visible)):
        return Response({"detail": "Mission not found."}, status=status.HTTP_404_NOT_FOUND)
    meta = {
        "mission": str(mission.id),
        "sensor": mission.sensor.name if mission.sensor else "Deleted sensor",
        "uploaded_at": mission.uploaded_at,
    }
    if not mission.pcap:
        return Response({**meta, "status": "no_pcap"})
    cached = read_cached(mission)
    if cached is not None:
        cached.pop("key", None)
        return Response({**meta, **cached})
    key = str(mission.id)
    with _running_lock:
        start = key not in _running
        _running.add(key)
    if start:
        threading.Thread(target=_run, args=(key,), daemon=True, name=f"bfi-{key[:8]}").start()
    return Response({**meta, "status": "computing"}, status=status.HTTP_202_ACCEPTED)
