import { useEffect, useState } from "react";
import { Phone, X } from "lucide-react";
import { Link, useLocation } from "react-router-dom";
import { useBadge } from "../lib/alertBadge";
import { firstTime, playAlarm } from "../lib/alarmSound";
import { useSession } from "../lib/session";
import { useViewing } from "../lib/viewing";

/*
 * An alert that could need care now, at the top of every page while a tab is open, with a short
 * sound the first time (lib/alarmSound.ts). Only the person's own, never while viewing a share,
 * and not on Health alerts itself (it's at the top there already). The phone app is where the
 * alarm that cuts through lives.
 */
export function UrgentAlertBanner() {
  const urgent = useBadge((s) => s.urgent);
  const whose = useBadge((s) => s.user);
  const user = useSession((s) => s.user?.id ?? null);
  const viewing = useViewing((s) => !!s.share);
  const location = useLocation();
  const [closed, setClosed] = useState<string | null>(null);
  const shown = !!urgent && whose === user && !viewing && closed !== urgent.id && location.pathname !== "/alerts";

  useEffect(() => {
    if (shown && urgent && firstTime(urgent.id)) playAlarm();
  }, [shown, urgent]);

  if (!shown || !urgent) return null;
  // What to do now, first: the advice's sentence about emergency services.
  const now = urgent.advice.split(/(?<=\.) /).find((s) => /emergency/i.test(s)) ?? urgent.advice;
  return (
    <section className="urgent-banner" role="alert" aria-labelledby="urgent-banner-title">
      <span className="urgent-banner-icon" aria-hidden="true"><Phone size={20} /></span>
      <div className="urgent-banner-text">
        <h2 id="urgent-banner-title" className="urgent-banner-title">{urgent.title}</h2>
        <p>{now}</p>
      </div>
      <Link className="btn btn-primary urgent-banner-btn" to="/alerts">Open</Link>
      <button type="button" className="icon-btn" aria-label="Close for now" onClick={() => setClosed(urgent.id)}><X size={18} /></button>
    </section>
  );
}
