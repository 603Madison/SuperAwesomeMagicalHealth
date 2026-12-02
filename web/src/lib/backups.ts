import type { BackupSchedule, BackupStatus } from "./types";

/*
 * Admin › Security › Back up automatically: the words for how the last one went and when the next
 * is due. Type imports only, so node can run it as it is (npm test).
 */

/** "18 MB", "1.2 GB". */
function sizeText(bytes: number): string {
  if (bytes >= 1e9) return `${(bytes / 1e9).toFixed(1)} GB`;
  return `${Math.max(1, Math.round(bytes / 1e6))} MB`;
}

export const BACKUP_CHOICES: { value: BackupSchedule["every"]; label: string }[] = [
  { value: "OFF", label: "Off" },
  { value: "DAILY", label: "Daily" },
  { value: "WEEKLY", label: "Weekly" },
];

/** "Last backup 2 Dec 2026, 03:00 · 812 MB", or that none has been made yet. */
export function lastBackupLine(s: Pick<BackupStatus, "lastAt" | "lastBytes" | "running">, when: (ms: number) => string): string {
  if (s.running) return "Making a backup now…";
  if (!s.lastAt) return "No automatic backup yet";
  return [`Last backup ${when(s.lastAt)}`, s.lastBytes ? sizeText(s.lastBytes) : null].filter(Boolean).join(" · ");
}

/** What went wrong with the last try, said plainly; null once one has worked since. */
export function backupProblem(s: Pick<BackupStatus, "lastError" | "lastErrorAt">, when: (ms: number) => string): string | null {
  if (!s.lastError) return null;
  return `The backup ${s.lastErrorAt ? `on ${when(s.lastErrorAt)} ` : ""}didn't work: ${s.lastError}. It tries again at the next one.`;
}

/** "Next 3 Dec 2026, 03:00 · keeping the last 7 in /data/backups". */
export function nextBackupLine(s: Pick<BackupStatus, "schedule" | "nextAt" | "folder" | "kept">, when: (ms: number) => string): string | null {
  if (s.schedule.every === "OFF") return null;
  const keep = s.schedule.keep === 1 ? "keeping the last one" : `keeping the last ${s.schedule.keep}`;
  return [s.nextAt ? `Next ${when(s.nextAt)}` : null, `${keep} in ${s.folder}`].filter(Boolean).join(" · ");
}

/** A whole number of backups to keep, from what's typed: 1 to 365, or null while it isn't one. */
export function keepCount(n: number | null): number | null {
  if (n == null || !Number.isInteger(n) || n < 1 || n > 365) return null;
  return n;
}
