import { useEffect, useRef, useState, type ReactNode } from "react";
import { Link, useLocation, useNavigate } from "react-router-dom";
import {
  ArrowDown, ArrowUp, ChevronRight, CirclePause, ClipboardList, FlaskConical, HeartPulse, Hospital, Lock, LogIn, Pill, Receipt, RefreshCw, Search, ShieldAlert,
  Stethoscope, Syringe, Trash2, TriangleAlert, Unplug, X,
} from "lucide-react";
import { api } from "../lib/api";
import { dayZone } from "../lib/format";
import { NAMES } from "../lib/nav";
import {
  CONNECTIONS_SECTION, INSURER_SIGN_IN, KIND_ORDER, KIND_SECTION, canConnect, claimsCount, connectionPaused, countLine, draftMedication, flagWord, groupByKind,
  isDisconnected, isInsurer, itemLine, keepsText, reconnect, returnFrom, updatedText,
} from "../lib/records";
import { useSession } from "../lib/session";
import { RECORD_KINDS, RECORD_PROVIDERS, layoutKey } from "../lib/types";
import type { HealthRecords, Medication, RecordConnect, RecordConnection, RecordFlag, RecordItem, RecordKind, RecordOrganization } from "../lib/types";
import { useArrange, type Section } from "../components/Arrange";
import { Button, Card, Empty, ErrorNotice, IconButton, Modal, PageHeader, Spinner, errorToast, toast, useLoad } from "../components/ui";
import { useModules } from "../App";
import { MedDialog } from "./Meds";
import "./records.css";

/*
 * You › Medical records (/api/records): a hospital, clinic or practice's own record of the person,
 * read from its patient portal (Epic's MyChart, athenahealth), and the person's health insurer
 * (Anthem), whose claims show in Care › Claims. Connecting sends the browser to the
 * portal's own sign-in; the portal sends it back here with ?connected= or ?error=. Then each
 * portal is a card (when it was last brought up to date, what it brought), and the record follows a
 * kind at a time. Arranged under web.records. Only ever the person's own: never shared.
 */

const KIND_ICONS: Record<RecordKind, ReactNode> = {
  LAB: <FlaskConical size={18} />, VITAL: <HeartPulse size={18} />, MEDICATION: <Pill size={18} />, CONDITION: <Stethoscope size={18} />,
  ALLERGY: <ShieldAlert size={18} />, IMMUNIZATION: <Syringe size={18} />, PROCEDURE: <ClipboardList size={18} />,
};

/** How many rows a kind shows before "Show all". */
const FIRST_ROWS = 8;

