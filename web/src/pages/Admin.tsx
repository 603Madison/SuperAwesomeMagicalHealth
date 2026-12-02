import { useEffect, useState } from "react";
import { plainHttpLine } from "../lib/security";
import { Copy, KeyRound, LogOut, MoreHorizontal, Plus, Shield, ShieldOff, Trash2, UserCheck, UserX } from "lucide-react";
import { api, ApiError } from "../lib/api";
import { dayZone, when } from "../lib/format";
import { notSetUp, resetStateLine, resettable } from "../lib/reset";
import { useSession } from "../lib/session";
import { IDLE_SIGN_OUT_LABELS, type AdminSettings, type HttpsOnly, type IdleSignOut, type PasswordResetLink, type ServerSettings, type SmtpSettings, type User } from "../lib/types";
import { Button, errorToast, Field, Menu, Modal, PageHeader, Segmented, Spinner, toast, Toggle, useLoad } from "../components/ui";
import { AiAdminCard } from "./Assistant";
import { RecordsAdmin, type RecordSecrets } from "./AdminRecords";
import { FoodSearchPanel } from "./AdminFood";
import { SecurityPanel } from "./AdminSecurity";
import { HighAvailabilityPanel } from "./AdminHa";

export function Admin() {
  return (
    <div className="page settings">
      <PageHeader title="Admin" subtitle="Accounts and how people sign in" />
      <section className="panel">
        <h2>People</h2>
        <Users />
      </section>
      <SecurityPanel />
      <AiAdminCard />
      <FoodSearchPanel />
      <ServerPanels />
    </div>
  );
}

