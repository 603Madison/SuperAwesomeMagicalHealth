import type { ReactNode } from "react";
import { Inbox } from "lucide-react";
import { api, ApiError } from "../lib/api";
import { useSession } from "../lib/session";
import type { Digest } from "../lib/types";
import { useLoad } from "../components/ui";
import { InsightRow } from "../components/Insights";
import { weekText } from "./Digest";

/** The weekly digest, on its day and the next, while it's new: a row in Today's For you ([enabled]: the person's own Today). */
export function useDigestRow(enabled: boolean): ReactNode {
  const prefs = useSession((s) => s.profile?.digest);
  const now = new Date();
  const iso = ((now.getDay() + 6) % 7) + 1; // 1 Monday … 7 Sunday
  const day = prefs?.day ?? 7;
  const show = enabled && !!prefs?.enabled && (iso === day || iso === (day % 7) + 1);
  const { data } = useLoad<Digest | null>(() => (show ? api.latestDigest().catch((e) => (e instanceof ApiError ? null : Promise.reject(e))) : Promise.resolve(null)), [show]);
  if (!show || !data) return null;
  // Only a digest made in the last two days counts as new.
  if (Date.now() - data.generatedAt > 2 * 86_400_000) return null;
  return (
    <InsightRow key="digest" insight={{ tone: "info", title: `Your week, ${weekText(data)}`, body: data.headline, icon: "inbox" }} icon={Inbox} to="/digest" openName="your week" />
  );
}
