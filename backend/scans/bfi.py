"""Beamforming feedback (BFI) from monitor-mission PCAPs.

A Wi-Fi beamformee answers its beamformer's sounding with a *compressed
beamforming report*: an Action / Action No Ack management frame whose body
carries quantized Givens angles (phi/psi) per subcarrier group. The frame is
sent in clear text, so a passive monitor capture contains it. The angles are
a compressed form of the beamforming matrix V, which follows the channel, so
their change over time is a usable sensing signal (see Wi-BFI, BeeFI,
BFMSense).

Scope of this module:

* Decodes **VHT (802.11ac)** compressed beamforming reports completely:
  MIMO control field, per-stream average SNR, every angle per subcarrier,
  and an optional reconstruction of V.
* **HE (802.11ax)** single-user reports are decoded the same way; the
  subcarrier count is taken from the report length (see parse_report). HE
  MU and CQI reports are counted, not decoded. The RTL8812AU cannot
  demodulate HE PPDUs, but clients send the report itself in a non-HE PPDU
  often enough: a real capture on 2026-11-11 held 108 HE reports and no VHT.
* Segmented reports (remaining segments > 0) are counted, not reassembled.

Pure Python like ``localization.py`` - no numpy, so the backend image keeps
its dependency list. Angles are returned as quantization indices *and*
radians; downstream feature extraction or models can convert to arrays.

Measurements stay measurements: a BFI time series says the channel between
two radios changed, not why. Anything inferred from it (motion, presence)
is an estimate with its own uncertainty and must stay labelled as such.
"""

from __future__ import annotations

import cmath
import math
import struct
import zlib
from dataclasses import dataclass, field
from typing import BinaryIO, Iterator

DLT_IEEE802_11 = 105
DLT_IEEE802_11_RADIOTAP = 127

CATEGORY_VHT = 21
CATEGORY_HE = 30
ACTION_COMPRESSED_BEAMFORMING = 0

# 802.11-2020 Table 9-91 (VHT): subcarriers Ns per channel width and grouping.
_NS = {
    20: {1: 52, 2: 30, 4: 16},
    40: {1: 108, 2: 58, 4: 30},
    80: {1: 234, 2: 122, 4: 62},
    160: {1: 468, 2: 244, 4: 124},
}
_WIDTHS = {0: 20, 1: 40, 2: 80, 3: 160}
_GROUPING = {0: 1, 1: 2, 2: 4}
# (b_psi, b_phi) by (feedback is MU, codebook information bit).
_CODEBOOK_BITS = {
    (False, 0): (2, 4), (False, 1): (4, 6),
    (True, 0): (5, 7), (True, 1): (7, 9),
}


class PcapError(ValueError):
    pass


@dataclass
class VhtMimoControl:
    nc: int
    nr: int
    bandwidth_mhz: int
    grouping: int
    codebook: int
    mu: bool
    remaining_segments: int
    first_segment: bool
    sounding_token: int
    # HE only: subcarriers inferred from the report length (see parse_report),
    # the RU span, and the CQI feedback type.
    standard: str = "vht"
    ns: int | None = None
    ru_start: int = 0
    ru_end: int = 0
    cqi: bool = False

    @property
    def single_segment(self) -> bool:
        return self.first_segment and self.remaining_segments == 0

    @property
    def angle_bits(self) -> tuple[int, int]:
        """(b_psi, b_phi)."""
        return _CODEBOOK_BITS[(self.mu, self.codebook)]

    @property
    def subcarriers(self) -> int:
        return self.ns if self.ns is not None else _NS[self.bandwidth_mhz][self.grouping]

    @property
    def shape(self) -> str:
        base = f"{self.nr}x{self.nc} {self.bandwidth_mhz}MHz Ng{self.grouping} {'MU' if self.mu else 'SU'}"
        return f"HE {base} Ns{self.ns}" if self.standard == "he" else base

    @property
    def layout(self) -> tuple:
        """Everything two reports must share to be compared angle by angle."""
        return (self.standard, self.nr, self.nc, self.bandwidth_mhz, self.grouping, self.codebook, self.mu,
                self.subcarriers)


