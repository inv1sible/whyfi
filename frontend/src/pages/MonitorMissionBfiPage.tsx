import { useEffect, useState } from "react";
import { Link, useParams } from "react-router-dom";
import { api } from "../api/client";
import { usePolling } from "../hooks/usePolling";
import type { BfiLink, MonitorMissionBfi } from "../api/types";

/** Bins above this multiple of a link's calm level are marked as change. */
const CHANGE_FACTOR = 3;

function clock(start: number | null | undefined, t: number): string {
  // whyfi PCAPs carry wall-clock seconds; anything else is shown as offset.
  if (start && start > 1e9) return new Date((start + t) * 1000).toLocaleTimeString();
  return `${Math.round(t)} s`;
}

function duration(seconds: number): string {
  if (seconds < 90) return `${Math.round(seconds)} s`;
  if (seconds < 5400) return `${Math.round(seconds / 60)} min`;
  return `${(seconds / 3600).toFixed(1)} h`;
}

function MotionChart({ link, start, binS }: { link: BfiLink; start: number | null | undefined; binS: number }) {
  const width = 720;
  const height = 180;
  const pad = { left: 40, right: 12, top: 10, bottom: 26 };
  const series = link.series;
  const t0 = series[0][0];
  const t1 = Math.max(series[series.length - 1][0] + binS, t0 + binS);
  const calm = link.calm_level ?? 0;
  const threshold = calm * CHANGE_FACTOR;
  const yMax = Math.max(...series.map((p) => p[1]), threshold * 1.2, 0.02);
  const x = (t: number) => pad.left + ((t - t0) / (t1 - t0)) * (width - pad.left - pad.right);
  const y = (v: number) => height - pad.bottom - (v / yMax) * (height - pad.top - pad.bottom);
  const path = series.map((p, i) => `${i === 0 ? "M" : "L"}${x(p[0]).toFixed(1)},${y(p[1]).toFixed(1)}`).join(" ");
  const ticks = [0, 0.25, 0.5, 0.75, 1].map((f) => t0 + f * (t1 - t0));
  return (
    <svg viewBox={`0 0 ${width} ${height}`} className="chart" role="img"
      aria-label={`Angle change over time for ${link.beamformee}`}>
      {series.filter((p) => calm > 0 && p[1] > threshold).map((p) => (
        <rect key={p[0]} x={x(p[0])} y={pad.top} width={Math.max(1, x(p[0] + binS) - x(p[0]))}
          height={height - pad.top - pad.bottom} fill="var(--warning)" opacity={0.18} />
      ))}
      <line x1={pad.left} x2={width - pad.right} y1={y(0)} y2={y(0)} stroke="var(--border)" />
      {calm > 0 && (
        <>
          <line x1={pad.left} x2={width - pad.right} y1={y(calm)} y2={y(calm)} stroke="var(--ok)" strokeDasharray="4 4" />
          <line x1={pad.left} x2={width - pad.right} y1={y(threshold)} y2={y(threshold)} stroke="var(--warning)"
            strokeDasharray="2 4" />
        </>
      )}
      <path d={path} fill="none" stroke="var(--accent)" strokeWidth={1.5} />
      <text x={pad.left - 6} y={y(0)} textAnchor="end" dominantBaseline="middle" fontSize="10" fill="var(--text-dim)">0</text>
      <text x={pad.left - 6} y={y(yMax)} textAnchor="end" dominantBaseline="hanging" fontSize="10" fill="var(--text-dim)">
        {yMax.toFixed(2)}
      </text>
      {ticks.map((t, i) => (
        <text key={i} x={x(t)} y={height - 8} fontSize="10" fill="var(--text-dim)"
          textAnchor={i === 0 ? "start" : i === ticks.length - 1 ? "end" : "middle"}>
          {clock(start, t)}
        </text>
      ))}
    </svg>
  );
}

