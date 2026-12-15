# Beamforming feedback (BFI) from monitor missions

Status: first increment. The phone counts reports; the backend decodes them
from an uploaded mission PCAP. No sensing model, no WebUI view yet.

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
  of V. HE reports are counted only; segmented reports are counted, not
  reassembled.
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

- The RTL8812AU demodulates VHT, not HE PPDUs. Reports from 802.11ax
  clients to 802.11ax APs are normally sent as HE PPDUs and are missed.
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

1. Hardware check: one fixed-channel mission next to an 802.11ac AP with an
   active client; confirm `BFI_VHT_FRAMES` grows and `extract_bfi` decodes.
2. Optional "fixed channel for BFI" preset in the Monitor channel panel.
3. Derived feature series per link (e.g. angle variance over a window) in a
   separate worker, then a small local model. Keep raw angles and model
   output apart, as with every other derived estimate in whyfi.