export function Records() {
  const user = useSession((s) => s.user)!;
  const location = useLocation();
  const navigate = useNavigate();
  const records = useLoad(() => api.records(), []);
  const items = useLoad(() => api.recordItems(), []);
  const [portalError, setPortalError] = useState<string | null>(null);
  const [now, setNow] = useState(() => Date.now());
  const reload = () => { records.reload(); items.reload(); setNow(Date.now()); };

  // Back from the portal: tidy the address (so a reload doesn't do it twice), confirm the sign-in
  // with the server where it asks, then say how it went and bring the page up to date.
  const handled = useRef(false);
  useEffect(() => {
    if (handled.current) return;
    const back = returnFrom(location.search);
    if (!back.connected && !back.error && !back.confirm) return;
    handled.current = true;
    navigate(`${location.pathname}${back.rest}${location.hash}`, { replace: true });
    if (back.error) setPortalError(back.error);
    else if (back.connected) { toast("Connected"); reload(); }
    else if (back.confirm) {
      api.confirmRecords(back.confirm).then(
        () => { toast("Connected"); reload(); },
        (e) => setPortalError(e instanceof Error ? e.message : "Couldn't finish connecting. Try again."),
      );
    }
  }, [location, navigate]);

  const data = records.data;
  const connected = (data?.connections.length ?? 0) > 0;
  const grouped = groupByKind(items.data ?? []);
  const sections: Section[] = [
    { id: CONNECTIONS_SECTION, label: "Your portals", node: data && <Connections records={data} now={now} onChanged={reload} /> },
    ...KIND_ORDER.map((kind): Section => ({
      id: KIND_SECTION[kind], label: RECORD_KINDS[kind], when: connected,
      node: (grouped[kind]?.length ?? 0) > 0 && <KindCard kind={kind} items={grouped[kind]!} />,
    })),
  ];
  const arranged = useArrange(layoutKey("records"), NAMES.records, sections);
  const ready = !!data && data.providers.length > 0;

  return (
    <div className="page records-page">
      <PageHeader title={NAMES.records} subtitle="From your hospital, practice or insurer, through its own sign-in" actions={ready ? arranged.button : null} />
      {portalError && (
        <div className="notice notice-error notice-row" role="alert">
          <span>{portalError}</span>
          <IconButton label="Dismiss" onClick={() => setPortalError(null)}><X size={18} /></IconButton>
        </div>
      )}
      {records.error && <ErrorNotice message={records.error} onRetry={reload} />}
      {records.loading && !data && <Spinner />}
      {data && data.providers.length === 0 && <NotSetUp admin={user.role === "ADMIN"} />}
      {ready && (
        <>
          {data.paused && data.providers.some((p) => !isInsurer(p)) && (
            <p className="paused-note records-paused">
              <CirclePause size={16} aria-hidden="true" />
              <span>Paused in <Link to="/settings#privacy">{NAMES.privacy}</Link>. Nothing is brought in until you turn it back on.</span>
            </p>
          )}
          {data.insurerPaused && data.providers.some(isInsurer) && (
            <p className="paused-note records-paused">
              <CirclePause size={16} aria-hidden="true" />
              <span>Your insurer is paused in <Link to="/settings#privacy">{NAMES.privacy}</Link>. Nothing is brought in from it until you turn it back on.</span>
            </p>
          )}
          {items.error && connected && <ErrorNotice message={items.error} onRetry={items.reload} />}
          {arranged.render("grid grid-2 records-sections")}
        </>
      )}
    </div>
  );
}

/** The server can't connect anywhere yet: its admin sets the systems up first. */
function NotSetUp({ admin }: { admin: boolean }) {
  return (
    <Card className="records-calm">
      <Empty icon={<Hospital />} title="Not set up on this server yet">
        {admin
          ? <>Set up medical records in <Link to="/admin#records">Admin</Link> first: the app you register with Epic, athenahealth or Anthem.</>
          : "Your server's admin hasn't set this up yet."}
      </Empty>
    </Card>
  );
}

