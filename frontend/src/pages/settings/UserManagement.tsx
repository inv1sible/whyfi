import { useState, type FormEvent } from "react";
import { ApiError, api } from "../../api/client";
import type { Sensor, UserAccount } from "../../api/types";

function describeError(err: unknown): string {
  if (err instanceof ApiError && err.body && typeof err.body === "object" && "detail" in err.body) {
    return String((err.body as { detail: unknown }).detail);
  }
  if (err instanceof ApiError && err.body && typeof err.body === "object") {
    // DRF field errors, e.g. {"username": ["A user with that name already exists."]}
    const first = Object.values(err.body as Record<string, unknown>)[0];
    if (Array.isArray(first) && first.length) return String(first[0]);
  }
  return err instanceof Error ? err.message : "Unknown error";
}

/** Admin-only: which non-admin logins may see one sensor's data. The whole
 * ticked set is sent on every change (the backend does a set(), see
 * SensorViewSet.owners), so this stays in step with the server. */
export function SensorOwnersControl({
  sensor,
  users,
  onChanged,
}: {
  sensor: Sensor;
  users: UserAccount[];
  onChanged: () => void;
}) {
  const [open, setOpen] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const assigned = new Set(sensor.users.map((u) => u.id));

  async function toggle(userId: number, checked: boolean) {
    const next = new Set(assigned);
    if (checked) next.add(userId);
    else next.delete(userId);
    setBusy(true);
    setError(null);
    try {
      await api.setSensorOwners(sensor.id, [...next]);
      onChanged();
    } catch (err) {
      setError(describeError(err));
    } finally {
      setBusy(false);
    }
  }

  return (
    <div className="sensor-owners">
      <button type="button" onClick={() => setOpen((v) => !v)}>
        Access{assigned.size > 0 ? ` (${assigned.size})` : ""}
      </button>
      {open && (
        <div className="sensor-owners-panel">
          {users.length === 0 ? (
            <p className="page-hint">No non-admin logins yet — create one below.</p>
          ) : (
            users.map((u) => (
              <label key={u.id} className="sensor-owners-row">
                <input
                  type="checkbox"
                  checked={assigned.has(u.id)}
                  disabled={busy || !u.is_active}
                  onChange={(e) => toggle(u.id, e.target.checked)}
                />
                <span>
                  {u.username}
                  {!u.is_active && <span className="page-hint"> (disabled)</span>}
                </span>
              </label>
            ))
          )}
          {error && <p className="error-text">{error}</p>}
          <p className="page-hint">Admins see every sensor and are not listed here.</p>
        </div>
      )}
    </div>
  );
}

/** Admin-only: create and manage the non-admin logins used for per-user
 * sensor scoping. */
export function UserManagementSection({
  users,
  loading,
  onChanged,
}: {
  users: UserAccount[];
  loading: boolean;
  onChanged: () => void;
}) {
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  const [creating, setCreating] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [busyId, setBusyId] = useState<number | null>(null);
  const [justCreated, setJustCreated] = useState<string | null>(null);

  async function handleCreate(event: FormEvent) {
    event.preventDefault();
    const name = username.trim();
    if (!name || password.length < 8) return;
    setCreating(true);
    setError(null);
    try {
      await api.createUser(name, password);
      setJustCreated(name);
      setUsername("");
      setPassword("");
      onChanged();
    } catch (err) {
      setError(`Could not create login — ${describeError(err)}`);
    } finally {
      setCreating(false);
    }
  }

  async function handleResetPassword(user: UserAccount) {
    const next = window.prompt(`New password for "${user.username}" (at least 8 characters):`);
    if (next === null) return;
    if (next.length < 8) {
      setError("Password must be at least 8 characters.");
      return;
    }
    setBusyId(user.id);
    setError(null);
    try {
      await api.setUserPassword(user.id, next);
      onChanged();
    } catch (err) {
      setError(`Could not reset password — ${describeError(err)}`);
    } finally {
      setBusyId(null);
    }
  }

  async function handleToggleActive(user: UserAccount) {
    setBusyId(user.id);
    setError(null);
    try {
      await api.setUserActive(user.id, !user.is_active);
      onChanged();
    } catch (err) {
      setError(`Could not update "${user.username}" — ${describeError(err)}`);
    } finally {
      setBusyId(null);
    }
  }

  async function handleDelete(user: UserAccount) {
    if (
      !window.confirm(
        `Delete the login "${user.username}"? They lose access immediately. Scan data is unaffected; ` +
          "their sensor assignments are removed.",
      )
    ) {
      return;
    }
    setBusyId(user.id);
    setError(null);
    try {
      await api.deleteUser(user.id);
      onChanged();
    } catch (err) {
      setError(`Could not delete "${user.username}" — ${describeError(err)}`);
    } finally {
      setBusyId(null);
    }
  }

  return (
    <section className="user-management">
      <h2>Logins</h2>
      <p className="page-hint">
        Give a colleague their own login so they see only the sensors you assign to them (use the{" "}
        <strong>Access</strong> button on a sensor above). These are view accounts — they can see and self-manage
        their own sensors, but not the whole system. You (an admin) always see every sensor.
      </p>

      <form onSubmit={handleCreate} className="field user-create-form">
        <span>New login</span>
        <input
          value={username}
          onChange={(e) => setUsername(e.target.value)}
          placeholder="username"
          autoComplete="off"
        />
        <input
          type="password"
          value={password}
          onChange={(e) => setPassword(e.target.value)}
          placeholder="password (min 8 chars)"
          autoComplete="new-password"
        />
        <button type="submit" disabled={creating || !username.trim() || password.length < 8}>
          {creating ? "Creating…" : "Create login"}
        </button>
      </form>

      {justCreated && (
        <p className="page-hint">
          Created <strong>{justCreated}</strong>. Hand them the username and password, then assign their sensor(s)
          with the Access button above.
        </p>
      )}

      {error && <p className="error-text">{error}</p>}
      {loading && <p>Loading…</p>}

      {!loading && users.length === 0 && (
        <p className="empty-state">No non-admin logins yet.</p>
      )}

      {users.length > 0 && (
        <table className="data-table">
          <thead>
            <tr>
              <th>Username</th>
              <th>Sensors</th>
              <th>Status</th>
              <th></th>
            </tr>
          </thead>
          <tbody>
            {users.map((user) => (
              <tr key={user.id}>
                <td>{user.username}</td>
                <td>{user.sensor_ids.length}</td>
                <td>
                  <span className={`badge ${user.is_active ? "badge-ok" : "badge-neutral"}`}>
                    {user.is_active ? "Active" : "Disabled"}
                  </span>
                </td>
                <td>
                  <div className="sensor-actions">
                    <button onClick={() => handleResetPassword(user)} disabled={busyId === user.id}>
                      Reset password
                    </button>
                    <button onClick={() => handleToggleActive(user)} disabled={busyId === user.id}>
                      {user.is_active ? "Disable" : "Enable"}
                    </button>
                    <button onClick={() => handleDelete(user)} disabled={busyId === user.id} className="danger-button">
                      Delete
                    </button>
                  </div>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </section>
  );
}