@dataclass
class BfiReport:
    timestamp: float
    beamformee: str  # transmitter of the report (addr2)
    beamformer: str  # receiver of the report (addr1), usually the AP
    standard: str  # "vht" or "he"
    mimo: VhtMimoControl | None = None
    snr_db: list[float] = field(default_factory=list)
    # angles[subcarrier] = list of quantization indices in angle_order() order
    angles: list[list[int]] | None = None
    error: str = ""

    @property
    def decoded(self) -> bool:
        return self.angles is not None

    def angles_rad(self) -> list[list[float]]:
        """Angles in radians, same layout as :attr:`angles`."""
        if self.angles is None or self.mimo is None:
            return []
        b_psi, b_phi = self.mimo.angle_bits
        kinds = [k for k, _, _ in angle_order(self.mimo.nr, self.mimo.nc)]
        return [
            [dequantize_phi(q, b_phi) if kind == "phi" else dequantize_psi(q, b_psi)
             for kind, q in zip(kinds, row)]
            for row in self.angles
        ]

    def v_matrices(self) -> list[list[list[complex]]]:
        """Reconstructed Nr x Nc beamforming matrix per subcarrier."""
        if self.mimo is None:
            return []
        order = angle_order(self.mimo.nr, self.mimo.nc)
        out = []
        for row in self.angles_rad():
            phi = {(i, l): a for (k, i, l), a in zip(order, row) if k == "phi"}
            psi = {(i, l): a for (k, i, l), a in zip(order, row) if k == "psi"}
            out.append(reconstruct_v(self.mimo.nr, self.mimo.nc, phi, psi))
        return out


# --- angle layout and quantization ---------------------------------------

def angle_order(nr: int, nc: int) -> list[tuple[str, int, int]]:
    """Angle names in transmission order, 1-based as in the standard.

    ("phi", l, i) is phi_{l,i}; ("psi", l, i) is psi_{l,i}. For every column
    i the phis phi_{i..Nr-1,i} come first, then the psis psi_{i+1..Nr,i}.
    """
    order: list[tuple[str, int, int]] = []
    for i in range(1, min(nc, nr - 1) + 1):
        order += [("phi", l, i) for l in range(i, nr)]
        order += [("psi", l, i) for l in range(i + 1, nr + 1)]
    return order


def dequantize_phi(q: int, b_phi: int) -> float:
    return math.pi * (q / 2 ** (b_phi - 1) + 1 / 2 ** b_phi)


def dequantize_psi(q: int, b_psi: int) -> float:
    return math.pi * (q / 2 ** (b_psi + 1) + 1 / 2 ** (b_psi + 2))


def reconstruct_v(nr: int, nc: int, phi: dict, psi: dict) -> list[list[complex]]:
    """V = prod_i [ D_i * prod_{l>i} G_{l,i}^T ] * I_{Nr x Nc}.

    ``phi``/``psi`` are keyed by (l, i) in radians, 1-based.
    """
    m = [[complex(r == c) for c in range(nr)] for r in range(nr)]
    for i in range(1, min(nc, nr - 1) + 1):
        d = [cmath.exp(1j * phi[(l, i)]) if i <= l < nr else 1 for l in range(1, nr + 1)]
        m = [[m[r][c] * d[c] for c in range(nr)] for r in range(nr)]  # m @ D_i
        for l in range(i + 1, nr + 1):
            cs, sn = math.cos(psi[(l, i)]), math.sin(psi[(l, i)])
            a, b = i - 1, l - 1
            for r in range(nr):  # m @ G_{l,i}^T touches columns a and b only
                ma, mb = m[r][a], m[r][b]
                m[r][a] = ma * cs + mb * sn
                m[r][b] = -ma * sn + mb * cs
    return [row[:nc] for row in m]


# --- frame parsing ---------------------------------------------------------

def _mac(b: bytes) -> str:
    return ":".join(f"{x:02x}" for x in b)


def strip_fcs(frame: bytes) -> bytes:
    """Drop a trailing FCS if it checks out (whyfi PCAPs keep it)."""
    if len(frame) >= 28 and zlib.crc32(frame[:-4]) == struct.unpack("<I", frame[-4:])[0]:
        return frame[:-4]
    return frame


