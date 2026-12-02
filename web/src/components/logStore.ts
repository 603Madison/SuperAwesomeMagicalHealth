import { create } from "zustand";

/*
 * Whether the + sheet is open, and a count of what's been logged from it (components/LogSheet.tsx).
 * On their own, so the tabs and pages that only open the sheet or follow what's logged don't bring
 * the sheet and every log's dialog with them: the sheet loads the first time it's opened (LogHost.tsx).
 */

export const useLogStore = create<{ open: boolean; changed: number; used: boolean }>(() => ({ open: false, changed: 0, used: false }));

/** Opens the + sheet. */
export const openLog = () => useLogStore.setState({ open: true, used: true });

/** Something was logged: pages that follow [useLogged] load again. */
export const loggedSomething = () => useLogStore.setState((s) => ({ changed: s.changed + 1 }));

/** A number that moves on each time something's logged from the sheet: put it in a page's load. */
export const useLogged = (): number => useLogStore((s) => s.changed);