/** Searching for a hospital, clinic or practice, or choosing the insurer, and connecting to its sign-in. */
function ConnectCard({ first, athena }: { first: boolean; athena: boolean }) {
  const [query, setQuery] = useState("");
  const [results, setResults] = useState<RecordOrganization[] | null>(null);
  const [busy, setBusy] = useState(false);
  const [going, setGoing] = useState<string | null>(null);
  useEffect(() => {
    // Epic's organizations need a word or two; athenahealth's and the insurer's entries come without (when they're set up).
    const q = query.trim().length < 2 ? "" : query.trim();
    if (!q && !athena) { setResults(null); setBusy(false); return; }
    let cancelled = false;
    setBusy(true);
    const timer = setTimeout(() => {
      api.recordOrganizations(q)
        .then((r) => { if (!cancelled) setResults(r); }, (e) => { if (!cancelled) errorToast(e); })
        .finally(() => { if (!cancelled) setBusy(false); });
    }, q ? 300 : 0);
    return () => { cancelled = true; clearTimeout(timer); };
  }, [query, athena]);
  const searched = query.trim().length >= 2;

  const connect = async (o: RecordOrganization) => {
    setGoing(o.fhirBaseUrl);
    try {
      const { url } = await api.connectRecords({ organization: o.name, fhirBaseUrl: o.fhirBaseUrl, provider: o.provider });
      window.location.assign(url);
    } catch (e) { errorToast(e); setGoing(null); }
  };

  return (
    <Card title={first ? "Connect your hospital, practice or insurer" : "Connect another"} icon={<Hospital size={18} />} className={`records-connect ${first ? "span-2" : ""}`}>
      <div className="search-box">
        <Search size={20} aria-hidden="true" />
        <input value={query} onChange={(e) => setQuery(e.target.value)} placeholder="Your hospital or health system" aria-label="Search for your hospital, health system or insurer" autoComplete="off" />
        {busy && <Spinner size={18} />}
      </div>
      {!searched && <p className="muted small records-hint">Search by its name, like Mass General Brigham.</p>}
      <p className="records-promise"><Lock size={14} aria-hidden="true" /><span>You'll sign in on its own page. What it sends comes straight to this server; nothing else sees it.</span></p>
      {results && (
        results.length === 0 ? (searched && <p className="muted small">Nothing by that name. Try the health system's name, like the one on your bills.</p>) : (
          <ul className="rows records-results">
            {results.map((o) => (
              <li key={`${o.provider}-${o.fhirBaseUrl}`}>
                <button type="button" className="row" disabled={going != null} onClick={() => void connect(o)}>
                  <div className="row-icon">{isInsurer(o.provider) ? <Receipt size={18} /> : <Hospital size={18} />}</div>
                  <div className="row-main">
                    <div className="row-title">{o.name}</div>
                    <div className="row-sub">{isInsurer(o.provider) ? "Your insurer · claims and your plan" : RECORD_PROVIDERS[o.provider]}</div>
                  </div>
                  {going === o.fhirBaseUrl ? <Spinner size={18} /> : <span className="records-go">Connect</span>}
                </button>
              </li>
            ))}
          </ul>
        )
      )}
    </Card>
  );
}

/** Each connected portal and insurer, as a card, and the way to connect one (another). */
function Connections({ records, now, onChanged }: { records: HealthRecords; now: number; onChanged: () => void }) {
  const connections = records.connections;
  const open = canConnect(records);
  if (connections.length === 0 && !open) return null;
  // Entries that come without searching: athenahealth's, and the insurer's (while they aren't paused).
  const listed = (records.providers.includes("ATHENA") && !records.paused) || (records.providers.some(isInsurer) && !records.insurerPaused);
  return (
    <section className="block span-2 records-connections" aria-label="Your portals">
      <div className="grid grid-2">
        {connections.map((c) => <ConnectionCard key={c.id} c={c} paused={connectionPaused(c, records)} now={now} onChanged={onChanged} />)}
        {open && <ConnectCard first={connections.length === 0} athena={listed} />}
      </div>
    </section>
  );
}

