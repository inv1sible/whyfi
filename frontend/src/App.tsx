import { useEffect, useState } from "react";
import { Route, Routes } from "react-router-dom";
import { api } from "./api/client";
import { Layout } from "./components/layout/Layout";
import { AuthProvider } from "./context/AuthContext";
import { FilterProvider } from "./context/FilterContext";
import { BLEDeviceDetailPage } from "./pages/BLEDeviceDetailPage";
import { BLEDevicesPage } from "./pages/BLEDevicesPage";
import { CellTowerDetailPage } from "./pages/CellTowerDetailPage";
import { CellularPage } from "./pages/CellularPage";
import { ChannelCongestionPage } from "./pages/ChannelCongestionPage";
import { CrashReportsPage } from "./pages/CrashReportsPage";
import { DashboardPage } from "./pages/DashboardPage";
import { DownloadPage } from "./pages/DownloadPage";
import { FloorPlanPage } from "./pages/FloorPlanPage";
import { HeatmapPage } from "./pages/HeatmapPage";
import { LANDeviceDetailPage } from "./pages/LANDeviceDetailPage";
import { LANDevicesPage } from "./pages/LANDevicesPage";
import { LocalizationPage } from "./pages/LocalizationPage";
import { LoginPage } from "./pages/LoginPage";
import { ManageScansPage } from "./pages/ManageScansPage";
import { MonitorMissionsPage } from "./pages/MonitorMissionsPage";
import { MonitorMissionBfiPage } from "./pages/MonitorMissionBfiPage";
import { NetworkDetailPage } from "./pages/NetworkDetailPage";
import { RemoteScanPage } from "./pages/RemoteScanPage";
import { SatelliteViewPage } from "./pages/SatelliteViewPage";
import { SettingsPage } from "./pages/SettingsPage";
import { SSIDGroupPage } from "./pages/SSIDGroupPage";

type AuthState = "checking" | "authenticated" | "anonymous";

export function App() {
  const [authState, setAuthState] = useState<AuthState>("checking");
  const [auth, setAuth] = useState({ username: "", isSuperuser: false });

  useEffect(() => {
    api
      .session()
      .then((s) => {
        setAuth({ username: s.username ?? "", isSuperuser: Boolean(s.is_superuser) });
        setAuthState(s.authenticated ? "authenticated" : "anonymous");
      })
      .catch(() => setAuthState("anonymous"));
  }, []);

  if (authState === "checking") {
    return <div className="app-loading">Loading…</div>;
  }

  if (authState === "anonymous") {
    return (
      <LoginPage
        onLoggedIn={(info) => {
          setAuth({ username: info?.username ?? "", isSuperuser: Boolean(info?.isSuperuser) });
          setAuthState("authenticated");
        }}
      />
    );
  }

  return (
    <AuthProvider value={auth}>
    <FilterProvider>
      <Layout onLogout={() => setAuthState("anonymous")}>
        <Routes>
          <Route path="/" element={<DashboardPage />} />
          <Route path="/networks/:bssid" element={<NetworkDetailPage />} />
          <Route path="/networks/ssid/:ssid" element={<SSIDGroupPage />} />
          <Route path="/channel-congestion" element={<ChannelCongestionPage />} />
          <Route path="/cellular" element={<CellularPage />} />
          <Route path="/cellular/:towerKey" element={<CellTowerDetailPage />} />
          <Route path="/ble-devices" element={<BLEDevicesPage />} />
          <Route path="/ble-devices/:identifier" element={<BLEDeviceDetailPage />} />
          <Route path="/satellites" element={<SatelliteViewPage />} />
          <Route path="/heatmap" element={<HeatmapPage />} />
          <Route path="/localization" element={<LocalizationPage />} />
          <Route path="/floor-plans" element={<FloorPlanPage />} />
          <Route path="/lan-devices" element={<LANDevicesPage />} />
          <Route path="/lan-devices/:ip" element={<LANDeviceDetailPage />} />
          <Route path="/download" element={<DownloadPage />} />
          <Route path="/remote" element={<RemoteScanPage />} />
          <Route path="/scans" element={<ManageScansPage />} />
          <Route path="/monitor-missions" element={<MonitorMissionsPage />} />
          <Route path="/monitor-missions/:id/bfi" element={<MonitorMissionBfiPage />} />
          <Route path="/crash-reports" element={<CrashReportsPage />} />
          <Route path="/settings" element={<SettingsPage />} />
        </Routes>
      </Layout>
    </FilterProvider>
    </AuthProvider>
  );
}
