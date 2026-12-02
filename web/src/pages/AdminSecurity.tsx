import { useEffect, useState } from "react";
import { Archive, Download, ShieldAlert, ShieldCheck, Trash2 } from "lucide-react";
import { api } from "../lib/api";
import { BACKUP_CHOICES, backupProblem, keepCount, lastBackupLine, nextBackupLine } from "../lib/backups";
import type { BackupSchedule } from "../lib/types";
import { Button, errorToast, Field, NumberInput, Segmented, Spinner, toast, useLoad } from "../components/ui";

/** "3 Dec 2026". */
const day = (ms: number) => new Date(ms).toLocaleDateString(undefined, { day: "numeric", month: "short", year: "numeric" });

/** "3 Dec 2026, 03:00". */
const dayTime = (ms: number) => new Date(ms).toLocaleString(undefined, { day: "numeric", month: "short", year: "numeric", hour: "2-digit", minute: "2-digit" });

/**
 * Admin › Security: whether the database is encrypted and where its key is, the unencrypted copy
 * kept for a week after encrypting, and encrypted backups, downloaded or made automatically. Nothing
 * here shows anyone's data: a backup opens only with this server's key, which isn't in it.
 */
export function SecurityPanel() {
  const { data, error, loading, setData } = useLoad(() => api.security(), []);
  const [downloading, setDownloading] = useState(false);
  const [shredding, setShredding] = useState(false);
  if (loading && !data) return <section className="panel" id="security"><h2>Security</h2><Spinner /></section>;
  if (error || !data) return null;
  // The line already says the first warning when the database isn't encrypted; the copy has its own row.
  const notes = (data.warnings ?? []).filter((w, i) => !(i === 0 && !data.databaseEncrypted) && !w.startsWith("The unencrypted copy"));
  const download = async () => {
    setDownloading(true);
    try {
      await api.downloadBackup();
    } catch (e) { errorToast(e); }
    setDownloading(false);
  };
  const shred = async () => {
    setShredding(true);
    try {
      setData(await api.shredUnencryptedCopy());
      toast("Shredded");
    } catch (e) { errorToast(e); }
    setShredding(false);
  };
  return (
    <section className="panel" id="security">
      <h2>Security</h2>
      <div className={`notice ${data.databaseEncrypted ? "notice-ok" : "notice-warn"}`} role={data.databaseEncrypted ? undefined : "alert"}
        style={{ display: "flex", alignItems: "center", gap: 8 }}>
        {data.databaseEncrypted ? <ShieldCheck size={18} aria-hidden /> : <ShieldAlert size={18} aria-hidden />}
        <span>{data.line}</span>
      </div>
      {data.databaseEncrypted && data.cipher && <p className="muted">The whole database is encrypted on disk with {data.cipher}, and photos are sealed files.</p>}
      {notes.map((note) => <p key={note} className="muted">{note}</p>)}
      <p className="muted small">Two-factor for everyone, the longest automatic sign-out and HTTPS only are in <a href="#signing-in">Server › Signing in</a>, below.</p>
      {data.unencryptedCopyUntil != null && (
        <div className="form-stack">
          <p className="muted">
            The unencrypted copy from before (samh.db.unencrypted) is kept until {day(data.unencryptedCopyUntil)} in case anything's wrong, then shredded.
          </p>
          <div><Button variant="tonal" busy={shredding} onClick={shred}><Trash2 size={16} aria-hidden /> Shred it now</Button></div>
        </div>
      )}
      <h3>Backups</h3>
      <p className="muted">
        One file with the whole server's data, encrypted. Only this server's key opens it, and the key isn't in it: keep a copy of
        secret.key (or secret.key.sealed and your SAMH_KEY_FILE) somewhere safe, apart from your backups. README › Backups says how to restore one.
      </p>
      <div><Button busy={downloading} onClick={download}><Download size={16} aria-hidden /> Download an encrypted backup</Button></div>
      <AutoBackups />
    </section>
  );
}

/**
 * Back up automatically: off, daily or weekly (at about 3 in the morning, the server's time),
 * keeping the last few in a folder, with how the last one went in plain words.
 */
function AutoBackups() {
  const { data, error, setData, reload } = useLoad(() => api.autoBackups(), []);
  const [draft, setDraft] = useState<BackupSchedule | null>(null);
  const [saving, setSaving] = useState(false);
  const [starting, setStarting] = useState(false);
  // While one is being made, look again every few seconds until it's done.
  useEffect(() => {
    if (!data?.running) return;
    const timer = window.setTimeout(reload, 4000);
    return () => window.clearTimeout(timer);
  }, [data, reload]);
  if (error) return <p className="muted">Automatic backups: {error}</p>;
  if (!data) return null;
  const form = draft ?? data.schedule;
  const keep = keepCount(form.keep);
  const changed = draft != null && (draft.every !== data.schedule.every || draft.keep !== data.schedule.keep || draft.folder.trim() !== data.schedule.folder);
  const problem = backupProblem(data, dayTime);
  const next = nextBackupLine(data, dayTime);
  const save = async () => {
    if (!draft || keep == null) return;
    setSaving(true);
    try {
      setData(await api.saveAutoBackups({ ...draft, folder: draft.folder.trim() }));
      setDraft(null);
      toast("Saved");
    } catch (e) { errorToast(e); }
    setSaving(false);
  };
  const backUpNow = async () => {
    setStarting(true);
    try {
      setData(await api.backUpNow());
    } catch (e) { errorToast(e); }
    setStarting(false);
  };
  return (
    <div className="form-stack" id="auto-backups">
      <div className="field">
        <span className="field-label">Back up automatically</span>
        <Segmented label="Back up automatically" value={form.every} options={BACKUP_CHOICES} onChange={(every) => setDraft({ ...form, every })} />
        <span className="field-help">At about 3 in the morning, the server's time: the same encrypted file as the download.</span>
      </div>
      {form.every !== "OFF" && (
        <>
          <Field label="Keep the last" help="Older ones go once a new one is made. Only its own files (samh-backup-….zip) are ever removed.">
            <NumberInput value={form.keep} min={1} max={365} step={1} onChange={(n) => setDraft({ ...form, keep: n ?? 0 })} aria-invalid={keep == null} />
          </Field>
          <Field label="Folder" help={`Blank for ${data.defaultFolder}. Another disk or a mounted volume is safer: a backup on the same disk goes if the disk does.`}>
            <input value={form.folder} placeholder={data.defaultFolder} spellCheck={false} autoComplete="off" onChange={(e) => setDraft({ ...form, folder: e.target.value })} />
          </Field>
        </>
      )}
      {changed && <div><Button variant="primary" busy={saving} disabled={keep == null} onClick={save}>Save backup settings</Button></div>}
      {(data.schedule.every !== "OFF" || data.lastAt) && <p className="muted">{lastBackupLine(data, dayTime)}{next ? ` · ${next}` : ""}</p>}
      {problem && <div className="notice notice-error" role="alert">{problem}</div>}
      {data.schedule.every !== "OFF" && !changed && (
        <div><Button busy={starting || !!data.running} onClick={backUpNow}><Archive size={16} aria-hidden /> Back up now</Button></div>
      )}
    </div>
  );
}
