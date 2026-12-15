"""Round-trip tests for scans/bfi.py against synthesized capture frames.

Plain unittest (no database), so it also runs without Postgres:
    cd backend && python -m unittest scans.test_bfi
"""

import io
import math
import random
import struct
import unittest
import zlib

from scans import bfi

AP = bytes.fromhex("020000000001")
STA = bytes.fromhex("020000000002")


def mimo_control(nc, nr, width, grouping, codebook=1, mu=False, remaining=0, first=True, token=5):
    v = (nc - 1) | (nr - 1) << 3 | {20: 0, 40: 1, 80: 2, 160: 3}[width] << 6
    v |= {1: 0, 2: 1, 4: 2}[grouping] << 8 | codebook << 10 | int(mu) << 11
    v |= remaining << 12 | int(first) << 15 | token << 18
    return v.to_bytes(3, "little")


def cbf_frame(nr, nc, width, grouping, angles, snr_raw, codebook=1, subtype=14, category=21, **kw):
    order = bfi.angle_order(nr, nc)
    b_psi, b_phi = bfi._CODEBOOK_BITS[(kw.get("mu", False), codebook)]
    acc, pos = 0, 0
    for row in angles:
        for (kind, _, _), q in zip(order, row):
            bits = b_phi if kind == "phi" else b_psi
            acc |= q << pos
            pos += bits
    packed = acc.to_bytes(math.ceil(pos / 8), "little")
    header = bytes([subtype << 4, 0, 0, 0]) + AP + STA + AP + b"\x00\x00"
    body = bytes([category, 0]) + mimo_control(nc, nr, width, grouping, codebook, **kw)
    body += bytes(s & 0xFF for s in snr_raw) + packed
    frame = header + body
    return frame + struct.pack("<I", zlib.crc32(frame))


def pcap(frames, linktype=105):
    out = io.BytesIO()
    out.write(struct.pack("<IHHiIII", 0xA1B2C3D4, 2, 4, 0, 0, 65535, linktype))
    for k, f in enumerate(frames):
        out.write(struct.pack("<IIII", 1000 + k, 0, len(f), len(f)))
        out.write(f)
    out.seek(0)
    return out


def random_angles(nr, nc, ns, codebook=1, mu=False, seed=1):
    rng = random.Random(seed)
    b_psi, b_phi = bfi._CODEBOOK_BITS[(mu, codebook)]
    order = bfi.angle_order(nr, nc)
    return [[rng.randrange(2 ** (b_phi if k == "phi" else b_psi)) for k, _, _ in order]
            for _ in range(ns)]


class AngleOrderTest(unittest.TestCase):
    def test_counts_match_standard(self):
        expected = {(2, 1): 2, (2, 2): 2, (3, 1): 4, (3, 2): 6, (3, 3): 6,
                    (4, 1): 6, (4, 2): 10, (4, 3): 12, (4, 4): 12}
        for (nr, nc), na in expected.items():
            self.assertEqual(len(bfi.angle_order(nr, nc)), na, (nr, nc))

    def test_3x2_order(self):
        names = [f"{k}{l}{i}" for k, l, i in bfi.angle_order(3, 2)]
        self.assertEqual(names, ["phi11", "phi21", "psi21", "psi31", "phi22", "psi32"])


class ReconstructTest(unittest.TestCase):
    def test_2x1_closed_form(self):
        v = bfi.reconstruct_v(2, 1, {(1, 1): 0.7}, {(2, 1): 0.3})
        self.assertAlmostEqual(v[0][0], math.cos(0.3) * complex(math.cos(0.7), math.sin(0.7)))
        self.assertAlmostEqual(v[1][0], math.sin(0.3))

    def test_columns_orthonormal_and_last_row_real(self):
        report = bfi.parse_report(cbf_frame(4, 2, 80, 4, random_angles(4, 2, 62), [0, 8]))
        for v in report.v_matrices():
            for a in range(2):
                for b in range(2):
                    dot = sum(v[r][a].conjugate() * v[r][b] for r in range(4))
                    self.assertAlmostEqual(abs(dot), 1.0 if a == b else 0.0, places=9)
                self.assertAlmostEqual(v[3][a].imag, 0.0, places=9)
                self.assertGreaterEqual(v[3][a].real, -1e-12)


