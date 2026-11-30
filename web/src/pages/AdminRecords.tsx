import { useEffect, useState } from "react";
import { Copy } from "lucide-react";
import type { AdminSettings, ClientAuth, PortalApp, RecordKeyInfo, RecordPreset, RecordProvider, RecordsSettings } from "../lib/types";
import { api } from "../lib/api";
import { Button, Field, Segmented, Toggle, errorToast, toast } from "../components/ui";
import { useHashScroll } from "../components/Arrange";

/*
 * Admin › Medical records: the app this server registered with each health record system, so people
 * can connect their own patient portals (You › Medical records). One row per system: on or off, its
 * client ID, and how this server proves it's that app. Epic offers this server's key (recommended:
 * the JWK Set URL to paste into open.epic, and "Make a new key") or a client secret; athenahealth, a
 * client secret; Anthem (an insurer, for claims), its key or a secret, and which of its addresses
 * (production or the sandbox, AdminSettings.recordPresets). A secret is write-only: "Saved", with
 * Change and Remove. The redirect URI to register is shown once, at the top (and in Anthem's row,
 * with the JWK Set URL, for its own form). Saved with the rest of the server's settings; the
 * secrets go apart, as recordSecrets. A new key is made at once (it isn't a setting).
 */

export type RecordSecrets = Partial<Record<RecordProvider, string>>;

const OFF: PortalApp = { enabled: false, clientId: "" };
// Anthem is left out until it's set (a server from before it has none).
const NONE: RecordsSettings = { epic: OFF, athena: OFF };

type SystemKey = "epic" | "athena" | "anthem";
const SYSTEMS: { id: RecordProvider; key: SystemKey; label: string; help: string }[] = [
  { id: "EPIC", key: "epic", label: "Epic (MyChart)", help: "Hospitals and health systems on Epic, like Mass General Brigham" },
  { id: "ATHENA", key: "athena", label: "athenahealth", help: "Practices on athenahealth, where people choose theirs as they sign in" },
  { id: "ANTHEM", key: "anthem", label: "Anthem", help: "Claims and plan details for Anthem Blue Cross and Blue Shield members, shown in Care › Claims" },
];

/** The systems that take this server's key (private_key_jwt). */
const TAKES_KEY: RecordProvider[] = ["EPIC", "ANTHEM"];

const day = (ms: number) => new Date(ms).toLocaleDateString(undefined, { day: "numeric", month: "short", year: "numeric" });

export function RecordsAdmin({ initial, records, onChange, secrets, onSecrets }: {
  initial: AdminSettings;
  records: RecordsSettings | undefined;
  onChange: (records: RecordsSettings) => void;
  /** Secrets to save: a new one, or "" to remove the saved one; one left out is kept. */
  secrets: RecordSecrets;
  onSecrets: (secrets: RecordSecrets) => void;
}) {
  // Admin › Medical records from You › Medical records lands here (/admin#records).
  useHashScroll(true);
  const now = { ...NONE, ...records };
  const saved = new Set(initial.recordSecretsSet ?? []);
  const redirect = initial.recordsRedirectUri ?? "";
  const presets = (initial.recordPresets ?? []).filter((p) => p.provider === "ANTHEM");
  // Anthem's row, once the server knows it (it sends its addresses, or its settings).
  const systems = SYSTEMS.filter((s) => s.id !== "ANTHEM" || presets.length > 0 || records?.anthem !== undefined);
  const setApp = (key: SystemKey, change: Partial<PortalApp>) => onChange({ ...now, [key]: { ...(now[key] ?? OFF), ...change } });
  const setSecret = (id: RecordProvider, value: string | undefined) => {
    const next = { ...secrets };
    if (value === undefined) delete next[id]; else next[id] = value;
    onSecrets(next);
  };
  return (
    <section className="panel" id="records" aria-labelledby="records-admin">
      <h2 id="records-admin">Medical records</h2>
      <p className="muted">So people can connect their hospital, practice or insurer and see their own record and claims here. Register an app with each system once; nothing is ever written back.</p>
      {redirect && <CopyRow label="Redirect URI" value={redirect} />}
      <div className="records-admin-list">
        {systems.map((s) => {
          const app = now[s.key] ?? OFF;
          return (
            <SystemRow key={s.id} system={s} app={app} saved={saved.has(s.id)} secret={secrets[s.id]} loaded={initial} presets={presets}
              onApp={(change) => {
                // Turned on for the first time: this server's key, where the system takes one; Anthem's production address.
                const fresh = change.enabled && !app.clientId && !saved.has(s.id);
                const key = fresh && TAKES_KEY.includes(s.id) ? { auth: "KEY" as ClientAuth } : {};
                const address = change.enabled && s.id === "ANTHEM" && !app.fhirBaseUrl && presets[0] ? { fhirBaseUrl: presets[0].fhirBaseUrl } : {};
                setApp(s.key, { ...change, ...key, ...address });
              }}
              onSecret={(v) => setSecret(s.id, v)} />
          );
        })}
      </div>
    </section>
  );
}