function ConnectionCard({ c, paused, now, onChanged }: { c: RecordConnection; paused: boolean; now: number; onChanged: () => void }) {
  const insurer = isInsurer(c.provider);
  const [syncing, setSyncing] = useState(false);
  const [signingIn, setSigningIn] = useState(false);
  const [disconnecting, setDisconnecting] = useState(false);
  const [removing, setRemoving] = useState(false);
  const counts = insurer ? claimsCount(c) : countLine(c.counts);
  // Disconnected but kept: it can be connected again (the same one comes back), or removed with all it brought.
  const gone = isDisconnected(c);
  const update = async () => {
    setSyncing(true);
    try { await api.syncRecords(c.id); toast(`${c.organization}: up to date`); onChanged(); } catch (e) { errorToast(e); }
    setSyncing(false);
  };
  const signIn = async (connect: RecordConnect) => {
    setSigningIn(true);
    try { window.location.assign((await api.connectRecords(connect)).url); } catch (e) { errorToast(e); setSigningIn(false); }
  };
  return (
    <article className="panel-card records-connection">
      <div className="records-connection-head">
        <div className="row-icon">{insurer ? <Receipt size={18} /> : <Hospital size={18} />}</div>
        <div className="row-main">
          <h3 className="records-org">{c.organization}</h3>
          <div className="row-sub">{insurer ? "Your insurer" : RECORD_PROVIDERS[c.provider]}</div>
        </div>
      </div>
      <p className="records-when">{gone ? updatedText(c, now, dayZone()) : `${updatedText(c, now, dayZone())} · ${keepsText(c)}`}</p>
      {insurer && !gone && <p className="muted small records-renew">{INSURER_SIGN_IN}. When it's time, this card says so.</p>}
      {c.problem && (
        <div className={`notice records-problem ${gone ? "is-gone" : "notice-warn"}`}>
          {gone ? <Unplug size={16} aria-hidden="true" /> : <TriangleAlert size={16} aria-hidden="true" />}<span>{c.problem}</span>
        </div>
      )}
      {counts && <p className="muted small">{counts}</p>}
      {insurer && <Link to="/claims" className="records-claims-link">See your claims <ChevronRight size={16} aria-hidden="true" /></Link>}
      {gone ? (
        <div className="button-row">
          <Button variant="primary" busy={signingIn} disabled={paused} onClick={() => void signIn(reconnect(c))}><LogIn size={16} /> Connect again</Button>
          <Button variant="ghost" onClick={() => setRemoving(true)}><Trash2 size={16} /> Remove</Button>
        </div>
      ) : (
      <div className="button-row">
        {c.keepsUpdating && <Button busy={syncing} disabled={paused} onClick={() => void update()}><RefreshCw size={16} /> Update now</Button>}
        {(!c.keepsUpdating || c.problem) && (
          <Button variant={c.keepsUpdating ? "tonal" : "primary"} busy={signingIn} disabled={paused} onClick={() => void signIn(reconnect(c))}><LogIn size={16} /> Sign in again</Button>
        )}
        <Button variant="ghost" onClick={() => setDisconnecting(true)}><Unplug size={16} /> Disconnect</Button>
      </div>
      )}
      {removing && <RemoveDialog c={c} counts={counts} onClose={() => setRemoving(false)} onDone={onChanged} />}
      {disconnecting && <DisconnectDialog c={c} counts={counts} onClose={() => setDisconnecting(false)} onDone={onChanged} />}
    </article>
  );
}

/** Disconnecting forgets the portal's access; what it brought in goes too, unless the person keeps it. */
function DisconnectDialog({ c, counts, onClose, onDone }: { c: RecordConnection; counts: string | null; onClose: () => void; onDone: () => void }) {
  const [keep, setKeep] = useState(false);
  const [busy, setBusy] = useState(false);
  const go = async () => {
    setBusy(true);
    try {
      await api.disconnectRecords(c.id, keep);
      toast(keep ? `Disconnected ${c.organization}; what it brought in is kept` : `Disconnected ${c.organization}`);
      onDone();
      onClose();
    } catch (e) { errorToast(e); setBusy(false); }
  };
  return (
    <Modal title={`Disconnect ${c.organization}?`} onClose={onClose}
      footer={<><Button variant="ghost" onClick={onClose}>Cancel</Button><Button variant="danger" busy={busy} onClick={() => void go()}>Disconnect</Button></>}>
      <p>This server forgets its access, and nothing more is brought in from it. You can connect again any time.</p>
      <div className="records-choices" role="radiogroup" aria-label="What it brought in">
        <label className="records-choice">
          <input type="radio" name="keep" checked={!keep} onChange={() => setKeep(false)} />
          <span><strong>Remove what it brought in</strong><span className="muted small">{isInsurer(c.provider) ? `${counts ? `${counts} and` : "Its claims and"} your plan's details` : counts ? `${counts}, lab results in Medications too` : "Anything it brought in, lab results in Medications too"}</span></span>
        </label>
        <label className="records-choice">
          <input type="radio" name="keep" checked={keep} onChange={() => setKeep(true)} />
          <span><strong>Keep it here</strong><span className="muted small">It stays, as it was when you disconnected</span></span>
        </label>
      </div>
    </Modal>
  );
}

/** Removing a disconnected portal, and everything it brought in. */
function RemoveDialog({ c, counts, onClose, onDone }: { c: RecordConnection; counts: string | null; onClose: () => void; onDone: () => void }) {
  const [busy, setBusy] = useState(false);
  const go = async () => {
    setBusy(true);
    try {
      await api.disconnectRecords(c.id, false);
      toast(`Removed ${c.organization}`);
      onDone();
      onClose();
    } catch (e) { errorToast(e); setBusy(false); }
  };
  return (
    <Modal title={`Remove ${c.organization}?`} onClose={onClose}
      footer={<><Button variant="ghost" onClick={onClose}>Cancel</Button><Button variant="danger" busy={busy} onClick={() => void go()}>Remove</Button></>}>
      <p>{isInsurer(c.provider) ? `What it brought in goes too: ${counts ?? "its claims"} and your plan's details.` : counts ? `What it brought in goes too: ${counts}, and its lab results in Medications.` : "What it brought in goes too, lab results in Medications included."}</p>
    </Modal>
  );
}

/** One kind of the record, newest first: a lab's flag in words, a medication's way into Medications. */
function KindCard({ kind, items }: { kind: RecordKind; items: RecordItem[] }) {
  const [all, setAll] = useState(false);
  const [adding, setAdding] = useState<Medication | null>(null);
  const medsOn = useModules().includes("MEDICATIONS");
  const meds = useLoad(() => (kind === "MEDICATION" && medsOn ? api.meds(true) : Promise.resolve([] as Medication[])), [kind, medsOn]);
  const mine = new Set((meds.data ?? []).map((m) => m.name.trim().toLowerCase()));
  const shown = all ? items : items.slice(0, FIRST_ROWS);
  return (
    <Card title={RECORD_KINDS[kind]} icon={KIND_ICONS[kind]} className="records-kind" id={`records-${KIND_SECTION[kind]}`}
      action={<span className="muted small">{items.length}</span>}>
      <ul className="rows">
        {shown.map((item) => {
          const med = kind === "MEDICATION" && medsOn ? item.medication : undefined;
          const have = med && mine.has(med.name.trim().toLowerCase());
          return (
            <li key={item.id} className="row records-row">
              <div className="row-main">
                <div className="row-title">{item.title}</div>
                {itemLine(item) && <div className="row-sub">{itemLine(item)}</div>}
                {med && (have
                  ? <div className="row-sub">In your medications</div>
                  : <button type="button" className="link-btn row-link" onClick={() => setAdding(draftMedication(med))}><Pill size={14} aria-hidden="true" /> Add to my medications</button>)}
              </div>
              {item.flag && <Flag flag={item.flag} />}
            </li>
          );
        })}
      </ul>
      {items.length > FIRST_ROWS && (
        <button type="button" className="link-btn records-more" onClick={() => setAll(!all)}>{all ? "Show fewer" : `Show all ${items.length}`}</button>
      )}
      {adding && <MedDialog med={adding} onClose={() => setAdding(null)} onSaved={meds.reload} />}
    </Card>
  );
}

/** A lab's flag: a word first, with an arrow, never colour alone. */
function Flag({ flag }: { flag: RecordFlag }) {
  const Icon = flag === "HIGH" ? ArrowUp : flag === "LOW" ? ArrowDown : TriangleAlert;
  return <span className="tone-chip tone-warn records-flag"><Icon size={14} aria-hidden="true" />{flagWord(flag)}</span>;
}
