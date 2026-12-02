import { Component, lazy, Suspense, type ComponentType, type ErrorInfo, type LazyExoticComponent, type ReactNode } from "react";
import { useLocation } from "react-router-dom";
import { Button, Spinner, toast } from "./ui";

/*
 * Pages load the first time they're opened, each its own chunk (App.tsx), so the first load is
 * Today and what's around it. While one loads, a quiet spinner (shown only if it takes a moment). If
 * it can't load because the server was updated since this tab opened (the old chunk is gone), the
 * page reloads once to pick up the new files; otherwise (no connection, the server away) a plain
 * "try again".
 */

const RELOADED = "samh.chunkReload";

/** Reloads the page for a newer build: only when the server answers, and at most once a minute (so nothing loops). */
async function reloadForNewBuild(): Promise<boolean> {
  try {
    if (!navigator.onLine) return false;
    if (Date.now() - Number(sessionStorage.getItem(RELOADED) ?? 0) < 60_000) return false;
    const page = await fetch("/", { cache: "no-store", credentials: "same-origin" });
    if (!page.ok) return false;
    sessionStorage.setItem(RELOADED, String(Date.now()));
  } catch {
    return false;
  }
  window.location.reload();
  return true;
}

/** A page from its module, loaded when it's first shown: `lazyPage(() => import("./pages/Food"), "Food")`. */
export function lazyPage<M extends Record<K, ComponentType<any>>, K extends keyof M>(load: () => Promise<M>, name: K): LazyExoticComponent<M[K]> {
  return lazy(() =>
    load().then(
      (m) => ({ default: m[name] }),
      async (e: unknown) => {
        // A newer build replaced this one: it's a fresh load away (nothing settles while it reloads).
        if (await reloadForNewBuild()) return new Promise<never>(() => {});
        throw e;
      },
    ),
  );
}

/** Where a lazy page goes: a spinner while it loads ([full]: the whole screen, as the splash), a plain message if it can't. */
export function PageLoad({ full = false, children }: { full?: boolean; children: ReactNode }) {
  const waiting = full ? <div className="splash"><Spinner size={32} /></div> : <div className="page-loading" role="status"><Spinner size={28} /></div>;
  // Going elsewhere tries again: one page that didn't load doesn't keep the others away.
  const place = useLocation().pathname;
  return (
    <LoadBoundary place={place}>
      <Suspense fallback={waiting}>{children}</Suspense>
    </LoadBoundary>
  );
}

/** Something a page opens now and then (a dialog, the + sheet): nothing while it loads, and if it can't, a note, not the page lost. */
export function Optional({ children }: { children: ReactNode }) {
  return (
    <LoadBoundary quiet>
      <Suspense fallback={null}>{children}</Suspense>
    </LoadBoundary>
  );
}

class LoadBoundary extends Component<{ place?: string; quiet?: boolean; children: ReactNode }, { failed: string | null }> {
  state: { failed: string | null } = { failed: null };

  static getDerivedStateFromError() {
    return { failed: "" };
  }

  static getDerivedStateFromProps(props: { place?: string }, state: { failed: string | null }) {
    // Where it failed ("" just now: here); somewhere else, it's tried again.
    if (state.failed === "") return { failed: props.place ?? "" };
    return state.failed !== null && props.place !== undefined && state.failed !== props.place ? { failed: null } : null;
  }

  componentDidCatch(error: Error, info: ErrorInfo) {
    console.error("Part of the app couldn't load", error, info.componentStack);
    if (this.props.quiet) toast("That didn't load. Check the connection, then reload the page.", "error", { label: "Reload", run: () => window.location.reload() });
  }

  render() {
    if (this.state.failed === null) return this.props.children;
    if (this.props.quiet) return null;
    return (
      <div className="page-loading page-load-failed" role="alert">
        <p>This page didn't load. Check the connection, then try again.</p>
        <Button variant="primary" onClick={() => window.location.reload()}>Try again</Button>
      </div>
    );
  }
}
