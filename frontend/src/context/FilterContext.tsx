import { createContext, useContext, useEffect, useState } from "react";
import type { ReactNode } from "react";
import { decodeArea, encodeArea, type FocusArea } from "../focusArea";
import { useTimeScanFilter } from "../hooks/useTimeScanFilter";

export type MapDisplayMode = "accumulate" | "solo";

interface FilterContextValue extends ReturnType<typeof useTimeScanFilter> {
  searchQuery: string;
  setSearchQuery: (query: string) => void;
  compactTables: boolean;
  setCompactTables: (value: boolean) => void;
  // "accumulate" (default) blends every geotagged reading up to the slider
  // position into one coverage shape. "solo" instead scrubs through
  // individual scans one at a time (see scanIndexPercent below), showing
  // just that scan's reading as an RSSI-derived estimated-range blob.
  mapDisplayMode: MapDisplayMode;
  setMapDisplayMode: (value: MapDisplayMode) => void;
  // Slider position as a 0-100 percent rather than a raw index — each page
  // has its own number of distinct scans within the current filter window,
  // so a shared percent (mapped to `Math.round(percent/100 * (count-1))`
  // locally by whichever page is mounted) is what actually generalizes
  // across pages, the same way timePercent works in useTimeScanFilter.
  scanIndexPercent: number;
  setScanIndexPercent: (value: number) => void;
  // The map's focus circle, or null for "the whole survey". Lives here rather
  // than on the Heatmap page so the same circle narrows the WiFi/Cellular/BLE/
  // LAN lists too, and so a per-device report can inherit it later.
  //
  // Selects devices by *estimated position*, not by which readings fall
  // inside — see FocusArea and the backend's within_area().
  area: FocusArea | null;
  setArea: (area: FocusArea | null) => void;
  // The globally-selected sensors to show data from. Empty = "all sensors"
  // (no server-side filter). Lives here, like `area`, so one choice narrows
  // every list and map at once (scans, dashboard, heatmap, per-radio lists).
  // The device UUIDs are sent as repeated ?sensor= params — see sensorQuery.
  selectedSensorIds: string[];
  setSelectedSensorIds: (ids: string[]) => void;
}

const FilterContext = createContext<FilterContextValue | null>(null);
const AREA_STORAGE_KEY = "whyfi.focusArea";
const SENSOR_STORAGE_KEY = "whyfi.sensorFilter";

// One shared time/scan-range + search-query state for the whole app,
// rendered once (see GlobalFilterBar) instead of once per page — see
// MEMORY.md for why this replaced N separate useTimeScanFilter/
// useTableSearch instances.
export function FilterProvider({ children }: { children: ReactNode }) {
  const timeScan = useTimeScanFilter(5);
  const [searchQuery, setSearchQuery] = useState("");
  const [compactTables, setCompactTables] = useState(false);
  const [mapDisplayMode, setMapDisplayMode] = useState<MapDisplayMode>("accumulate");
  const [scanIndexPercent, setScanIndexPercent] = useState(100);
  // ?area= in a pasted link wins; otherwise the last area this browser used.
  // Written back to both on every change, so a reload keeps it and the URL
  // of a report page carries its area (user, 2026-11-11).
  const [area, setAreaState] = useState<FocusArea | null>(() => {
    const fromUrl = decodeArea(new URLSearchParams(window.location.search).get("area"));
    if (fromUrl) return fromUrl;
    try {
      return decodeArea(window.localStorage.getItem(AREA_STORAGE_KEY));
    } catch {
      return null;
    }
  });
  // Sensor selection survives reloads (localStorage), like the focus area.
  // Not mirrored to the URL: a sensor id is instance-local and meaningless in
  // a link shared with someone on another backend, unlike an area.
  const [selectedSensorIds, setSelectedSensorIdsState] = useState<string[]>(() => {
    try {
      const raw = window.localStorage.getItem(SENSOR_STORAGE_KEY);
      const parsed = raw ? JSON.parse(raw) : [];
      return Array.isArray(parsed) ? parsed.filter((v): v is string => typeof v === "string") : [];
    } catch {
      return [];
    }
  });
  const setSelectedSensorIds = (ids: string[]) => {
    setSelectedSensorIdsState(ids);
    try {
      if (ids.length > 0) window.localStorage.setItem(SENSOR_STORAGE_KEY, JSON.stringify(ids));
      else window.localStorage.removeItem(SENSOR_STORAGE_KEY);
    } catch {
      // Private mode or blocked storage: the filter still works this session.
    }
  };

  const setArea = (next: FocusArea | null) => {
    setAreaState(next);
    try {
      if (next) window.localStorage.setItem(AREA_STORAGE_KEY, encodeArea(next));
      else window.localStorage.removeItem(AREA_STORAGE_KEY);
    } catch {
      // Private mode or blocked storage: the area still works for this page.
    }
    const url = new URL(window.location.href);
    if (next) url.searchParams.set("area", encodeArea(next));
    else url.searchParams.delete("area");
    window.history.replaceState(window.history.state, "", url);
  };

  // A body-level class (rather than something scoped to GlobalFilterBar's
  // own subtree) so it reaches every <table> on the page regardless of
  // where in the component tree it's rendered — see .compact-tables in
  // index.css.
  useEffect(() => {
    document.body.classList.toggle("compact-tables", compactTables);
  }, [compactTables]);

  return (
    <FilterContext.Provider
      value={{
        ...timeScan,
        searchQuery,
        setSearchQuery,
        compactTables,
        setCompactTables,
        mapDisplayMode,
        setMapDisplayMode,
        scanIndexPercent,
        setScanIndexPercent,
        area,
        setArea,
        selectedSensorIds,
        setSelectedSensorIds,
      }}
    >
      {children}
    </FilterContext.Provider>
  );
}

export function useFilter(): FilterContextValue {
  const ctx = useContext(FilterContext);
  if (!ctx) throw new Error("useFilter must be used within a FilterProvider");
  return ctx;
}
