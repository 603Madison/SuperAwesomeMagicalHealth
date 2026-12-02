import { useState } from "react";
import { Link, useNavigate, useParams, useSearchParams } from "react-router-dom";
import { ChevronRight, ClipboardList, Copy, FileText, HelpCircle, Info, Pill, Receipt, ShieldCheck, TriangleAlert } from "lucide-react";
import { api } from "../lib/api";
import { dayZone } from "../lib/format";
import {
  CLAIM_FILTERS, amountRows, claimDay, claimTitle, filterClaims, filterOf, isNewDenial, lineMoney, money, newDenialsText, oweText, pharmacyLine, shortDay, statusChip,
  whatYouCanDo, type ClaimFilter, type ClaimsSection,
} from "../lib/claims";
import { NAMES } from "../lib/nav";
import { ago } from "../lib/records";
import { CLAIM_TYPES, layoutKey, type Claim as ClaimModel, type ClaimsSummary, type CoverageSummary } from "../lib/types";
import { useArrange, type Section } from "../components/Arrange";
import { Button, Card, Empty, ErrorNotice, PageHeader, Segmented, Spinner, errorToast, toast, useLoad } from "../components/ui";
import "./claims.css";

/*
 * Care › Claims (/claims): what the person's health insurer (Anthem, connected in You › Medical
 * records) says about each claim, in plain words and dollars. This year at a glance, every claim
 * of the last two years (All, Denied, Pending), and the plan. A claim's page (/claims/:id) says what
 * was billed and paid, why anything wasn't, and what the person can do about it. Arranged under
 * web.claims. Only ever the person's own: never shared, never offered to the assistant.
 */

const THIS_YEAR = () => new Date().getFullYear();

export function Claims() {
  const [params, setParams] = useSearchParams();
  const filter = filterOf(params.get("show"));
  const summary = useLoad(() => api.claimsSummary(), []);
  const list = useLoad(() => api.claims(730), []);
  const s = summary.data;
  const claims = list.data ?? [];
  const nothing = s && !s.connected && claims.length === 0;
  const setFilter = (f: ClaimFilter) => {
    const next = new URLSearchParams(params);
    if (f === "ALL") next.delete("show"); else next.set("show", f.toLowerCase());
    setParams(next, { replace: true });
  };
  const section = (id: ClaimsSection, label: string, node: React.ReactNode, when?: boolean): Section => ({ id, label, node, when });
  const sections: Section[] = [
    section("year", "This year", s && <YearCard summary={s} />),
    section("list", "Your claims", list.data && <ClaimsList claims={claims} filter={filter} onFilter={setFilter} />),
    section("coverage", "Your plan", s && s.coverage.length > 0 && <CoverageCard coverage={s.coverage} />, (s?.coverage.length ?? 0) > 0),
  ];
  const arranged = useArrange(layoutKey("claims"), NAMES.claims, sections);
  const insurer = s?.coverage[0]?.insurer ?? claims[0]?.insurer;
  const sub = s?.lastSyncAt ? `${insurer ? `From ${insurer} · ` : ""}updated ${ago(s.lastSyncAt, Date.now(), dayZone())}` : insurer ? `From ${insurer}` : "From your health insurer";
  return (
    <div className="page claims-page">
      <PageHeader title={NAMES.claims} subtitle={sub} actions={nothing ? null : arranged.button} />
      {(summary.error || list.error) && <ErrorNotice message={(summary.error ?? list.error)!} onRetry={() => { summary.reload(); list.reload(); }} />}
      {(summary.loading || list.loading) && !(s && list.data) && <Spinner />}
      {nothing ? (
        <Card className="claims-calm">
          <Empty icon={<Receipt />} title="No insurer connected">
            Connect your health insurer in <Link to="/records">{NAMES.records}</Link>, and what it says about each claim shows here.
          </Empty>
        </Card>
      ) : s && list.data && arranged.render("grid grid-2 claims-sections")}
    </div>
  );
}

