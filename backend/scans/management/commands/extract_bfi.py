"""Decode beamforming feedback (BFI) from monitor-mission PCAPs (scans/bfi.py).

    manage.py extract_bfi --mission <uuid>                 # summary of one upload
    manage.py extract_bfi --pcap capture.pcap              # any local PCAP
    manage.py extract_bfi --mission <uuid> --csv bfi.csv   # one row per report
    manage.py extract_bfi --mission <uuid> --beamformee aa:bb:cc:dd:ee:ff --csv bfi.csv

The CSV is the hand-off to feature extraction or a model: timestamp, link,
report shape, per-stream SNR, then every angle index per subcarrier in
angle_order() order (columns named like ``sc012_phi11``). Read-only: nothing
is written to the database.
"""
import csv
import json

from django.core.management.base import BaseCommand, CommandError

from scans import bfi
from scans.models import MonitorMission


class Command(BaseCommand):
    help = "Decode compressed beamforming reports from a monitor-mission PCAP."

    def add_arguments(self, parser):
        source = parser.add_mutually_exclusive_group(required=True)
        source.add_argument("--mission", help="uploaded mission id")
        source.add_argument("--pcap", help="path to a classic PCAP file")
        parser.add_argument("--beamformee", help="only reports sent by this MAC")
        parser.add_argument("--csv", help="write one row per decoded report here")

    def handle(self, *args, **options):
        if options["mission"]:
            mission = MonitorMission.objects.filter(pk=options["mission"]).first()
            if mission is None:
                raise CommandError("mission not found")
            if not mission.pcap:
                raise CommandError("mission has no PCAP")
            handle = mission.pcap.open("rb")
        else:
            handle = open(options["pcap"], "rb")
        try:
            summary = bfi.summarize_pcap(handle, keep_reports=bool(options["csv"]))
        except bfi.PcapError as exc:
            raise CommandError(str(exc)) from exc
        finally:
            handle.close()

        reports = summary.pop("reports")
        if options["beamformee"]:
            want = options["beamformee"].lower()
            reports = [r for r in reports if r.beamformee == want]
        self.stdout.write(json.dumps(summary, indent=2))

        if options["csv"]:
            written = self._write_csv(options["csv"], reports)
            self.stdout.write(f"{written} reports written to {options['csv']}")

    def _write_csv(self, path, reports):
        # One shape per file keeps the columns fixed; mixed shapes are skipped.
        shapes = {}
        for r in reports:
            m = r.mimo
            shapes.setdefault((m.nr, m.nc, m.bandwidth_mhz, m.grouping), []).append(r)
        if not shapes:
            return 0
        shape, rows = max(shapes.items(), key=lambda kv: len(kv[1]))
        if len(shapes) > 1:
            self.stderr.write(f"several report shapes; writing the most common {shape}, skipping the rest")
        nr, nc, _, _ = shape
        names = [f"{k}{l}{i}" for k, l, i in bfi.angle_order(nr, nc)]
        ns = rows[0].mimo.subcarriers
        header = ["timestamp", "beamformee", "beamformer", "nr", "nc", "bandwidth_mhz", "grouping",
                  "mu", "codebook", "sounding_token"] + [f"snr_db_{k + 1}" for k in range(nc)]
        header += [f"sc{s:03d}_{n}" for s in range(ns) for n in names]
        with open(path, "w", newline="") as out:
            w = csv.writer(out)
            w.writerow(header)
            for r in rows:
                m = r.mimo
                w.writerow([f"{r.timestamp:.6f}", r.beamformee, r.beamformer, m.nr, m.nc, m.bandwidth_mhz,
                            m.grouping, int(m.mu), m.codebook, m.sounding_token, *r.snr_db,
                            *(q for sc in r.angles for q in sc)])
        return len(rows)
