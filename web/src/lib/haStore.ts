import { create } from "zustand";
import { api, setRoleHandler } from "./api";
import { roleChanged } from "./ha";
import type { HaInfo } from "./types";

/*
 * Which server this page is on (GET /api/ha, no sign-in needed): loaded at start, and again when an
 * answer says another role than the one known (a failover, a promote, an unpair) or a change was
 * refused as on a standby. The standby banner (components/Standby.tsx) reads it.
 */

export const useHa = create<{ info: HaInfo | null }>(() => ({ info: null }));

const AGAIN_MS = 5000;
let loading: Promise<void> | null = null;
let lastAt = 0;

/** Asks /api/ha (again). An older server without it: as if on its own. */
export function loadHa(): Promise<void> {
  if (loading) return loading;
  lastAt = Date.now();
  loading = api.ha()
    .then((info) => useHa.setState({ info }))
    .catch(() => { /* an older server, or not reachable: nothing to show */ })
    .finally(() => { loading = null; });
  return loading;
}

setRoleHandler((role, refused) => {
  const known = useHa.getState().info?.role;
  if (!refused && !roleChanged(known, role)) return;
  // At most every few seconds, whatever a page full of requests says meanwhile.
  if (Date.now() - lastAt < AGAIN_MS) return;
  void loadHa();
});