function CopyRow({ label, value }: { label: string; value: string }) {
  return (
    <div className="copy-row" aria-label={label}>
      <code>{value}</code>
      <Button variant="ghost" onClick={() => { void navigator.clipboard?.writeText(value); toast("Copied"); }}><Copy size={16} /> Copy</Button>
    </div>
  );
}

function SystemRow({ system, app, saved, secret, loaded, presets, onApp, onSecret }: {
  system: (typeof SYSTEMS)[number]; app: PortalApp; saved: boolean; secret: string | undefined; loaded: AdminSettings; presets: RecordPreset[];
  onApp: (change: Partial<PortalApp>) => void; onSecret: (value: string | undefined) => void;
}) {
  const epic = system.id === "EPIC";
  if (system.id === "ANTHEM") return <AnthemRow system={system} app={app} saved={saved} secret={secret} loaded={loaded} presets={presets} onApp={onApp} onSecret={onSecret} />;
  const method: ClientAuth = epic ? app.auth ?? "SECRET" : "SECRET";
  const clientId = (
    <Field label="Client ID">
      <input value={app.clientId} onChange={(e) => onApp({ clientId: e.target.value.trim() })} autoComplete="off" autoCapitalize="none" spellCheck={false} />
    </Field>
  );
  const secretField = <SecretField label={system.label} saved={saved} secret={secret} loaded={loaded} onSecret={onSecret} />;
  return (
    <div className="records-admin-row">
      <Toggle label={system.label} help={system.help} checked={app.enabled} onChange={(enabled) => onApp({ enabled })} />
      {app.enabled && (epic ? (
        <>
          <div className="two-col">
            {clientId}
            <div className="field">
              <span className="field-label">How this server proves it's your app</span>
              <Segmented label="How this server proves it's your app" value={method} onChange={(auth) => onApp({ auth })} options={[
                { value: "KEY", label: "Key (recommended)" },
                { value: "SECRET", label: "Secret" },
              ]} />
            </div>
          </div>
          {method === "KEY" ? <KeyPanel loaded={loaded} /> : secretField}
        </>
      ) : (
        <div className="two-col">{clientId}{secretField}</div>
      ))}
      <details className="records-howto">
        <summary>How to get these</summary>
        {epic ? (
          <ol>
            <li>At <strong>fhir.epic.com</strong>, sign in and open <strong>Build Apps</strong>, then create an app.</li>
            <li>Audience: <strong>Patients</strong>. Choose the R4 read APIs for Patient, Observation (labs and vital signs), MedicationRequest, Condition, AllergyIntolerance, Immunization and Procedure.</li>
            <li>Add the redirect URI above. For lasting access, make it a confidential client with refresh tokens, and give it this server's JWK Set URL (or a client secret, then put it here).</li>
            <li>Mark it ready for production. Epic passes it on to its organizations, which can take a few days; activate it for each one in <strong>Review &amp; Manage Downloads</strong>.</li>
          </ol>
        ) : (
          <ol>
            <li>In <strong>athenahealth's developer portal</strong>, create a patient-facing app for the certified FHIR APIs (R4).</li>
            <li>Add the redirect URI above, and copy its client ID here; its secret too, for lasting access.</li>
          </ol>
        )}
      </details>
    </div>
  );
}

