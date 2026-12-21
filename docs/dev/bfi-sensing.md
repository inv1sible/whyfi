# Beamforming feedback (BFI) from monitor missions

Status: the phone counts reports live; the backend decodes VHT and HE SU
reports from an uploaded mission PCAP and shows a per-link change series on
the WebUI (USB monitoring → Beamforming). No trained model.

## What BFI is

During 802.11ac/ax channel sounding the beamformee (usually a client)
answers its beamformer (usually the AP) with a *compressed beamforming
report*: an Action / Action No Ack frame carrying quantized Givens angles
(phi, psi) per subcarrier group. These frames are not encrypted, so a
passive monitor capture contains them. The angles are a compressed form of
the beamforming matrix V and follow the channel, which makes their change
over time a sensing signal (Wi-BFI, BeeFI, BFMSense). Unlike CSI this needs
no firmware patch on the measured devices.

## What is implemented

- `android/.../cpp/whyfiusb.cpp`: counts VHT (category 21) and HE
  (category 30) compressed beamforming reports and distinct
  beamformee>beamformer links (`BFI_VHT_FRAMES`, `BFI_HE_FRAMES`,
  `BFI_LINKS`). The mission PDF shows a "beamforming reports" tile when the
  latest capture saw any. Nothing new leaves the phone; the frames were
  already in the optional PCAP.
- `backend/scans/bfi.py`: pure-Python decoder (no numpy). Full VHT decode:
  MIMO control, per-stream SNR, every angle per subcarrier, reconstruction
  of V. HE single-user reports are decoded the same way, with the
  subcarrier count taken from the report length (the RU tables are not
  implemented); on real captures every HE link came out at Ns122 for
  40 MHz Ng4, the standard's count. HE MU/CQI and segmented reports are
  counted, not decoded.
- Motion indicator (`bfi.motion_by_link`): per link, the mean circular
  distance of all angles between consecutive reports (0..1), median per
  1 s bin; pairs more than 2 s apart are not compared; a link needs 20
  pairs for a series. The calm level is the 20th percentile of the bins;
  the WebUI marks bins above 3x calm. It measures channel change, not
  people: a moved device, a door or a fan raise it as well.
- `GET /api/v1/monitor-missions/<id>/bfi/` (`scans/monitor_bfi.py`,
  session login only): computes in a background thread on first request
  (202 "computing"), then serves `monitor-missions/<id>/bfi.json`, keyed by
  PCAP name, size and analysis version. WebUI page
  `/monitor-missions/<id>/bfi`, linked from the PCAP column.
- `manage.py extract_bfi --mission <uuid> [--beamformee MAC] [--csv out.csv]`:
  summary per link and an optional CSV, one row per report, as input for
  feature extraction or a model.
- `backend/scans/test_bfi.py`: round trips for SU/MU, both codebooks,
  20/40/80 MHz, segmentation, truncation, radiotap and FCS handling.

Verified against the Wi-BFI project's sample traces
(`11ac_SU_3x1_40`, `11ac_MU_3x1_80`): every report decodes, and the angle
indices are bit-identical to Wi-BFI's published reference arrays for the
same station.

## Limits

- The RTL8812AU demodulates VHT, not HE PPDUs. HE reports still show up
  when the client sends the report frame in a non-HE PPDU, which real
  captures showed is common (108 HE, 0 VHT on 2026-11-11); reports sent as
  HE PPDUs are missed.
- Reports only exist while the AP sounds, i.e. while there is downlink
  traffic to beamform. An idle network produces none.
- Channel hopping misses most reports. For BFI the capture should stay on
  the AP's primary channel, and the adapter must actually be tuned to the
  BSS width (whyfiusb.cpp does not set a width explicitly yet; verify on
  hardware).
- A capture truncated at the 200 MB PCAP cap loses later reports.

## Authorized use

BFI reveals movement near the measured devices, and published work has
used it to detect room occupancy through walls and to infer keystrokes.
Treat BFI analysis as part of an authorized assessment only, on networks
in scope (see `DISCLAIMER.md`). Any inferred motion or presence is an
estimate derived from measurements and must be labelled as such.

## Next steps

1. Fixed-channel mission next to an AP with a client receiving traffic,
   with a still part and a part with someone walking; check the series
   separates them, then tune bin size and the 3x calm factor.
2. Optional "fixed channel for BFI" preset in the Monitor channel panel.
3. Derived feature series per link (e.g. angle variance over a window) in a
   separate worker, then a small local model. Keep raw angles and model
   output apart, as with every other derived estimate in whyfi.
