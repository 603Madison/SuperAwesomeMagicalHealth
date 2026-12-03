import { Video } from "lucide-react";
import { cleanLink, linkHost, openLink } from "../lib/videoLink";
import { Button, toast } from "./ui";

/**
 * Join for a video visit, with where it goes said plainly beside it ("Opens zoom.us"). The link
 * opens here, in a new tab; only an https one ever does. Nothing when [link] isn't one.
 */
export function JoinButton({ link, title, primary = true, className = "" }: { link?: string | null; title: string; primary?: boolean; className?: string }) {
  const clean = cleanLink(link);
  const host = linkHost(clean);
  if (!clean || !host) return null;
  // Inside a card that opens on a click or a key, Join does only its own thing.
  return (
    <span className={`join ${className}`} onClick={(e) => e.stopPropagation()} onKeyDown={(e) => e.stopPropagation()}>
      <Button variant={primary ? "primary" : "tonal"} className="join-btn" aria-label={`Join the video visit: ${title}. Opens ${host}`}
        onClick={() => { if (!openLink(clean)) toast("That link can't be opened"); }}>
        <Video size={16} aria-hidden="true" /> Join
      </Button>
      <span className="join-host">Opens {host}</span>
    </span>
  );
}