/** This year at a glance, and the denials that are news. */
function YearCard({ summary }: { summary: ClaimsSummary }) {
  const year = THIS_YEAR();
  return (
    <Card title={`${summary.year} so far`} icon={<Receipt size={18} />} className="claims-year">
      <div className="claims-stats">
        <div className="stat"><div className="stat-label">Billed</div><div className="stat-value">{money(summary.billedCents)}</div></div>
        <div className="stat"><div className="stat-label">Your plan paid</div><div className="stat-value">{money(summary.planPaidCents)}</div></div>
        <div className="stat"><div className="stat-label">You owed</div><div className="stat-value is-owe">{money(summary.youOwedCents)}</div></div>
      </div>
      <p className="muted small">
        {summary.claims === 0 ? "No claims this year yet." : `${summary.claims} ${summary.claims === 1 ? "claim" : "claims"}`}
        {summary.denied > 0 && ` · ${summary.denied} denied`}
      </p>
      {summary.newDenials.length > 0 && (
        <div className="claims-news">
          <span className="claims-news-title"><TriangleAlert size={16} aria-hidden="true" /> {newDenialsText(summary.newDenials.length)}</span>
          <ul className="rows">
            {summary.newDenials.map((c) => (
              <li key={c.id}>
                <Link to={`/claims/${encodeURIComponent(c.id)}`} className="row claims-row">
                  <div className="row-main">
                    <div className="row-title">{claimTitle(c)}</div>
                    <div className="row-sub">{[claimDay(c, year), c.what].filter(Boolean).join(" · ")}</div>
                  </div>
                  <ChevronRight size={18} aria-hidden="true" />
                </Link>
              </li>
            ))}
          </ul>
        </div>
      )}
    </Card>
  );
}

/** Every claim, newest care first, with All / Denied / Pending. */
function ClaimsList({ claims, filter, onFilter }: { claims: ClaimModel[]; filter: ClaimFilter; onFilter: (f: ClaimFilter) => void }) {
  const [all, setAll] = useState(false);
  const shown = filterClaims(claims, filter);
  const FIRST = 25;
  const year = THIS_YEAR();
  const options = CLAIM_FILTERS.map((f) => {
    const n = filterClaims(claims, f.value).length;
    return { value: f.value, label: f.value === "ALL" ? f.label : `${f.label}${n > 0 ? ` (${n})` : ""}` };
  });
  return (
    <Card title="Your claims" icon={<ClipboardList size={18} />} className="span-2 claims-list">
      <Segmented label="Show" value={filter} onChange={onFilter} options={options} />
      {shown.length === 0 && (
        <p className="muted">{filter === "ALL" ? "No claims in the last two years." : filter === "DENIED" ? "Nothing denied in the last two years." : "Nothing waiting: every claim has been worked out."}</p>
      )}
      <ul className="rows">
        {(all ? shown : shown.slice(0, FIRST)).map((c) => <ClaimRow key={c.id} c={c} year={year} />)}
      </ul>
      {shown.length > FIRST && <button type="button" className="link-btn" onClick={() => setAll(!all)}>{all ? "Show fewer" : `Show all ${shown.length}`}</button>}
    </Card>
  );
}

function ClaimRow({ c, year }: { c: ClaimModel; year: number }) {
  const chip = statusChip(c);
  const owe = oweText(c);
  const day = claimDay(c, year);
  return (
    <li>
      <Link to={`/claims/${encodeURIComponent(c.id)}`} className="row claims-row" aria-label={[claimTitle(c), day, c.what, chip.text, owe].filter(Boolean).join(", ")}>
        <div className="row-main">
          <div className="row-title">{claimTitle(c)}{isNewDenial(c) && <span className="badge badge-warn claims-new">New</span>}</div>
          <div className="row-sub">{[day ?? "No day given", c.what && c.what !== claimTitle(c) ? c.what : CLAIM_TYPES[c.type]].filter(Boolean).join(" · ")}</div>
        </div>
        <div className="row-end claims-end">
          <span className={`tone-chip claim-chip tone-${chip.tone}`}>{chip.text}</span>
          {owe && <span className="claims-owe">{owe}</span>}
        </div>
      </Link>
    </li>
  );
}

/** The plans the person is covered by. */
function CoverageCard({ coverage }: { coverage: CoverageSummary[] }) {
  const year = THIS_YEAR();
  return (
    <Card title="Your plan" icon={<ShieldCheck size={18} />} className="claims-coverage">
      <ul className="rows">
        {coverage.map((p) => (
          <li key={p.id} className={`row ${p.active ? "" : "is-off"}`}>
            <div className="row-main">
              <div className="row-title">{p.plan ?? p.insurer}</div>
              <div className="row-sub wraps">
                {[p.kind, p.insurer !== p.plan && p.insurer, p.memberSince && `since ${shortDay(p.memberSince, year)}`, !p.active && (p.until ? `ended ${shortDay(p.until, year)}` : "ended")].filter(Boolean).join(" · ")}
              </div>
            </div>
          </li>
        ))}
      </ul>
    </Card>
  );
}

// ---- One claim ----

