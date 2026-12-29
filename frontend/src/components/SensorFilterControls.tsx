import { useEffect, useRef, useState } from "react";
import { api } from "../api/client";
import type { Sensor } from "../api/types";

/**
 * The global sensor filter: a dropdown that picks which device(s) the lists
 * and maps show data from — "All sensors" (the default, no filter), one, or
 * several. Multi-select by checkbox. Sits in the GlobalFilterBar next to the
 * time/scan range, so one choice narrows every page at once (see
 * FilterContext.selectedSensorIds and the backend's parse_sensor_ids).
 *
 * `selected` is a list of sensor UUIDs; empty means "all". The list of
 * sensors is loaded once here rather than from context — it only changes when
 * the operator mints or deletes a device on the Settings page.
 */
export function SensorFilterControls({
  selected,
  onChange,
}: {
  selected: string[];
  onChange: (ids: string[]) => void;
}) {
  const [sensors, setSensors] = useState<Sensor[]>([]);
  const [open, setOpen] = useState(false);
  const rootRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    let cancelled = false;
    api
      .sensors()
      .then((r) => {
        if (cancelled) return;
        setSensors(r.results);
        // Drop any selected id whose sensor no longer exists (deleted since
        // it was chosen), so a stale selection can't silently empty every
        // page with no way to see why.
        const live = new Set(r.results.map((s) => s.id));
        const pruned = selected.filter((id) => live.has(id));
        if (pruned.length !== selected.length) onChange(pruned);
      })
      .catch(() => {
        // A sensor-list failure shouldn't take the filter bar down; the
        // dropdown just shows nothing to pick and "All sensors" still works.
      });
    return () => {
      cancelled = true;
    };
    // Load once; selection changes don't need a reload. onChange/selected are
    // intentionally omitted.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  // Close on an outside click or Escape — a lightweight popover, no portal.
  useEffect(() => {
    if (!open) return;
    function onDocClick(e: MouseEvent) {
      if (rootRef.current && !rootRef.current.contains(e.target as Node)) setOpen(false);
    }
    function onKey(e: KeyboardEvent) {
      if (e.key === "Escape") setOpen(false);
    }
    document.addEventListener("mousedown", onDocClick);
    document.addEventListener("keydown", onKey);
    return () => {
      document.removeEventListener("mousedown", onDocClick);
      document.removeEventListener("keydown", onKey);
    };
  }, [open]);

  const selectedSet = new Set(selected);
  const selectedNames = sensors.filter((s) => selectedSet.has(s.id)).map((s) => s.name);
  const summary =
    selected.length === 0
      ? "All sensors"
      : selectedNames.length === 1
        ? selectedNames[0]
        : `${selected.length} sensors`;

  function toggle(id: string) {
    const next = selectedSet.has(id) ? selected.filter((x) => x !== id) : [...selected, id];
    onChange(next);
  }

  return (
    <div className="sensor-filter" ref={rootRef}>
      <label className="sensor-filter-label">Sensors</label>
      <button
        type="button"
        className="sensor-filter-toggle"
        aria-haspopup="listbox"
        aria-expanded={open}
        onClick={() => setOpen((v) => !v)}
        title="Filter which devices' data is shown"
      >
        {summary}
        <span aria-hidden="true" className="sensor-filter-caret">▾</span>
      </button>
      {open && (
        <div className="sensor-filter-menu" role="listbox">
          <button
            type="button"
            className={`sensor-filter-option${selected.length === 0 ? " is-active" : ""}`}
            onClick={() => onChange([])}
          >
            <span className="sensor-filter-check">{selected.length === 0 ? "●" : ""}</span>
            All sensors
          </button>
          <div className="sensor-filter-sep" />
          {sensors.length === 0 && <div className="sensor-filter-empty">No sensors yet</div>}
          {sensors.map((s) => (
            <label key={s.id} className="sensor-filter-option">
              <input
                type="checkbox"
                checked={selectedSet.has(s.id)}
                onChange={() => toggle(s.id)}
              />
              <span className="sensor-filter-name">
                {s.name}
                {s.latest_device_model ? <span className="sensor-filter-model"> · {s.latest_device_model}</span> : null}
                {!s.is_active ? <span className="sensor-filter-model"> · inactive</span> : null}
              </span>
            </label>
          ))}
          {selected.length > 0 && (
            <>
              <div className="sensor-filter-sep" />
              <button type="button" className="sensor-filter-clear" onClick={() => onChange([])}>
                Clear selection
              </button>
            </>
          )}
        </div>
      )}
    </div>
  );
}
