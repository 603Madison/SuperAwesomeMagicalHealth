import { useEffect, useRef, type CSSProperties, type ReactNode } from "react";
import { createPortal } from "react-dom";
import { useLocation, useNavigate } from "react-router-dom";
import { ExternalLink } from "lucide-react";
import {
  ABOUT_NAMES, APP_NAME, BUILT_WITH, LICENCE_LINE, LINKS, MOTTO, NO_TAPS, beatInterval, credits, heartLine, latestHeart, tap, type AboutLink, type AboutSection,
} from "../lib/about";
import { api } from "../lib/api";
import { NAMES } from "../lib/nav";
import { useSession } from "../lib/session";
import { layoutKey } from "../lib/types";
import { useArrange, type Section } from "../components/Arrange";
import { HeartMark } from "../components/HeartMark";
import { PageHeader, dismissToast, toast, useLoad } from "../components/ui";
import "./about.css";

/*
 * You › About (/about): the app's name and version, its licence, Privacy, Terms and the source, and
 * whose work it's made with (lib/about.ts). Its two sections are arranged under web.about. Seven
 * taps on the version (a toast counts down from the fourth) open a small moment: a lilac heart
 * beating with the person's latest heart rate. Nothing about it is saved or sent anywhere; the
 * heart rate is the one reading /api/recent already gives.
 */

/** "Built with ♥ in New Hampshire, USA", the heart read out as "love". */
function BuiltWith({ className }: { className: string }) {
  const [before, after] = BUILT_WITH.split("♥");
  return <p className={className}>{before}<span className="about-love" role="img" aria-label="love">♥</span>{after}</p>;
}

export function About() {
  const version = useSession((s) => s.config?.version);
  const privacy = useLoad(() => api.privacy().catch(() => null), []);
  const location = useLocation();
  const navigate = useNavigate();
  const versionRef = useRef<HTMLButtonElement>(null);
  const taps = useRef(NO_TAPS);
  const hint = useRef<number | null>(null);
  // Opened by the taps, as a step of its own: Back (or a tap) closes it, and a link to /about never opens it.
  const heartOpen = (location.state as { heart?: boolean } | null)?.heart === true;

  const onVersion = () => {
    const next = tap(taps.current, Date.now());
    taps.current = next.taps;
    if (hint.current != null) dismissToast(hint.current);
    hint.current = next.hint ? toast(next.hint) : null;
    if (next.open) navigate(location.pathname, { state: { heart: true } });
  };
  const closeHeart = () => {
    if (location.key !== "default") navigate(-1);
    else navigate(location.pathname, { replace: true, state: null });
    versionRef.current?.focus();
  };

  const section = (id: AboutSection, node: ReactNode): Section => ({ id, label: ABOUT_NAMES[id], node });
  const sections: Section[] = [
    section("links", <LinkGroup title={ABOUT_NAMES.links} links={LINKS} />),
    section("credits", <LinkGroup title={ABOUT_NAMES.credits} links={credits(privacy.data)} />),
  ];
  const arranged = useArrange(layoutKey("about"), NAMES.about, sections);

  return (
    <div className="page about-page">
      <PageHeader title={NAMES.about} actions={arranged.button} />
      <section className="about-hero" aria-label={APP_NAME}>
        <HeartMark size={96} />
        <h2 className="about-name">{APP_NAME}</h2>
        <button ref={versionRef} type="button" className="about-version" onClick={onVersion}>
          {version ? `Version ${version}` : "Version"}
        </button>
        <p className="about-licence">{LICENCE_LINE}</p>
      </section>
      {arranged.render("about-sections")}
      <BuiltWith className="about-built" />
      {heartOpen && <HeartMoment onClose={closeHeart} />}
    </div>
  );
}

function LinkGroup({ title, links }: { title: string; links: AboutLink[] }) {
  return (
    <section className="menu-group" aria-label={title}>
      <h2 className="menu-group-title">{title}</h2>
      <div className="menu-card">
        {links.map((l) => (
          <a key={l.id} href={l.url} target="_blank" rel="noopener noreferrer" className="menu-row no-icon">
            <span className="menu-row-text">
              <span className="menu-row-title">{l.title}</span>
              <span className="menu-row-sub">{l.sub}</span>
            </span>
            <ExternalLink size={18} className="menu-row-chevron" aria-hidden="true" />
            <span className="sr-only"> (opens in a new tab)</span>
          </a>
        ))}
      </div>
    </section>
  );
}

/**
 * The moment: the heart over the aurora, beating with the latest heart rate (a resting heart's
 * without one; still, with a soft glow, where less motion is asked for). A tap, Escape or Back closes it.
 */
export function HeartMoment({ onClose, now = Date.now() }: { onClose: () => void; now?: number }) {
  const recent = useLoad(() => api.recent(24).catch(() => null), []);
  const latest = latestHeart(recent.data);
  const ref = useRef<HTMLDivElement>(null);
  const close = useRef(onClose);
  close.current = onClose;
  useEffect(() => {
    ref.current?.focus();
    const key = (e: KeyboardEvent) => { if (e.key === "Escape") close.current(); };
    window.addEventListener("keydown", key);
    return () => window.removeEventListener("keydown", key);
  }, []);
  const style = { "--beat": `${beatInterval(latest?.bpm)}ms` } as CSSProperties;
  return createPortal(
    <div ref={ref} className="heart-moment" role="dialog" aria-modal="true" aria-label="Built with love in New Hampshire" tabIndex={-1} onClick={onClose}
      onKeyDown={(e) => { if (e.key === "Enter" || e.key === " ") { e.preventDefault(); onClose(); } }} style={style}>
      <div className="heart-moment-stage">
        <span className="heart-moment-glow" aria-hidden="true" />
        <HeartMark size={168} variant="lilac" className="heart-moment-heart" />
      </div>
      <BuiltWith className="heart-moment-built" />
      <p className="heart-moment-motto">{MOTTO}</p>
      <p className="heart-moment-rate" aria-live="polite">{recent.loading ? " " : heartLine(latest, now)}</p>
      <span className="sr-only">Tap anywhere to close.</span>
    </div>,
    document.body,
  );
}