function Users() {
  const me = useSession((s) => s.user)!;
  const { data, error, loading, setData } = useLoad(() => api.users(), []);
  const [adding, setAdding] = useState(false);
  const [resetting, setResetting] = useState<User | null>(null);
  const [deleting, setDeleting] = useState<User | null>(null);
  if (loading && !data) return <Spinner />;
  if (error) return <div className="notice notice-error">{error}</div>;
  const users = data ?? [];
  const replace = (u: User) => setData(users.map((x) => (x.id === u.id ? u : x)));
  const change = async (u: User, c: { role?: string; disabled?: boolean }) => {
    try { replace(await api.updateUser(u.id, c)); } catch (e) { errorToast(e); }
  };

  return (
    <>
      <div className="table-wrap">
        <table className="table">
          <thead><tr><th>Name</th><th>Signs in with</th><th>Role</th><th>Last signed in</th><th /></tr></thead>
          <tbody>
            {users.map((u) => (
              <tr key={u.id} className={u.disabled ? "is-off" : ""}>
                <td>
                  <div className="source-name">{u.displayName}</div>
                  <div className="source-sub">{u.username}{u.breakGlass ? " · break-glass" : ""}{u.disabled ? " · turned off" : ""}</div>
                </td>
                <td>
                  {u.oidc && !u.hasPassword ? "Single sign-on" : notSetUp(u) ? "Password, not chosen yet" : "Password"}
                  {u.hasPassword && <div className="source-sub">{u.twoFactor ? "Two-factor on" : "Two-factor off"}</div>}
                  {/* Their own key: only that it's on, never anything about it. */}
                  {u.ownKey && <div className="source-sub">Own key on</div>}
                  {!resettable(u) && <div className="source-sub">Reset at their sign-in provider</div>}
                  {resetStateLine(u.reset, Date.now(), dayZone()) && <div className="source-sub">{resetStateLine(u.reset, Date.now(), dayZone())}</div>}
                </td>
                <td><span className={`badge ${u.role === "ADMIN" ? "badge-accent" : ""}`}>{u.role === "ADMIN" ? "Admin" : "User"}</span></td>
                <td className="muted">{u.lastLoginAt ? when(u.lastLoginAt) : "Never"}</td>
                <td className="cell-actions">
                  {u.id !== me.id && !u.breakGlass && (
                    <Menu label={`More for ${u.username}`} trigger={<MoreHorizontal size={20} />} items={[
                      u.role === "ADMIN"
                        ? { label: "Make a user", icon: <ShieldOff size={18} />, onSelect: () => change(u, { role: "USER" }) }
                        : { label: "Make an admin", icon: <Shield size={18} />, onSelect: () => change(u, { role: "ADMIN" }) },
                      u.disabled
                        ? { label: "Turn on", icon: <UserCheck size={18} />, onSelect: () => change(u, { disabled: false }) }
                        : { label: "Turn off (and sign out)", icon: <UserX size={18} />, onSelect: () => change(u, { disabled: true }) },
                      ...(resettable(u) ? [{ label: notSetUp(u) ? "Make a new set-up link" : "Start a password reset", icon: <KeyRound size={18} />, onSelect: () => setResetting(u) }] : []),
                      { label: "Sign out everywhere", icon: <LogOut size={18} />, onSelect: async () => { try { await api.signOutUser(u.id); toast(`Signed ${u.username} out`); } catch (e) { errorToast(e); } } },
                      { label: "Delete", icon: <Trash2 size={18} />, danger: true, onSelect: () => setDeleting(u) },
                    ]} />
                  )}
                  {u.breakGlass && u.id !== me.id && (
                    <Menu label={`More for ${u.username}`} trigger={<MoreHorizontal size={20} />} items={[
                      { label: "Start a password reset", icon: <KeyRound size={18} />, onSelect: () => setResetting(u) },
                    ]} />
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      <Button onClick={() => setAdding(true)}><Plus size={18} /> Add a person</Button>
      <p className="muted">People who sign in through single sign-on get an account the first time (if that's on below).</p>
      {adding && <AddUser onClose={() => setAdding(false)} onAdded={(u) => setData([...users, u])} />}
      {resetting && <StartReset user={resetting} onClose={() => setResetting(null)} onStarted={replace} />}
      {deleting && (
        <Modal title={`Delete ${deleting.username}?`} onClose={() => setDeleting(null)} footer={<>
          <Button variant="ghost" onClick={() => setDeleting(null)}>Cancel</Button>
          <Button variant="danger" onClick={async () => {
            try { await api.deleteUser(deleting.id); setData(users.filter((x) => x.id !== deleting.id)); setDeleting(null); } catch (e) { errorToast(e); }
          }}>Delete</Button>
        </>}>
          <p>All their health data, food log and devices are deleted too. To keep them but stop them signing in, turn the account off instead.</p>
        </Modal>
      )}
    </>
  );
}

/**
 * "Add a person": an admin never chooses anyone's password. The new account comes with a set-up
 * link (shown here once to pass on, and emailed to the address given where mail is set up); the
 * person chooses their own password with it.
 */
function AddUser({ onClose, onAdded }: { onClose: () => void; onAdded: (u: User) => void }) {
  const [username, setUsername] = useState("");
  const [displayName, setDisplayName] = useState("");
  const [email, setEmail] = useState("");
  const [admin, setAdmin] = useState(false);
  const [busy, setBusy] = useState(false);
  const [link, setLink] = useState<PasswordResetLink | null>(null);
  const save = async () => {
    setBusy(true);
    try {
      const made = await api.createUser(username.trim(), displayName.trim(), admin ? "ADMIN" : "USER", email.trim() || undefined);
      setLink(made);
      onAdded(made.user);
    } catch (e) { errorToast(e); }
    setBusy(false);
  };
  if (link) return <LinkShown link={link} user={link.user} onClose={onClose} />;
  return (
    <Modal title="Add a person" onClose={onClose} footer={<><Button variant="ghost" onClick={onClose}>Cancel</Button><Button variant="primary" busy={busy} onClick={save}>Add</Button></>}>
      <form className="form-stack" onSubmit={(e) => { e.preventDefault(); void save(); }}>
        <Field label="Username"><input autoFocus value={username} onChange={(e) => setUsername(e.target.value)} autoComplete="off" required /></Field>
        <Field label="Name"><input value={displayName} onChange={(e) => setDisplayName(e.target.value)} /></Field>
        <Field label="Email (optional)" help="To email them the link to choose their password. It's used for that once, not kept.">
          <input type="email" inputMode="email" autoComplete="off" value={email} onChange={(e) => setEmail(e.target.value)} />
        </Field>
        <p className="muted small">You won't choose a password for them: you'll get a link to pass on, and they choose their own with it.</p>
        <Toggle label="Admin" help="Admins manage people and these settings." checked={admin} onChange={setAdmin} />
        <button type="submit" hidden />
      </form>
    </Modal>
  );
}

/** A set-up or reset link, shown this once to pass on, with a copy button. */
function LinkShown({ link, user, onClose }: { link: PasswordResetLink; user: User; onClose: () => void }) {
  const name = user.displayName || user.username;
  const setUp = link.purpose === "SET_UP";
  const until = new Date(link.expiresAt).toLocaleString(undefined, { weekday: "short", month: "short", day: "numeric", hour: "numeric", minute: "2-digit" });
  return (
    <Modal title={setUp ? `Set-up link for ${name}` : `Reset link for ${name}`} onClose={onClose} footer={<Button variant="primary" onClick={onClose}>Done</Button>}>
      <div className="form-stack">
        <p>{link.emailed ? `It's been emailed to ${name} too. ` : ""}Pass it on in person, or somewhere only they'll see it. It's shown only this once.</p>
        <div className="copy-row">
          <code className="secret">{link.url}</code>
          <Button variant="ghost" onClick={() => { void navigator.clipboard?.writeText(link.url).then(() => toast("Link copied"), errorToast); }}><Copy size={16} /> Copy</Button>
        </div>
        {setUp ? (
          <p className="muted small">It works once, until {until}. {name} chooses their own password with it, then signs in as {user.username}.</p>
        ) : (
          <p className="muted small">
            It works once, until {until}. {name} chooses their own new password with it
            {link.lostTwoFactor ? ", and sets up two-factor sign-in again when they next sign in" : user.twoFactor ? ", with a code from their authenticator app or a recovery code" : ""}.
            Their password stays as it is until then, and they've been told a reset was started.
          </p>
        )}
      </div>
    </Modal>
  );
}

/**
 * Admin › People's "Start a password reset": an admin never chooses anyone's password. The server
 * makes a single-use link that lasts a day (emailed to them where mail's set up and they've given an
 * address); it's shown here this once, to pass on in person. Where two-factor is on, the person
 * needs a code too, unless they've lost it: then the reset lets them set it up again.
 */
function StartReset({ user, onClose, onStarted }: { user: User; onClose: () => void; onStarted: (u: User) => void }) {
  const [lost, setLost] = useState(false);
  const [busy, setBusy] = useState(false);
  const [link, setLink] = useState<PasswordResetLink | null>(null);
  const start = async () => {
    setBusy(true);
    try {
      const made = await api.startReset(user.id, lost);
      setLink(made);
      onStarted(made.user);
    } catch (e) { errorToast(e); }
    setBusy(false);
  };
  const name = user.displayName || user.username;
  if (link) return <LinkShown link={link} user={user} onClose={onClose} />;
  if (notSetUp(user)) {
    return (
      <Modal title={`New set-up link for ${name}`} onClose={onClose}
        footer={<><Button variant="ghost" onClick={onClose}>Cancel</Button><Button variant="primary" busy={busy} onClick={start}><KeyRound size={18} /> Make the link</Button></>}>
        <p>{name} hasn't chosen a password yet. A new link replaces the last one, and works once, for three days.</p>
      </Modal>
    );
  }
  return (
    <Modal title={`Start a password reset for ${name}`} onClose={onClose}
      footer={<><Button variant="ghost" onClick={onClose}>Cancel</Button><Button variant="primary" busy={busy} onClick={start}><KeyRound size={18} /> Make the link</Button></>}>
      <div className="form-stack">
        <p>You'll get a link to give {name}. They choose their own new password with it, so you never know it. It works once, for a day, and starting another reset cancels it.</p>
        {user.twoFactor ? (
          <>
            <p className="muted">Two-factor sign-in is on, so they'll need a code from their authenticator app or a recovery code too.</p>
            <label className="check-row">
              <input type="checkbox" checked={lost} onChange={(e) => setLost(e.target.checked)} />
              <span>
                <strong>They've also lost their two-factor</strong>
                <span className="field-help">No code is asked, and they set two-factor up again before anything else. Only choose this if you're sure it's them asking.</span>
              </span>
            </label>
          </>
        ) : null}
        <p className="muted small">They're told a reset was started: in their access history, and on Today and their phone if they're signed in. You'll see here whether it's used, never the password.</p>
      </div>
    </Modal>
  );
}

function ServerPanels() {
  const { data, error, loading, setData } = useLoad(() => api.adminSettings(), []);
  if (loading && !data) return <section className="panel"><Spinner /></section>;
  if (error || !data) return <section className="panel"><div className="notice notice-error">{error}</div></section>;
  return <ServerForm initial={data} onSaved={setData} />;
}

function ServerForm({ initial, onSaved }: { initial: AdminSettings; onSaved: (s: AdminSettings) => void }) {
  const [settings, setSettings] = useState<ServerSettings>(initial.settings);
  const [secret, setSecret] = useState("");
  // Medical records apps' secrets to change on save (AdminRecords.tsx).
  const [recordSecrets, setRecordSecrets] = useState<RecordSecrets>({});
  const [busy, setBusy] = useState(false);
  const [testing, setTesting] = useState(false);
  const [testResult, setTestResult] = useState<{ ok: boolean; message: string } | null>(null);
  const [testingOrchestrator, setTestingOrchestrator] = useState(false);
  const [orchestratorResult, setOrchestratorResult] = useState<{ ok: boolean; message: string } | null>(null);
  // HTTPS only turned on from a plain HTTP page: the server's 409, said beside the choice.
  const [httpsRefused, setHttpsRefused] = useState<string | null>(null);
  useEffect(() => setSettings(initial.settings), [initial]);
  const env = new Set(initial.fromEnvironment);
  const oidc = settings.oidc;
  const setOidc = (change: Partial<typeof oidc>) => setSettings({ ...settings, oidc: { ...oidc, ...change } });
  const lockedNote = (key: string) => (env.has(key) ? ` Set by ${key}, which wins at every start.` : "");

  const save = async () => {
    setBusy(true);
    try {
      // Mail is saved on its own (below): keep whatever it is now, not what this page loaded with.
      const smtp = settings.smtp !== undefined ? (await api.adminSmtp().catch(() => null))?.settings ?? settings.smtp : undefined;
      // Food search is saved on its own too (FoodSearchPanel).
      const food = (await api.adminSettings().catch(() => null))?.settings;
      const foodNow = food ? { foodDatabase: food.foodDatabase, usdaFoods: food.usdaFoods, usdaLocal: food.usdaLocal } : {};
      onSaved(await api.saveSettings({ ...(smtp ? { ...settings, smtp } : settings), ...foodNow }, { ...(secret ? { oidcClientSecret: secret } : {}), recordSecrets }));
      setSecret("");
      setRecordSecrets({});
      setHttpsRefused(null);
      toast("Saved");
    } catch (e) {
      if (e instanceof ApiError && e.status === 409 && settings.httpsOnly === "ON") {
        setHttpsRefused(e.message);
        document.getElementById("signing-in")?.scrollIntoView({ behavior: "smooth", block: "start" });
      } else errorToast(e);
    }
    setBusy(false);
  };

  return (
    <>
      <section className="panel">
        <h2>Server</h2>
        <div className="form-stack">
          <Field label="Server name" help="Shown on the sign-in page."><input value={settings.serverName} onChange={(e) => setSettings({ ...settings, serverName: e.target.value })} /></Field>
          <Field label="Public address" help={`The address people reach this server at, e.g. https://health.example.com. Needed for single sign-on behind a proxy.${lockedNote("SAMH_PUBLIC_URL")}`}>
            <input value={settings.publicUrl} placeholder={window.location.origin} onChange={(e) => setSettings({ ...settings, publicUrl: e.target.value })} />
          </Field>
          {settings.orchestratorUrl !== undefined && (
            <>
              <Field label="Orchestrator address" help={`SuperAwesomeMagicalOrchestrator's address, e.g. https://orchestrator.example.com. People sign in once on a phone or computer, and the Health app there signs in by itself. Blank: nothing changes.${lockedNote("SAMH_ORCHESTRATOR_URL")}`}>
                <div className="field-row">
                  <input value={settings.orchestratorUrl} placeholder="https://orchestrator.example.com" autoCapitalize="none" spellCheck={false}
                    onChange={(e) => { setSettings({ ...settings, orchestratorUrl: e.target.value }); setOrchestratorResult(null); }} />
                  <Button busy={testingOrchestrator} disabled={!settings.orchestratorUrl.trim()} onClick={async () => {
                    setTestingOrchestrator(true);
                    try { setOrchestratorResult(await api.testOrchestrator(settings.orchestratorUrl ?? "")); } catch (e) { errorToast(e); }
                    setTestingOrchestrator(false);
                  }}>Test</Button>
                </div>
              </Field>
              {orchestratorResult && <div className={`notice ${orchestratorResult.ok ? "notice-ok" : "notice-error"}`}>{orchestratorResult.message}</div>}
            </>
          )}
          <Toggle label="People can sign in with a password" help="Off: everyone but the break-glass admin signs in through single sign-on." checked={settings.localLogin} onChange={(localLogin) => setSettings({ ...settings, localLogin })} />
          {settings.weather !== undefined && <Toggle label="Weather for symptom patterns" help="Air pressure from the US National Weather Service (api.weather.gov) for the ZIP code people choose. Only a rough place is sent, nothing about who asked." checked={settings.weather} onChange={(weather) => setSettings({ ...settings, weather })} />}
          {settings.webhooksPrivateNetworks !== undefined && <Toggle label="Webhooks and Mealie may reach home networks" help="Lets people's webhooks and Mealie reach addresses on private networks, where Home Assistant and Mealie usually live. Anyone with an account here could then reach those addresses through the server, so turn it on only if you trust everyone on it. Off: public addresses only." checked={settings.webhooksPrivateNetworks} onChange={(webhooksPrivateNetworks) => setSettings({ ...settings, webhooksPrivateNetworks })} />}
          <SigningIn initial={initial} settings={settings} onChange={(change) => { setSettings({ ...settings, ...change }); if (change.httpsOnly) setHttpsRefused(null); }}
            refused={httpsRefused} lockedNote={lockedNote} />
        </div>
      </section>

      {/* Server › High availability: saved on its own, control by control. */}
      <HighAvailabilityPanel />

      <section className="panel">
        <h2>Mail</h2>
        <MailSettings />
      </section>

      <section className="panel">
        <h2>Support lines</h2>
        <p className="muted">Shown in Mind whenever someone asks for support, or a check-in suggests they might need it. Set them for where your people live.</p>
        {settings.crisisResources.map((r, i) => (
          <div key={i} className="resource-row">
            <input value={r.name} placeholder="Name" aria-label="Name" onChange={(e) => setSettings({ ...settings, crisisResources: settings.crisisResources.map((x, k) => (k === i ? { ...x, name: e.target.value } : x)) })} />
            <input value={r.contact} placeholder="How to reach it, e.g. Call or text 988" aria-label="Contact" onChange={(e) => setSettings({ ...settings, crisisResources: settings.crisisResources.map((x, k) => (k === i ? { ...x, contact: e.target.value } : x)) })} />
            <input value={r.region ?? ""} placeholder="Where" aria-label="Region" onChange={(e) => setSettings({ ...settings, crisisResources: settings.crisisResources.map((x, k) => (k === i ? { ...x, region: e.target.value || undefined } : x)) })} />
            <input value={r.url ?? ""} placeholder="https://…" aria-label="Website" onChange={(e) => setSettings({ ...settings, crisisResources: settings.crisisResources.map((x, k) => (k === i ? { ...x, url: e.target.value || undefined } : x)) })} />
            <Button variant="ghost" aria-label="Remove" onClick={() => setSettings({ ...settings, crisisResources: settings.crisisResources.filter((_, k) => k !== i) })}><Trash2 size={16} /></Button>
          </div>
        ))}
        <div><Button onClick={() => setSettings({ ...settings, crisisResources: [...settings.crisisResources, { name: "", contact: "" }] })}><Plus size={18} /> Add a line</Button></div>
      </section>

      <section className="panel">
        <h2>Single sign-on (OpenID Connect)</h2>
        <p className="muted">
          For Authentik: create an OAuth2/OpenID Provider (confidential client) and an Application for it, and add this
          redirect URI. Who may use the app is set in Authentik (bindings) and, optionally, with the user group below.
        </p>
        <div className="copy-row">
          <code>{initial.redirectUri}</code>
          <Button variant="ghost" onClick={() => { void navigator.clipboard?.writeText(initial.redirectUri); toast("Copied"); }}><Copy size={16} /> Copy</Button>
        </div>
        <div className="form-stack">
          <Toggle label="Turn on single sign-on" checked={oidc.enabled} onChange={(enabled) => setOidc({ enabled })} />
          <Field label="Issuer" help={`Authentik: https://auth.example.com/application/o/<application slug>/${lockedNote("SAMH_OIDC_ISSUER")}`}>
            <input value={oidc.issuer} onChange={(e) => setOidc({ issuer: e.target.value })} placeholder="https://auth.example.com/application/o/health/" />
          </Field>
          <div className="two-col">
            <Field label="Client ID" help={lockedNote("SAMH_OIDC_CLIENT_ID") || undefined}><input value={oidc.clientId} onChange={(e) => setOidc({ clientId: e.target.value })} /></Field>
            <Field label="Client secret" help={initial.oidcClientSecretSet ? "Saved. Leave empty to keep it." : "Not set."}>
              <input type="password" autoComplete="new-password" value={secret} onChange={(e) => setSecret(e.target.value)} />
            </Field>
          </div>
          <div className="two-col">
            <Field label="Button label"><input value={oidc.buttonLabel} onChange={(e) => setOidc({ buttonLabel: e.target.value })} /></Field>
            <Field label="Scopes"><input value={oidc.scopes} onChange={(e) => setOidc({ scopes: e.target.value })} /></Field>
          </div>
          <div className="two-col">
            <Field label="Group allowed to sign in" help="Blank: anyone the provider lets through."><input value={oidc.userGroup} onChange={(e) => setOidc({ userGroup: e.target.value })} placeholder="health-users" /></Field>
            <Field label="Admin group" help="Members are admins; everyone else is a user. Blank: set roles here."><input value={oidc.adminGroup} onChange={(e) => setOidc({ adminGroup: e.target.value })} placeholder="health-admins" /></Field>
          </div>
          <div className="two-col">
            <Field label="Username claim"><input value={oidc.usernameClaim} onChange={(e) => setOidc({ usernameClaim: e.target.value })} /></Field>
            <Field label="Groups claim"><input value={oidc.groupsClaim} onChange={(e) => setOidc({ groupsClaim: e.target.value })} /></Field>
          </div>
          <Toggle label="Make an account on first sign-in" help="Off: an admin adds people first." checked={oidc.autoCreateUsers} onChange={(autoCreateUsers) => setOidc({ autoCreateUsers })} />
          {testResult && <div className={`notice ${testResult.ok ? "notice-ok" : "notice-error"}`}>{testResult.message}</div>}
          <div className="button-row">
            <Button busy={testing} disabled={!oidc.issuer} onClick={async () => {
              setTesting(true);
              try { setTestResult(await api.testOidc(oidc)); } catch (e) { errorToast(e); }
              setTesting(false);
            }}>Check the issuer</Button>
          </div>
        </div>
      </section>

      <RecordsAdmin initial={initial} records={settings.records} onChange={(records) => setSettings({ ...settings, records })}
        secrets={recordSecrets} onSecrets={setRecordSecrets} />

      <div className="save-bar">
        <span className="muted">Server {initial.version}</span>
        <Button variant="primary" busy={busy} onClick={save}>Save server settings</Button>
      </div>
    </>
  );
}

/** Mail for the weekly digest: the server's SMTP account. The password is kept sealed on the server. */
function MailSettings() {
  const { data, error, loading, setData } = useLoad(() => api.adminSmtp(), []);
  const [smtp, setSmtp] = useState<SmtpSettings | null>(null);
  const [password, setPassword] = useState("");
  const [to, setTo] = useState("");
  const [busy, setBusy] = useState(false);
  useEffect(() => { if (data) setSmtp(data.settings); }, [data]);
  if (loading && !data) return <Spinner />;
  if (error) return <div className="notice notice-error">{error}</div>;
  if (!smtp) return null;
  const save = async () => {
    setBusy(true);
    try {
      const saved = await api.saveAdminSmtp(smtp, password || undefined);
      setData(saved);
      setPassword("");
      toast("Mail settings saved");
    } catch (e) { errorToast(e); }
    setBusy(false);
  };
  return (
    <div className="form-stack">
      <p className="muted">So people can have their weekly digest emailed. Any SMTP account works: your email provider's, or a service like Mailgun or Postmark.</p>
      <Toggle label="Send email" checked={smtp.enabled} onChange={(enabled) => setSmtp({ ...smtp, enabled })} />
      {smtp.enabled && (
        <>
          <div className="two-col">
            <Field label="Server"><input value={smtp.host} onChange={(e) => setSmtp({ ...smtp, host: e.target.value.trim() })} placeholder="smtp.example.com" autoCapitalize="none" /></Field>
            <div className="pair">
              <Field label="Port"><input inputMode="numeric" value={smtp.port} onChange={(e) => setSmtp({ ...smtp, port: Number(e.target.value) || 587 })} /></Field>
              <Field label="Security">
                <select value={smtp.security} onChange={(e) => setSmtp({ ...smtp, security: e.target.value as SmtpSettings["security"], port: e.target.value === "TLS" ? 465 : e.target.value === "STARTTLS" ? 587 : smtp.port })}>
                  <option value="STARTTLS">STARTTLS</option><option value="TLS">TLS</option><option value="NONE">None</option>
                </select>
              </Field>
            </div>
          </div>
          <div className="two-col">
            <Field label="Username"><input value={smtp.username} onChange={(e) => setSmtp({ ...smtp, username: e.target.value })} autoComplete="off" autoCapitalize="none" /></Field>
            <Field label="Password" help={data?.passwordSet ? "Set. Leave empty to keep it." : "Kept encrypted on the server."}>
              <input type="password" value={password} onChange={(e) => setPassword(e.target.value)} autoComplete="new-password" placeholder={data?.passwordSet ? "••••••••" : ""} />
            </Field>
          </div>
          <Field label="From" help="The sender people see, e.g. SuperAwesomeMagicalHealth <health@example.com>"><input value={smtp.from} onChange={(e) => setSmtp({ ...smtp, from: e.target.value })} /></Field>
        </>
      )}
      <div className="button-row">
        <Button variant="primary" busy={busy} onClick={save}>Save mail settings</Button>
      </div>
      {smtp.enabled && data?.settings.enabled && (
        <form className="inline-form" onSubmit={async (e) => {
          e.preventDefault();
          try { await api.testAdminSmtp(to.trim()); toast(`Test email sent to ${to.trim()}`); } catch (err) { errorToast(err); }
        }}>
          <Field label="Send a test to"><input type="email" value={to} onChange={(e) => setTo(e.target.value)} placeholder="you@example.com" /></Field>
          <Button type="submit" disabled={!to.trim()}>Send a test</Button>
        </form>
      )}
    </div>
  );
}

const HTTPS_CHOICES: { value: HttpsOnly; label: string }[] = [
  { value: "OFF", label: "Off" },
  { value: "WARN", label: "Warn" },
  { value: "ON", label: "On" },
];

const HTTPS_HELP: Record<HttpsOnly, string> = {
  OFF: "Plain HTTP is answered as it comes.",
  WARN: "Plain HTTP is still answered, and noted here, so you can see whether anything still uses it before turning it on.",
  ON: "Plain HTTP is sent to the https address, or refused. Nothing travels unencrypted.",
};

/** The longest automatic sign-out anyone may choose (Off isn't a maximum). */
const MAX_IDLE: IdleSignOut[] = ["MINUTES_15", "HOUR_1", "HOURS_8", "DAY_1", "WEEK_1"];

/**
 * Admin › Server, its Signing in part: require two-factor for everyone with a password, the longest
 * automatic sign-out, and HTTPS only (Off, Warn, On), with how plain HTTP has been lately. Saved
 * with the rest of the server's settings.
 */
function SigningIn({ initial, settings, onChange, refused, lockedNote }: {
  initial: AdminSettings; settings: ServerSettings; onChange: (change: Partial<ServerSettings>) => void; refused: string | null; lockedNote: (key: string) => string;
}) {
  const https = settings.httpsOnly ?? "WARN";
  const plain = plainHttpLine(initial.plainHttp, Date.now(), dayZone());
  const saved = initial.settings.httpsOnly ?? "WARN";
  return (
    <div className="signing-in" id="signing-in">
      <h3>Signing in</h3>
      <div className="form-stack">
        {settings.requireTwoFactor !== undefined && (
          <Toggle label="Require two-factor for everyone with a password" checked={!!settings.requireTwoFactor} onChange={(requireTwoFactor) => onChange({ requireTwoFactor })}
            help="Anyone without it sets it up the next time they sign in, before anything else opens. Single sign-on relies on its own provider. Sign-ins from before keep working." />
        )}
        <Field label="Maximum automatic sign-out" help="The longest a browser can sit unused before signing in again. People can choose shorter in Settings › Security.">
          <select value={settings.maxIdleSignOut ?? ""} onChange={(e) => onChange({ maxIdleSignOut: (e.target.value || null) as IdleSignOut | null })}>
            <option value="">No limit</option>
            {MAX_IDLE.map((c) => <option key={c} value={c}>{IDLE_SIGN_OUT_LABELS[c]}</option>)}
          </select>
        </Field>
        <div className="field">
          <span className="field-label">HTTPS only</span>
          <Segmented label="HTTPS only" value={https} onChange={(httpsOnly) => onChange({ httpsOnly })} options={HTTPS_CHOICES} />
          <span className="field-help">{HTTPS_HELP[https]}{lockedNote("SAMH_HTTPS_ONLY")}</span>
        </div>
        {refused && <div className="notice notice-error" role="alert">{refused}</div>}
        {!refused && https === "ON" && saved !== "ON" && initial.requestOverHttps === false && (
          <div className="notice notice-warn">This page reached the server over plain HTTP, so saving On from here would lock you out. Open Admin over https first.</div>
        )}
        {initial.allowHttpForDevelopment && <p className="notice notice-warn">SAMH_ALLOW_HTTP is on: plain HTTP is taken from anywhere. For development and tests only.</p>}
        {plain && (
          <div className="https-status">
            <p className="muted small">{plain.line}</p>
            {plain.ready && https !== "ON" && <p className="tone-chip tone-good https-ready">Ready to turn on: a day has passed with none</p>}
          </div>
        )}
        {https === "ON" && settings.plainHttpOnHomeNetwork !== undefined && (
          <Toggle label="Take plain HTTP from home-network addresses" checked={!!settings.plainHttpOnHomeNetwork} onChange={(plainHttpOnHomeNetwork) => onChange({ plainHttpOnHomeNetwork })}
            help={<>{initial.plainHttpRisk ?? "Anyone on your home network could read what these requests carry."}{lockedNote("SAMH_HTTP_ON_HOME_NETWORK")}</>} />
        )}
      </div>
    </div>
  );
}