def parse_vht_mimo_control(raw: bytes) -> VhtMimoControl:
    v = raw[0] | raw[1] << 8 | raw[2] << 16
    width = _WIDTHS[(v >> 6) & 0x3]
    grouping = _GROUPING.get((v >> 8) & 0x3)
    if grouping is None:
        raise ValueError("reserved grouping value")
    return VhtMimoControl(
        nc=(v & 0x7) + 1,
        nr=((v >> 3) & 0x7) + 1,
        bandwidth_mhz=width,
        grouping=grouping,
        codebook=(v >> 10) & 0x1,
        mu=bool((v >> 11) & 0x1),
        remaining_segments=(v >> 12) & 0x7,
        first_segment=bool((v >> 15) & 0x1),
        sounding_token=(v >> 18) & 0x3F,
    )


def parse_he_mimo_control(raw: bytes) -> tuple[VhtMimoControl, int]:
    """802.11ax HE MIMO Control (5 octets, +2 with a disallowed-subchannel
    bitmap). Returns the control and its length in octets."""
    v = int.from_bytes(raw[:5], "little")
    feedback = (v >> 10) & 0x3
    mimo = VhtMimoControl(
        nc=(v & 0x7) + 1,
        nr=((v >> 3) & 0x7) + 1,
        bandwidth_mhz=_WIDTHS[(v >> 6) & 0x3],
        grouping=16 if (v >> 8) & 0x1 else 4,
        codebook=(v >> 9) & 0x1,
        mu=feedback == 1,
        remaining_segments=(v >> 12) & 0x7,
        first_segment=bool((v >> 15) & 0x1),
        ru_start=(v >> 16) & 0x7F,
        ru_end=(v >> 23) & 0x7F,
        sounding_token=(v >> 30) & 0x3F,
        standard="he",
        cqi=feedback == 2,
    )
    return mimo, 7 if (v >> 36) & 0x1 else 5


class _Bits:
    """LSB-first bit reader, the order 802.11 packs report fields in."""

    def __init__(self, data: bytes):
        self.value = int.from_bytes(data, "little")
        self.pos = 0

    def take(self, n: int) -> int:
        out = (self.value >> self.pos) & ((1 << n) - 1)
        self.pos += n
        return out


def is_beamforming_report(frame: bytes) -> str | None:
    """'vht', 'he' or None for an FCS-free 802.11 frame."""
    if len(frame) < 26:
        return None
    fc0 = frame[0]
    if (fc0 >> 2) & 0x3 != 0 or (fc0 >> 4) not in (13, 14):
        return None
    category, action = frame[24], frame[25]
    if action != ACTION_COMPRESSED_BEAMFORMING:
        return None
    return {CATEGORY_VHT: "vht", CATEGORY_HE: "he"}.get(category)


