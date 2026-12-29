import { NavLink } from "react-router-dom";
import { api } from "../../api/client";
import { useAuth } from "../../context/AuthContext";
import { NavIcon } from "../icons";

// adminOnly links point at pages whose backend endpoints are superuser-only
// (localization calibration/benchmark, floor plans) — hidden for scoped users
// so they never hit a 403 dead-end.
const LINKS = [
  { to: "/", label: "Dashboard", end: true, icon: "dashboard" as const },
  { to: "/channel-congestion", label: "WiFi", icon: "channels" as const },
  { to: "/cellular", label: "Cellular", icon: "cellular" as const },
  { to: "/ble-devices", label: "BLE Devices", icon: "ble" as const },
  { to: "/satellites", label: "Location", icon: "location" as const },
  { to: "/heatmap", label: "Heatmap", icon: "heatmap" as const },
  { to: "/localization", label: "Localization", icon: "localization" as const, adminOnly: true },
  { to: "/floor-plans", label: "Floor Plans", icon: "floorplan" as const, adminOnly: true },
  { to: "/lan-devices", label: "LAN", icon: "lan" as const },
  { to: "/download", label: "Download", icon: "download" as const },
  { to: "/remote", label: "Remote", icon: "remote" as const },
  { to: "/scans", label: "Manage Scans", icon: "scans" as const },
  { to: "/monitor-missions", label: "USB Monitoring", icon: "scans" as const },
  { to: "/crash-reports", label: "Crashes & logs", icon: "crash" as const },
  { to: "/settings", label: "Settings", icon: "settings" as const },
];

export function NavBar({ onLogout }: { onLogout: () => void }) {
  const { isSuperuser } = useAuth();

  async function handleLogout() {
    await api.logout().catch(() => undefined);
    onLogout();
  }

  const links = LINKS.filter((link) => isSuperuser || !link.adminOnly);

  return (
    <nav className="nav-bar">
      <span className="brand">whyfi</span>
      <div className="nav-links">
        {links.map((link) => (
          <NavLink key={link.to} to={link.to} end={link.end} className={({ isActive }) => (isActive ? "active" : "")}>
            <NavIcon name={link.icon} />
            <span>{link.label}</span>
          </NavLink>
        ))}
        <button onClick={handleLogout}>Log out</button>
      </div>
    </nav>
  );
}
