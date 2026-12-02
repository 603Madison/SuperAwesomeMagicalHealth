import { ArrowUpRight, Server } from "lucide-react";
import { useLocation } from "react-router-dom";
import { mainLink, showsStandbyBanner } from "../lib/ha";
import { useHa } from "../lib/haStore";
import { HA_TEXT } from "../lib/types";

/**
 * On the standby server (GET /api/ha says readOnly): a calm banner that everything is here to read
 * and changes are made on the main, with the same page there. Changes tried here get a toast with
 * the same link (errorToast).
 */
export function StandbyBanner() {
  const info = useHa((s) => s.info);
  const location = useLocation();
  if (!showsStandbyBanner(info)) return null;
  const link = mainLink(info!.main, location);
  return (
    <section className="standby-banner" role="region" aria-labelledby="standby-banner-title">
      <span className="standby-banner-icon" aria-hidden="true"><Server size={20} /></span>
      <div className="standby-banner-text">
        <h2 id="standby-banner-title" className="standby-banner-title">Standby server</h2>
        <p>{HA_TEXT.STANDBY_BANNER}</p>
      </div>
      {link && <a className="btn btn-primary standby-banner-btn" href={link}>Go to the main <ArrowUpRight size={16} aria-hidden="true" /></a>}
    </section>
  );
}
