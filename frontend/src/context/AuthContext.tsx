import { createContext, useContext, type ReactNode } from "react";

/** Who is logged in, for gating admin-only UI. The backend is the real
 * boundary (per-user scoping + IsSuperUser on config/management endpoints);
 * this only decides what to *show*, so a tampered flag reveals nothing a 403
 * wouldn't already stop server-side. */
export interface AuthInfo {
  username: string;
  isSuperuser: boolean;
}

const AuthContext = createContext<AuthInfo>({ username: "", isSuperuser: false });

export function AuthProvider({ value, children }: { value: AuthInfo; children: ReactNode }) {
  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}

export function useAuth(): AuthInfo {
  return useContext(AuthContext);
}
