import { useEffect } from "react";
import { Optional, lazyPage } from "./LazyPage";
import { useLogStore } from "./logStore";

/*
 * The + sheet around every page (App.tsx). Its code is its own chunk (each log's dialog another):
 * fetched once the page has settled, so the first tap opens it at once, and shown from the first
 * time the sheet is opened (components/LogSheet.tsx).
 */
const Sheet = lazyPage(() => import("./LogSheet"), "LogHost");

export function LogHost() {
  const used = useLogStore((s) => s.used);
  useEffect(() => {
    const t = window.setTimeout(() => void import("./LogSheet").catch(() => undefined), 2000);
    return () => window.clearTimeout(t);
  }, []);
  if (!used) return null;
  return (
    <Optional>
      <Sheet />
    </Optional>
  );
}