export function Claim() {
  const { id = "" } = useParams();
  const navigate = useNavigate();
  const { data: c, error, loading, reload, setData } = useLoad(() => api.claim(id), [id]);
  const [busy, setBusy] = useState(false);
  const year = THIS_YEAR();
  if (error) return <div className="page"><PageHeader title={NAMES.claims} /><ErrorNotice message={error} onRetry={reload} /></div>;
  if (loading || !c) return <div className="page"><PageHeader title={NAMES.claims} /><Spinner /></div>;
  const chip = statusChip(c);
  const amounts = amountRows(c);
  const pharmacy = c.type === "PHARMACY" ? pharmacyLine(c, year) : null;
  const dismiss = async () => {
    setBusy(true);
    try {
      setData(await api.dismissClaim(c.id));
      toast("Dismissed. It stays in your claims.");
      navigate("/claims");
    } catch (e) { errorToast(e); setBusy(false); }
  };
  return (
    <div className="page claim-page">
      <PageHeader title={claimTitle(c)} subtitle={[claimDay(c, year), CLAIM_TYPES[c.type]].filter(Boolean).join(" · ")} />
      <div className="grid grid-2 claim-sections">
        <Card title="Where it stands" icon={<Receipt size={18} />} className="claim-amounts">
          <div className="claim-status">
            <span className={`tone-chip claim-chip tone-${chip.tone}`}>{chip.text}</span>
            {c.what && c.what !== claimTitle(c) && <span className="muted">{c.what}</span>}
          </div>
          {amounts.length > 0 ? (
            <dl className="claim-money">
              {amounts.map((a) => (
                <div key={a.id} className={a.main ? "is-main" : ""}><dt>{a.label}</dt><dd>{a.value}</dd></div>
              ))}
            </dl>
          ) : <p className="muted">{c.insurer} hasn't said the amounts yet.</p>}
        </Card>

        {(c.denialReasons?.length ?? 0) > 0 && (
          <Card title={c.status === "DENIED" ? "Why it wasn't paid" : "Why some of it wasn't paid"} icon={<TriangleAlert size={18} />} className="claim-reasons">
            <ul className="claim-bullets">{c.denialReasons!.map((r) => <li key={r}>{r}</li>)}</ul>
          </Card>
        )}

        <Card title="What you can do" icon={<HelpCircle size={18} />} className="claim-todo">
          <ol className="claim-steps">{whatYouCanDo(c).map((s) => <li key={s}>{s}</li>)}</ol>
          <p className="muted small">General information to help you ask the right people, not legal or financial advice.</p>
          {c.status === "DENIED" && !c.dismissedAt && (
            <div className="button-row"><Button variant="ghost" busy={busy} onClick={() => void dismiss()}>Dismiss</Button></div>
          )}
        </Card>

        {pharmacy && (
          <Card title="The prescription" icon={<Pill size={18} />} className="claim-pharmacy">
            <p>{pharmacy}</p>
            {c.provider && <p className="muted small">Filled at {c.provider}</p>}
          </Card>
        )}

        {(c.lines?.length ?? 0) > 1 && (
          <Card title="What was on it" icon={<FileText size={18} />} className="span-2 claim-lines">
            <ul className="rows">
              {c.lines!.map((l, i) => {
                const amounts = lineMoney(l);
                return (
                  <li key={i} className="row claim-line">
                    <div className="row-main">
                      <div className="row-title wraps">{l.what ?? `Line ${i + 1}`}</div>
                      {(l.date || amounts) && <div className="row-sub wraps">{[shortDay(l.date, year), amounts].filter(Boolean).join(" · ")}</div>}
                      {(l.denialReasons ?? []).map((r) => <div key={r} className="row-sub wraps claim-line-reason"><TriangleAlert size={12} aria-hidden="true" /> {r}</div>)}
                    </div>
                  </li>
                );
              })}
            </ul>
          </Card>
        )}

        {(c.notes?.length ?? 0) > 0 && (
          <Card title="Notes from your insurer" icon={<Info size={18} />} className="claim-notes">
            <ul className="claim-bullets">{c.notes!.map((n) => <li key={n}>{n}</li>)}</ul>
          </Card>
        )}

        <Card title="Details" icon={<ClipboardList size={18} />} className="claim-details">
          <dl className="claim-facts">
            {c.claimNumber && (
              <div>
                <dt>Claim number</dt>
                <dd className="claim-number"><code>{c.claimNumber}</code>
                  <Button variant="ghost" onClick={() => { void navigator.clipboard?.writeText(c.claimNumber!); toast("Copied"); }} aria-label="Copy the claim number"><Copy size={14} /> Copy</Button>
                </dd>
              </div>
            )}
            <div><dt>Insurer</dt><dd>{c.insurer}</dd></div>
            {c.provider && <div><dt>{c.type === "PHARMACY" ? "Pharmacy" : "Provider"}</dt><dd>{c.provider}</dd></div>}
            {(c.diagnoses?.length ?? 0) > 0 && <div><dt>What it was for</dt><dd>{c.diagnoses!.join(", ")}</dd></div>}
            {c.processedOn && <div><dt>Worked out</dt><dd>{shortDay(c.processedOn, year)}</dd></div>}
          </dl>
        </Card>
      </div>
    </div>
  );
}