class ParseTest(unittest.TestCase):
    def test_round_trip_2x2_20mhz(self):
        angles = random_angles(2, 2, 52)
        report = bfi.parse_report(cbf_frame(2, 2, 20, 1, angles, [-128, 127]), 3.5)
        self.assertTrue(report.decoded, report.error)
        self.assertEqual(report.standard, "vht")
        self.assertEqual(report.beamformee, "02:00:00:00:00:02")
        self.assertEqual(report.beamformer, "02:00:00:00:00:01")
        self.assertEqual((report.mimo.nr, report.mimo.nc, report.mimo.sounding_token), (2, 2, 5))
        self.assertEqual(report.snr_db, [-10.0, 53.75])
        self.assertEqual(report.angles, angles)

    def test_round_trip_su_codebook0_and_mu(self):
        for codebook, mu in ((0, False), (1, True)):
            angles = random_angles(3, 1, 30, codebook, mu, seed=codebook)
            frame = cbf_frame(3, 1, 20, 2, angles, [12], codebook=codebook, mu=mu)
            report = bfi.parse_report(frame)
            self.assertEqual(report.angles, angles, (codebook, mu))

    def test_action_frame_without_fcs(self):
        frame = cbf_frame(2, 1, 40, 4, random_angles(2, 1, 30), [0], subtype=13)[:-4]
        self.assertTrue(bfi.parse_report(frame).decoded)

    def test_segmented_and_truncated_are_reported_not_decoded(self):
        angles = random_angles(2, 1, 52)
        seg = bfi.parse_report(cbf_frame(2, 1, 20, 1, angles, [0], remaining=1))
        self.assertFalse(seg.decoded)
        self.assertIn("segmented", seg.error)
        short = cbf_frame(2, 1, 20, 1, angles, [0])[:-14]
        self.assertIn("truncated", bfi.parse_report(short).error)

    def test_he_counted_other_actions_ignored(self):
        he = cbf_frame(2, 1, 20, 1, random_angles(2, 1, 52), [0], category=30)
        self.assertEqual(bfi.parse_report(he).standard, "he")
        self.assertFalse(bfi.parse_report(he).decoded)
        other = bytearray(cbf_frame(2, 1, 20, 1, random_angles(2, 1, 52), [0])[:-4])
        other[25] = 1  # VHT Group ID Management
        self.assertIsNone(bfi.parse_report(bytes(other)))
        beacon = bytes([0x80, 0]) + bytes(40)
        self.assertIsNone(bfi.parse_report(beacon))


class PcapTest(unittest.TestCase):
    def test_summary(self):
        frames = [
            cbf_frame(2, 1, 80, 2, random_angles(2, 1, 122, seed=k), [4]) for k in range(3)
        ] + [bytes([0x80, 0]) + bytes(40),
             cbf_frame(2, 1, 20, 1, random_angles(2, 1, 52), [0], remaining=2)]
        s = bfi.summarize_pcap(pcap(frames), keep_reports=True)
        self.assertEqual((s["frames"], s["vht_reports"], s["decoded"]), (5, 4, 3))
        link = s["links"]["02:00:00:00:00:02>02:00:00:00:00:01"]
        self.assertEqual(link["reports"], 4)
        self.assertEqual(link["shapes"]["2x1 80MHz Ng2 SU"], 3)
        self.assertEqual(len(s["reports"]), 3)
        self.assertEqual(s["undecoded"], {"segmented report, not reassembled": 1})

    def test_radiotap_and_truncated_tail(self):
        frame = cbf_frame(2, 2, 20, 4, random_angles(2, 2, 16), [0, 0])
        rt = b"\x00\x00\x08\x00\x00\x00\x00\x00" + frame
        data = pcap([rt], linktype=127).getvalue()
        s = bfi.summarize_pcap(io.BytesIO(data + b"\x01\x02\x03"))
        self.assertEqual(s["decoded"], 1)

    def test_rejects_pcapng(self):
        with self.assertRaises(bfi.PcapError):
            list(bfi.iter_pcap(io.BytesIO(b"\x0a\x0d\x0d\x0a" + bytes(40))))


if __name__ == "__main__":
    unittest.main()