def parse_report(frame: bytes, timestamp: float = 0.0) -> BfiReport | None:
    """Decode one frame; None if it is not a beamforming report."""
    frame = strip_fcs(frame)
    standard = is_beamforming_report(frame)
    if standard is None:
        return None
    report = BfiReport(timestamp, _mac(frame[10:16]), _mac(frame[4:10]), standard)
    body = frame[26:]
    control_len = 5 if standard == "he" else 3
    if len(body) < control_len:
        report.error = "truncated MIMO control"
        return report
    try:
        if standard == "he":
            mimo, control_len = parse_he_mimo_control(body)
        else:
            mimo = parse_vht_mimo_control(body[:3])
    except ValueError as exc:
        report.error = str(exc)
        return report
    report.mimo = mimo
    if mimo.cqi:
        report.error = "HE CQI report, no angles"
        return report
    if standard == "he" and mimo.mu:
        report.error = "HE MU report, not decoded"
        return report
    if mimo.nr < 2 or mimo.nc > mimo.nr:
        report.error = f"invalid Nr x Nc {mimo.nr}x{mimo.nc}"
        return report
    if not mimo.single_segment:
        report.error = "segmented report, not reassembled"
        return report

    b_psi, b_phi = mimo.angle_bits
    order = angle_order(mimo.nr, mimo.nc)
    bits_per_sc = sum(b_phi if k == "phi" else b_psi for k, _, _ in order)
    payload = body[control_len:]
    if standard == "he":
        # The HE subcarrier count follows from the RU span and Ng through
        # tables per bandwidth; an SU report carries nothing after the angles,
        # so the count is taken from the length instead. Reports of one link
        # are only compared when their counts match (VhtMimoControl.layout).
        # With fewer than 8 bits per subcarrier the octet padding can add one
        # phantom subcarrier; it is the same in every report of a link.
        mimo.ns = max(0, (len(payload) - mimo.nc) * 8 // bits_per_sc)
        if mimo.ns < 4:
            report.error = "truncated report (no subcarriers)"
            return report
    needed = mimo.nc + math.ceil(mimo.subcarriers * bits_per_sc / 8)
    if len(payload) < needed:
        report.error = f"truncated report ({len(payload)} of {needed} bytes)"
        return report

    report.snr_db = [22 + struct.unpack("b", payload[k:k + 1])[0] / 4 for k in range(mimo.nc)]
    reader = _Bits(payload[mimo.nc:needed])
    report.angles = [
        [reader.take(b_phi if k == "phi" else b_psi) for k, _, _ in order]
        for _ in range(mimo.subcarriers)
    ]
    return report


# --- PCAP ------------------------------------------------------------------

def iter_pcap(f: BinaryIO) -> Iterator[tuple[float, bytes]]:
    """(timestamp, 802.11 frame incl. FCS if present) from classic PCAP."""
    header = f.read(24)
    if len(header) < 24:
        raise PcapError("not a PCAP file (too short)")
    magic = header[:4]
    if magic in (b"\xd4\xc3\xb2\xa1", b"\x4d\x3c\xb2\xa1"):
        endian = "<"
    elif magic in (b"\xa1\xb2\xc3\xd4", b"\xa1\xb2\x3c\x4d"):
        endian = ">"
    elif magic == b"\x0a\x0d\x0d\x0a":
        raise PcapError("pcapng is not supported; convert with editcap -F pcap")
    else:
        raise PcapError("not a PCAP file")
    nano = magic in (b"\x4d\x3c\xb2\xa1", b"\xa1\xb2\x3c\x4d")
    linktype = struct.unpack(endian + "I", header[20:24])[0]
    if linktype not in (DLT_IEEE802_11, DLT_IEEE802_11_RADIOTAP):
        raise PcapError(f"unsupported link type {linktype}")
    while True:
        rec = f.read(16)
        if len(rec) < 16:
            return
        sec, frac, incl, _orig = struct.unpack(endian + "IIII", rec)
        data = f.read(incl)
        if len(data) < incl:
            return  # a 200 MB cap can cut the last record short
        if linktype == DLT_IEEE802_11_RADIOTAP:
            if len(data) < 4:
                continue
            data = data[struct.unpack("<H", data[2:4])[0]:]
        yield sec + frac / (1e9 if nano else 1e6), data


def summarize_pcap(f: BinaryIO, keep_reports: bool = False) -> dict:
    """Counts per link and report shape; optionally the decoded reports."""
    summary = {
        "frames": 0, "vht_reports": 0, "he_reports": 0, "decoded": 0,
        "undecoded": {}, "links": {}, "reports": [],
    }
    for ts, raw in iter_pcap(f):
        summary["frames"] += 1
        report = parse_report(raw, ts)
        if report is None:
            continue
        summary[f"{report.standard}_reports"] += 1
        link = summary["links"].setdefault(
            f"{report.beamformee}>{report.beamformer}",
            {"beamformee": report.beamformee, "beamformer": report.beamformer,
             "reports": 0, "decoded": 0, "shapes": {}, "first": ts, "last": ts})
        link["reports"] += 1
        link["last"] = ts
        if report.mimo is not None:
            m = report.mimo
            shape = m.shape
            link["shapes"][shape] = link["shapes"].get(shape, 0) + 1
        if report.decoded:
            summary["decoded"] += 1
            link["decoded"] += 1
            if keep_reports:
                summary["reports"].append(report)
        else:
            summary["undecoded"][report.error] = summary["undecoded"].get(report.error, 0) + 1
    return summary


# --- motion indicator ------------------------------------------------------
#
# How much the channel between two radios changed from one report to the
# next, from the angles alone: the mean circular distance of every phi and
# psi over all subcarriers, scaled to 0..1 (phi spans 2*pi, psi pi/2). A
# still room keeps consecutive reports close; a person moving near either
# radio or between them makes them jump. This is an estimate of *change*,
# not a detector of people: a moving device, a door or a fan move it too.

# Consecutive reports further apart than this are not compared: the change
# over a long gap says nothing about movement at a given moment.
MAX_PAIR_GAP_S = 2.0
# A link needs this many compared pairs before it gets a series.
MIN_PAIRS = 20
# The calm level is this quantile of a link's per-bin values.
CALM_QUANTILE = 0.2
MAX_POINTS = 1500


def angle_change(prev: BfiReport, cur: BfiReport) -> float | None:
    """0..1 change between two decoded reports of one shape; None if they
    cannot be compared."""
    a, b = prev.mimo, cur.mimo
    if a is None or b is None or prev.angles is None or cur.angles is None:
        return None
    if a.layout != b.layout:
        return None
    b_psi, b_phi = a.angle_bits
    kinds = [k for k, _, _ in angle_order(a.nr, a.nc)]
    phi_levels, psi_levels = 2 ** b_phi, 2 ** b_psi
    total, n = 0.0, 0
    for row_a, row_b in zip(prev.angles, cur.angles):
        for kind, qa, qb in zip(kinds, row_a, row_b):
            d = abs(qa - qb)
            if kind == "phi":
                # phi wraps: index 0 and the last index are neighbours.
                total += min(d, phi_levels - d) / (phi_levels / 2)
            else:
                total += d / (psi_levels - 1)
            n += 1
    return total / n if n else None


def _quantile(values: list[float], q: float) -> float:
    s = sorted(values)
    return s[min(len(s) - 1, int(q * (len(s) - 1)))]


def motion_by_link(f: BinaryIO, bin_s: float = 1.0) -> dict:
    """One pass over a PCAP: per link, the report counts and a per-bin
    series of the median angle change. Only the previous report per link
    is kept, so a 200 MB capture fits in memory."""
    summary = {"frames": 0, "vht_reports": 0, "he_reports": 0, "decoded": 0, "undecoded": {}, "links": []}
    links: dict[str, dict] = {}
    start = None
    for ts, raw in iter_pcap(f):
        summary["frames"] += 1
        if start is None:
            start = ts
        report = parse_report(raw, ts)
        if report is None:
            continue
        summary[f"{report.standard}_reports"] += 1
        key = f"{report.beamformee}>{report.beamformer}"
        link = links.get(key)
        if link is None:
            link = links[key] = {
                "beamformee": report.beamformee, "beamformer": report.beamformer,
                "reports": 0, "decoded": 0, "shapes": {}, "first": ts, "last": ts,
                "_prev": None, "_bins": {},
            }
        link["reports"] += 1
        link["last"] = ts
        if report.mimo is not None:
            shape = report.mimo.shape
            link["shapes"][shape] = link["shapes"].get(shape, 0) + 1
        if not report.decoded:
            summary["undecoded"][report.error] = summary["undecoded"].get(report.error, 0) + 1
            continue
        summary["decoded"] += 1
        link["decoded"] += 1
        prev = link["_prev"]
        if prev is not None and ts - prev.timestamp <= MAX_PAIR_GAP_S:
            change = angle_change(prev, report)
            if change is not None:
                link["_bins"].setdefault(int((ts - start) // bin_s), []).append(change)
        link["_prev"] = report

    for link in links.values():
        bins = link.pop("_bins")
        link.pop("_prev")
        pairs = sum(len(v) for v in bins.values())
        link["pairs"] = pairs
        link["series"] = []
        link["calm_level"] = None
        if pairs >= MIN_PAIRS:
            points = [[(k * bin_s), _quantile(v, 0.5), len(v)] for k, v in sorted(bins.items())]
            if len(points) > MAX_POINTS:  # keep the peaks when thinning
                step = math.ceil(len(points) / MAX_POINTS)
                points = [max(points[i:i + step], key=lambda p: p[1]) for i in range(0, len(points), step)]
            link["series"] = [[round(t, 3), round(v, 4), c] for t, v, c in points]
            link["calm_level"] = round(_quantile([p[1] for p in points], CALM_QUANTILE), 4)
        summary["links"].append(link)
    summary["links"].sort(key=lambda l: -l["decoded"])
    summary["start"] = start
    summary["bin_s"] = bin_s
    return summary
