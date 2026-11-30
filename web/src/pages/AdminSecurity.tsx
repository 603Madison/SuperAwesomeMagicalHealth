import { useState } from "react";
import { Download, ShieldAlert, ShieldCheck, Trash2 } from "lucide-react";
import { api } from "../lib/api";
import { Button, errorToast, Spinner, toast, useLoad } from "../components/ui";

/** "3 Dec 2026". */
const day = (ms: number) => new Date(ms).toLocaleDateString(undefined, { day: "numeric", month: "short", year: "numeric" });

/**
 * Admin › Security: whether the database is encrypted and where its key is, the unencrypted copy
 * kept for a week after encrypting, and an encrypted backup to download. Nothing here shows anyone's
 * data: a backup opens only with this server's key, which isn't in it.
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
    </section>
  );
}