function LinkCard({ link, start, binS }: { link: BfiLink; start: number | null | undefined; binS: number }) {
  const shapes = Object.entries(link.shapes).sort((a, b) => b[1] - a[1]).map(([s, n]) => `${s} (${n})`).join(", ");
  const span = link.last - link.first;
  const above = link.calm_level ? link.series.filter((p) => p[1] > link.calm_level! * CHANGE_FACTOR).length : 0;
  return (
    <div className="download-card" style={{ marginBottom: "1rem" }}>
      <h3 style={{ margin: "0 0 0.25rem" }}>
        <span className="mono">{link.beamformee}</span> → <span className="mono">{link.beamformer}</span>
      </h3>
      <div className="identifier-subtext">
        {link.reports.toLocaleString()} reports · {link.decoded.toLocaleString()} decoded · {link.pairs.toLocaleString()}{" "}
        compared over {duration(span)} · {shapes || "shape unknown"}
      </div>
      {link.series.length > 0 ? (
        <>
          <MotionChart link={link} start={start} binS={binS} />
          <div className="identifier-subtext">
            Calm level {link.calm_level?.toFixed(3)} (green) · marked above {CHANGE_FACTOR}× calm (orange):{" "}
            {above.toLocaleString()} of {link.series.length.toLocaleString()} bins
          </div>
        </>
      ) : (
        <p className="identifier-subtext">
          Too few consecutive reports for a series (needs 20 pairs, each within 2 s). Capture on this AP's channel only
          while the client receives traffic.
        </p>
      )}
    </div>
  );
}

export function MonitorMissionBfiPage() {
  const { id = "" } = useParams();
  // Poll only while the server is still decoding; a finished result is fixed.
  const [settled, setSettled] = useState(false);
  const { data, error, loading } = usePolling<MonitorMissionBfi>(() => api.monitorMissionBfi(id), 3000, [id],
    { paused: settled });
  useEffect(() => setSettled(!!data && data.status !== "computing"), [data]);
  const links = data?.links ?? [];
  const withSeries = links.filter((l) => l.series.length > 0);
  const sparse = links.filter((l) => l.series.length === 0);

  return (
    <section>
      <p><Link to="/monitor-missions">← USB monitoring</Link></p>
      <h1>Beamforming feedback</h1>
      {data && (
        <p className="identifier-subtext">
          {data.sensor} · uploaded {new Date(data.uploaded_at).toLocaleString()} · <span className="mono">{id.slice(0, 8)}</span>
        </p>
      )}
      <p className="page-hint">
        Each line is how much the channel between a client (beamformee) and its access point changed from one
        compressed beamforming report to the next, from 0 (identical) to 1, as the median per {data?.bin_s ?? 1} s. A
        still room stays near the calm level; a person moving near either radio, a moved device, a door or a fan push
        it up. This is an estimate of change, not a detection of people. Use it only on networks in the scope of an
        authorized assessment.
      </p>

      {loading && !data && <p>Loading…</p>}
      {error && <p className="error-text">Could not load the analysis: {error.message}</p>}
      {data?.status === "computing" && <p>Decoding the capture on the server… this page updates by itself.</p>}
      {data?.status === "no_pcap" && <p className="empty-state">This mission was uploaded without a PCAP.</p>}
      {data?.status === "failed" && <p className="error-text">The capture could not be read: {data.reason}</p>}

      {data?.status === "done" && (
        <>
          <p>
            {(data.frames ?? 0).toLocaleString()} frames · {(data.vht_reports ?? 0).toLocaleString()} VHT and{" "}
            {(data.he_reports ?? 0).toLocaleString()} HE reports · {(data.decoded ?? 0).toLocaleString()} decoded ·{" "}
            {links.length.toLocaleString()} links
          </p>
          {Object.keys(data.undecoded ?? {}).length > 0 && (
            <p className="identifier-subtext">
              Not decoded: {Object.entries(data.undecoded!).map(([why, n]) => `${why} (${n})`).join(", ")}
            </p>
          )}
          {links.length === 0 && (
            <p className="empty-state">
              No beamforming reports in this capture. Stay on the access point's channel while a client receives traffic.
            </p>
          )}
          {withSeries.map((l) => (
            <LinkCard key={`${l.beamformee}>${l.beamformer}`} link={l} start={data.start} binS={data.bin_s ?? 1} />
          ))}
          {sparse.length > 0 && (
            <>
              <h2>Links without a series</h2>
              <table className="data-table">
                <thead>
                  <tr><th>Beamformee</th><th>Beamformer</th><th>Reports</th><th>Decoded</th><th>Shape</th></tr>
                </thead>
                <tbody>
                  {sparse.map((l) => (
                    <tr key={`${l.beamformee}>${l.beamformer}`}>
                      <td className="mono">{l.beamformee}</td>
                      <td className="mono">{l.beamformer}</td>
                      <td>{l.reports.toLocaleString()}</td>
                      <td>{l.decoded.toLocaleString()}</td>
                      <td>{Object.keys(l.shapes).join(", ") || "—"}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </>
          )}
        </>
      )}
    </section>
  );
}
