import { Info } from "lucide-react";
import { session, useSession } from "../lib/session";
import { DISCLAIMER, DISCLAIMER_BUTTON } from "../lib/types";
import { Button } from "./ui";

/**
 * The first-run notice (Me.showDisclaimer): shown once per person, on whichever app they sign in
 * on first, as a calm card at the top of the page. "Got it" puts it away for good (the server
 * remembers it).
 */
export function FirstNotice() {
  const show = useSession((s) => s.notice);
  if (!show) return null;
  return (
    <section className="first-notice" role="region" aria-labelledby="first-notice-title">
      <span className="first-notice-icon" aria-hidden="true"><Info size={20} /></span>
      <div className="first-notice-text">
        <h2 id="first-notice-title" className="first-notice-title">Before you start</h2>
        <p>{DISCLAIMER}</p>
      </div>
      <Button variant="primary" className="first-notice-btn" onClick={() => void session.gotNotice()}>{DISCLAIMER_BUTTON}</Button>
    </section>
  );
}