/** This server's key: the JWK Set URL to give Epic, when the key was made, and "Make a new key". */
function KeyPanel({ loaded }: { loaded: AdminSettings }) {
  const [keys, setKeys] = useState<RecordKeyInfo[]>(loaded.recordKeys ?? []);
  const [busy, setBusy] = useState(false);
  useEffect(() => setKeys(loaded.recordKeys ?? []), [loaded]);
  const current = keys.find((k) => k.current);
  const before = keys.find((k) => !k.current && k.publishedUntil);
  const url = loaded.recordsJwksUrl ?? "";
  const testUrl = loaded.recordsTestJwksUrl ?? "";
  const makeKey = async () => {
    if (!confirm("Make a new key? This server signs with it from now on. The one before stays listed for 30 days, so hospitals pick up the new one.")) return;
    setBusy(true);
    try {
      setKeys(await api.newRecordKey());
      toast("New key made");
    } catch (e) { errorToast(e); }
    setBusy(false);
  };
  return (
    <div className="records-key">
      <span className="field-label">Production JWK Set URL</span>
      <CopyRow label="Production JWK Set URL" value={url} />
      <span className="field-help">In open.epic › Review &amp; Manage Downloads, choose JWK Set URL and paste this under Activate for Production for each hospital (and as the app's Production JWK Set URL).</span>
      {testUrl && <>
        <span className="field-label">Non-production JWK Set URL</span>
        <CopyRow label="Non-production JWK Set URL" value={testUrl} />
        <span className="field-help">Epic wants a different one for its test systems: paste this under Activate for Non-Production (and as the app's Non-Production JWK Set URL).</span>
      </>}
      <div className="secret-state">
        <span className="muted small">
          {current ? `Key made ${day(current.createdAt)}` : "The key is made the first time Epic asks for it."}
          {before?.publishedUntil ? ` · the one before is listed until ${day(before.publishedUntil)}` : ""}
        </span>
        {current && <Button variant="ghost" busy={busy} onClick={makeKey}>Make a new key</Button>}
      </div>
    </div>
  );
}

function SecretField({ label, saved, secret, loaded, onSecret }: {
  label: string; saved: boolean; secret: string | undefined; loaded: AdminSettings; onSecret: (value: string | undefined) => void;
}) {
  const [changing, setChanging] = useState(false);
  const removing = secret === "";
  // Saved (or loaded again): back to "Saved".
  useEffect(() => setChanging(false), [loaded]);
  return (
    <Field label="Client secret" help={removing || (saved && !changing) ? undefined : saved ? "Leave it empty to keep the saved one." : "Optional: with one, records update themselves daily."}>
      {removing ? (
        <div className="secret-state"><span>Removed when you save</span><Button variant="ghost" onClick={() => onSecret(undefined)}>Undo</Button></div>
      ) : saved && !changing ? (
        <div className="secret-state">
          <span className="tone-chip tone-good">Saved</span>
          <Button variant="ghost" onClick={() => setChanging(true)}>Change</Button>
          <Button variant="ghost" onClick={() => onSecret("")}>Remove</Button>
        </div>
      ) : (
        <input type="password" autoComplete="new-password" value={secret ?? ""} placeholder={saved ? "A new secret" : ""}
          aria-label={`${label} client secret`} onChange={(e) => onSecret(e.target.value || undefined)} />
      )}
    </Field>
  );
}

/**
 * Anthem's row: on or off, the client ID, its key or a secret, which address (production, or the
 * sandbox with its test members), and what to give Anthem: the redirect URI and the JWK Set URL.
 */
function AnthemRow({ system, app, saved, secret, loaded, presets, onApp, onSecret }: {
  system: (typeof SYSTEMS)[number]; app: PortalApp; saved: boolean; secret: string | undefined; loaded: AdminSettings; presets: RecordPreset[];
  onApp: (change: Partial<PortalApp>) => void; onSecret: (value: string | undefined) => void;
}) {
  const method: ClientAuth = app.auth ?? "SECRET";
  const chosen = presets.find((p) => p.fhirBaseUrl === app.fhirBaseUrl);
  const redirect = loaded.recordsRedirectUri ?? "";
  const jwks = loaded.recordsJwksUrl ?? "";
  return (
    <div className="records-admin-row">
      <Toggle label={system.label} help={system.help} checked={app.enabled} onChange={(enabled) => onApp({ enabled })} />
      {app.enabled && (
        <>
          <div className="two-col">
            <Field label="Client ID">
              <input value={app.clientId} onChange={(e) => onApp({ clientId: e.target.value.trim() })} autoComplete="off" autoCapitalize="none" spellCheck={false} />
            </Field>
            <div className="field">
              <span className="field-label">How this server proves it's your app</span>
              <Segmented label="How Anthem knows it's your app" value={method} onChange={(auth) => onApp({ auth })} options={[
                { value: "KEY", label: "Key (recommended)" },
                { value: "SECRET", label: "Secret" },
              ]} />
            </div>
          </div>
          {presets.length > 0 && (
            <div className="field">
              <span className="field-label">Which Anthem</span>
              <Segmented label="Which Anthem" value={chosen?.fhirBaseUrl ?? ""} onChange={(fhirBaseUrl) => onApp({ fhirBaseUrl })}
                options={presets.map((p) => ({ value: p.fhirBaseUrl, label: p.label }))} />
              <span className="field-help records-address">{app.fhirBaseUrl || "Choose one"}{chosen ? ` · people see "${chosen.organization}"` : ""}</span>
            </div>
          )}
          {method === "KEY" ? (
            <div className="records-key">
              <span className="field-label">JWK Set URL</span>
              <CopyRow label="JWK Set URL" value={jwks} />
              <span className="field-help">Give Anthem this address for the app's public key (private_key_jwt). No secret is needed.</span>
            </div>
          ) : (
            <SecretField label={system.label} saved={saved} secret={secret} loaded={loaded} onSecret={onSecret} />
          )}
          {redirect && (
            <div className="records-key">
              <span className="field-label">Redirect URI</span>
              <CopyRow label="Redirect URI for Anthem" value={redirect} />
            </div>
          )}
        </>
      )}
      <details className="records-howto">
        <summary>How to get these</summary>
        <ol>
          <li><strong>Sandbox</strong> (test members, to try it first): register yourself in the Elevance Health developer portal (run by CareEvolution), then add an app there with the redirect URI above. Its client ID goes here; choose Sandbox above.</li>
          <li><strong>Production</strong>: ask for access at <strong>anthem.com/developers/request-anthem-io</strong>. It takes a few weeks; questions go to interoperabilityworkgroup@anthem.com.</li>
          <li>Give Anthem the redirect URI, and either this server's JWK Set URL (Key) or ask for a client secret (Secret).</li>
          <li>People then connect in You › Medical records. Anthem asks them to sign in again every 90 days.</li>
        </ol>
      </details>
    </div>
  );
}
