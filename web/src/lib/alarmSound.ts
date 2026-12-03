/*
 * A short alarm made in the browser (Web Audio, nothing downloaded) for an alert that could need
 * care now, while a tab is open. Browsers may keep it quiet until the page has been used (their
 * autoplay rules), so the banner never relies on it; the phone app is where the real alarm lives.
 * Which alerts have sounded is kept in this browser, so one sounds once however often it's seen.
 */

const KEY = "samh.alarm.sounded";

/** The alert ids that have already sounded here (newest last, at most [max]). */
export function soundedBefore(): string[] {
  try {
    return JSON.parse(localStorage.getItem(KEY) ?? "[]") as string[];
  } catch {
    return [];
  }
}

/** Whether [id] still has to sound here; and notes that it has. */
export function firstTime(id: string, max = 50): boolean {
  const before = soundedBefore();
  if (before.includes(id)) return false;
  try {
    localStorage.setItem(KEY, JSON.stringify([...before, id].slice(-max)));
  } catch {
    // Private windows: it may sound again next time, which is the safer way round.
  }
  return true;
}

/** Two tones back and forth for about [seconds]; does nothing where the browser won't play. */
export function playAlarm(seconds = 3): void {
  try {
    const Ctx = window.AudioContext ?? (window as unknown as { webkitAudioContext?: typeof AudioContext }).webkitAudioContext;
    if (!Ctx) return;
    const ctx = new Ctx();
    const gain = ctx.createGain();
    gain.gain.value = 0.25;
    gain.connect(ctx.destination);
    const osc = ctx.createOscillator();
    osc.type = "square";
    for (let t = 0; t < seconds; t += 0.5) osc.frequency.setValueAtTime(t % 1 === 0 ? 880 : 660, ctx.currentTime + t);
    osc.connect(gain);
    osc.start();
    osc.stop(ctx.currentTime + seconds);
    osc.onended = () => void ctx.close();
  } catch {
    // No sound here: the banner still shows.
  }
}
