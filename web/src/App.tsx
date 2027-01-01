import { useEffect, type ReactNode } from "react";
import { useToday } from "./lib/format";
import { safeReturn } from "./lib/paths";
import { BrowserRouter, Navigate, Route, Routes, useLocation, useNavigate } from "react-router-dom";
import { Eye, Users } from "lucide-react";
import { useAlertBadgeUpdates } from "./lib/alertBadge";
import { Sidebar, TabBar } from "./components/Navigation";
import type { Module } from "./lib/types";
import { session, useSession } from "./lib/session";
import { startViewing, useViewing } from "./lib/viewing";
import { api } from "./lib/api";
import { Button, Menu, Spinner, Toasts, useLoad } from "./components/ui";
import { FirstNotice } from "./components/FirstNotice";
import { LockedBanner, LockedPage, OwnKeyOffer, RecoveryKeyHost } from "./components/OwnKey";
import { PageLoad, lazyPage } from "./components/LazyPage";
// Today is where the app opens, so it comes with the first load; every other page is its own
// chunk, fetched the first time it's opened (components/LazyPage.tsx).
import { Today } from "./pages/Today";
import { LogHost } from "./components/LogHost";
import { MOVED, NAMES, movedTo } from "./lib/nav";
import { lockHere } from "./lib/ownKey";
import { loadHa } from "./lib/haStore";
import { StandbyBanner } from "./components/Standby";
import { UrgentAlertBanner } from "./components/UrgentAlert";

const Conditions = lazyPage(() => import("./pages/Conditions"), "Conditions");
const Continence = lazyPage(() => import("./pages/Continence"), "Continence");
const ContinenceSettingsPage = lazyPage(() => import("./pages/Continence"), "ContinenceSettingsPage");
const Cycle = lazyPage(() => import("./pages/Cycle"), "Cycle");
const CycleSettingsPage = lazyPage(() => import("./pages/Cycle"), "CycleSettingsPage");
const Supplies = lazyPage(() => import("./pages/Supplies"), "Supplies");
const CalmMode = lazyPage(() => import("./pages/Neuro"), "CalmMode");
const Neuro = lazyPage(() => import("./pages/Neuro"), "Neuro");
const Transition = lazyPage(() => import("./pages/Transition"), "Transition");
const VoicePage = lazyPage(() => import("./pages/Voice"), "VoicePage");
const Photos = lazyPage(() => import("./pages/Photos"), "Photos");
const Assistant = lazyPage(() => import("./pages/Assistant"), "Assistant");
const AssistantSent = lazyPage(() => import("./pages/Assistant"), "AssistantSent");
const Noticed = lazyPage(() => import("./pages/Noticed"), "Noticed");
const Mind = lazyPage(() => import("./pages/Mind"), "Mind");
const Meds = lazyPage(() => import("./pages/Meds"), "Meds");
const Login = lazyPage(() => import("./pages/Login"), "Login");
const ChoosePassword = lazyPage(() => import("./pages/ChoosePassword"), "ChoosePassword");
const ResetPassword = lazyPage(() => import("./pages/ResetPassword"), "ResetPassword");
const TwoFactorRequired = lazyPage(() => import("./pages/TwoFactorRequired"), "TwoFactorRequired");
const Claims = lazyPage(() => import("./pages/Claims"), "Claims");
const Claim = lazyPage(() => import("./pages/Claims"), "Claim");
const ConnectApp = lazyPage(() => import("./pages/ConnectApp"), "ConnectApp");
const LinkDevice = lazyPage(() => import("./pages/LinkDevice"), "LinkDevice");
const WatchSetup = lazyPage(() => import("./pages/WatchSetup"), "WatchSetup");
const Food = lazyPage(() => import("./pages/Food"), "Food");
const Shopping = lazyPage(() => import("./pages/Shopping"), "Shopping");
const Body = lazyPage(() => import("./pages/Body"), "Body");
const BodyDetail = lazyPage(() => import("./pages/BodyDetail"), "BodyDetail");
const Weight = lazyPage(() => import("./pages/Weight"), "Weight");
const Care = lazyPage(() => import("./pages/Care"), "Care");
const You = lazyPage(() => import("./pages/You"), "You");
const Devices = lazyPage(() => import("./pages/Devices"), "Devices");
const Settings = lazyPage(() => import("./pages/Settings"), "Settings");
const Admin = lazyPage(() => import("./pages/Admin"), "Admin");
const Vitals = lazyPage(() => import("./pages/Vitals"), "Vitals");
const Habits = lazyPage(() => import("./pages/Habits"), "Habits");
const Symptoms = lazyPage(() => import("./pages/Symptoms"), "Symptoms");
const Illness = lazyPage(() => import("./pages/Illness"), "Illness");
const Hormones = lazyPage(() => import("./pages/Hormones"), "Hormones");
const Appointments = lazyPage(() => import("./pages/Appointments"), "Appointments");
const Reports = lazyPage(() => import("./pages/Reports"), "Reports");
const DigestPage = lazyPage(() => import("./pages/Digest"), "DigestPage");
const Compare = lazyPage(() => import("./pages/Compare"), "Compare");
const Alerts = lazyPage(() => import("./pages/Alerts"), "Alerts");
const Records = lazyPage(() => import("./pages/Records"), "Records");
const MeditationPage = lazyPage(() => import("./pages/Meditation"), "MeditationPage");
const MeditationPlayer = lazyPage(() => import("./pages/MeditationPlayer"), "MeditationPlayer");
const About = lazyPage(() => import("./pages/About"), "About");

export function App() {
  // Which server this is (high availability): the standby shows a banner, and changes go to the main.
  useEffect(() => { void session.start(); void loadHa(); }, []);
  return (
    <BrowserRouter>
      <Root />
      <Toasts />
    </BrowserRouter>
  );
}

function Root() {
  // The pages that fill the screen load like any other, with the splash's calm spinner meanwhile.
  return (
    <PageLoad full>
      <Screen />
    </PageLoad>
  );
}

function Screen() {
  const loading = useSession((s) => s.loading);
  const user = useSession((s) => s.user);
  const setupRequired = useSession((s) => s.setupRequired);
  const location = useLocation();
  const here = `${location.pathname}${location.search}`;

  if (loading) return <div className="splash"><Spinner size={32} /></div>;
  // A reset link an admin started: the person chooses a new password, signed in or not.
  if (location.pathname === "/reset") return <ResetPassword />;
  if (location.pathname === "/login") return user ? <Navigate to={safeReturn(new URLSearchParams(location.search).get("return"))} replace /> : <Login />;
  if (!user) return <Navigate to={`/login?return=${encodeURIComponent(here)}`} replace />;
  // An admin chose the password for a new account: the person chooses their own before anything else opens.
  if (user.mustChangePassword) return <ChoosePassword />;
  // The admin asks for two-factor sign-in: it's set up before anything else opens.
  if (setupRequired) return <TwoFactorRequired />;
  if (location.pathname === "/connect-app") return <ConnectApp />;
  if (location.pathname === "/link") return <LinkDevice />;
  if (location.pathname === "/watch-setup") return <WatchSetup />;
  // Calm mode fills the screen, with nothing else around it.
  if (location.pathname === "/calm") return <CalmMode />;
  // A meditation playing fills the screen too, dark and dim.
  if (location.pathname.startsWith("/meditation/play/")) return <MeditationPlayer />;
  return <Shell />;
}

/**
 * The features to show: this person's own (the defaults until their profile has loaded), or,
 * while viewing someone's shared data, the ones they shared.
 */
export function useModules(): Module[] {
  const shared = useViewing((s) => s.share?.modules);
  // One array for the defaults: a new one each time would look like a change on every render.
  const own = useSession((s) => s.profile?.modules ?? DEFAULT_MODULES);
  return shared ?? own;
}

const DEFAULT_MODULES: Module[] = ["ACTIVITY", "SLEEP", "NUTRITION", "BODY"];

/**
 * Around every page: the sidebar on a wide screen, the tabs along the bottom on a phone
 * (components/Navigation.tsx, lib/nav.ts), and the + sheet (components/LogSheet.tsx).
 */
function Shell() {
  const user = useSession((s) => s.user)!;
  const viewing = useViewing((s) => s.share);
  const keyEpoch = useSession((s) => s.keyEpoch);
  const on = useModules();
  const pronouns = usePronouns(on.includes("TRANSITION") && !viewing);
  // A new day (at midnight, or when the tab comes back) draws every page again, so "today" moves on everywhere.
  useToday();
  // The unseen health alerts, for the badges.
  useAlertBadgeUpdates();
  // Which fields show is the shown person's: lib/fields.ts loads them afresh when that changes.
  return (
    <div className={`shell ${viewing ? "is-viewing" : ""}`}>
      <Sidebar viewSwitcher={<ViewSwitcher />} pronouns={pronouns} />
      <main className="content">
        {viewing && <ViewingBanner />}
        {/* On the standby server: everything to read, changes on the main. */}
        <StandbyBanner />
        {/* An alert that could need care now: at the top of every page, with a short sound the first time. */}
        <UrgentAlertBanner />
        {/* The first-run notice, once, until "Got it". */}
        <FirstNotice />
        {/* Their own key: offered once after the notice; while this sign-in waits for it, a calm banner with the recovery key. */}
        <OwnKeyOffer />
        <LockedBanner />
        {/* A page not loaded yet: the sidebar and tabs stay, with a quiet spinner where the page goes. */}
        <PageLoad>
        {/* A new key when whose data shows changes, or this sign-in gets the person's own key, so every page loads afresh. */}
        <Routes key={`${viewing?.ownerId ?? "mine"}:${keyEpoch}`}>
          <Route path="/" element={<Today />} />
          {/* What the devices measured: 24 hours (only ever the person's own), a week, a month or a year. */}
          <Route path="/body" element={<Body />} />
          <Route path="/body/weight" element={<Shared id="BODY"><Weight /></Shared>} />
          {!viewing && <Route path="/body/noticed" element={<Sealed title={NAMES.noticed}><Noticed /></Sealed>} />}
          {/* A card's details: /body/hrv?span=week (each checks what's shared itself; Weight has its page above). */}
          <Route path="/body/:id" element={<BodyDetail />} />
          {/* What the person looks after: a card per area, each opening its page. */}
          <Route path="/care" element={<Care />} />
          {/* Every feature's page is always reachable by its link (the profile may still be loading);
              while viewing someone's data, only the ones they shared. */}
          <Route path="/food" element={<Shared id="NUTRITION"><Food /></Shared>} />
          <Route path="/mind" element={<Shared id="MIND"><Sealed title="Mind"><Mind /></Sealed></Shared>} />
          <Route path="/cycle" element={<Shared id="CYCLE"><Sealed title="Cycle"><Cycle /></Sealed></Shared>} />
          <Route path="/bladder" element={<Shared id="CONTINENCE"><Sealed title="Bladder & bowel"><Continence /></Sealed></Shared>} />
          <Route path="/meds" element={<Shared id="MEDICATIONS"><Sealed title="Medications"><Meds /></Sealed></Shared>} />
          <Route path="/vitals" element={<Shared id="VITALS"><Vitals /></Shared>} />
          <Route path="/habits" element={<Shared id="HABITS"><Habits /></Shared>} />
          <Route path="/symptoms" element={<Shared id="SYMPTOMS"><Sealed title="Symptoms & pain"><Symptoms /></Sealed></Shared>} />
          <Route path="/symptoms/illness" element={<Shared id="SYMPTOMS"><Sealed title="Feeling ill"><Illness /></Sealed></Shared>} />
          <Route path="/symptoms/illness/:id" element={<Shared id="SYMPTOMS"><Sealed title="Feeling ill"><Illness /></Sealed></Shared>} />
          <Route path="/hormones" element={<Shared id="HORMONES"><Sealed title="Hormone therapy"><Hormones /></Sealed></Shared>} />
          <Route path="/appointments" element={<Shared id="APPOINTMENTS"><Sealed title="Appointments"><Appointments /></Sealed></Shared>} />
          <Route path="/neuro" element={<Shared id="NEURO"><Sealed title="Autism & ADHD"><Neuro /></Sealed></Shared>} />
          <Route path="/transition" element={<Shared id="TRANSITION"><Sealed title="Transition"><Transition /></Sealed></Shared>} />
          <Route path="/transition/voice" element={<Shared id="TRANSITION"><Sealed title="Voice training"><VoicePage /></Sealed></Shared>} />
          <Route path="/photos" element={<Shared id="PHOTOS"><Sealed title="Progress photos"><Photos /></Sealed></Shared>} />
          <Route path="/supplies" element={<SharedAny ids={["CONTINENCE", "CYCLE"]}><Sealed title="Supplies"><Supplies /></Sealed></SharedAny>} />
          {/* Guided meditation: everyone's; for someone viewing a share, part of Mind. */}
          <Route path="/meditation" element={<Shared id="MIND"><MeditationPage /></Shared>} />
          {!viewing && <Route path="/bladder/settings" element={<Sealed title="Bladder & bowel settings"><ContinenceSettingsPage /></Sealed>} />}
          {!viewing && <Route path="/cycle/settings" element={<Sealed title="Cycle settings"><CycleSettingsPage /></Sealed>} />}
          {/* Devices, records, where data goes and the settings: only ever the person's own. */}
          {!viewing && <Route path="/you" element={<You />} />}
          {!viewing && <Route path="/food/shopping" element={<Shopping />} />}
          {!viewing && <Route path="/conditions" element={<Conditions />} />}
          {!viewing && <Route path="/assistant" element={<Assistant />} />}
          {!viewing && <Route path="/assistant/sent" element={<AssistantSent />} />}
          {!viewing && <Route path="/reports" element={<Reports />} />}
          {!viewing && <Route path="/digest" element={<Sealed title={NAMES.digest}><DigestPage /></Sealed>} />}
          {!viewing && <Route path="/devices" element={<Devices />} />}
          {!viewing && <Route path="/records" element={<Sealed title={NAMES.records}><Records /></Sealed>} />}
          {/* Insurance claims: a card in Care once an insurer is connected; only ever the person's own. */}
          {!viewing && <Route path="/claims" element={<Sealed title={NAMES.claims}><Claims /></Sealed>} />}
          {!viewing && <Route path="/claims/:id" element={<Sealed title={NAMES.claims}><Claim /></Sealed>} />}
          {/* Health alerts: only ever the person's own (the server never gives them to a share). */}
          {!viewing && <Route path="/alerts" element={<Sealed title={NAMES.alerts}><Alerts /></Sealed>} />}
          {/* Two devices side by side: never someone's share either (the server says no to one). */}
          {!viewing && <Route path="/devices/compare" element={<Compare />} />}
          {!viewing && <Route path="/settings" element={<Settings />} />}
          {/* The app's name, version, links and credits (and, after seven taps on the version, a little heart). */}
          {!viewing && <Route path="/about" element={<About />} />}
          {!viewing && user.role === "ADMIN" && <Route path="/admin" element={<Admin />} />}
          {/* The old addresses (Last 24 hours, Trends, Sleep, Activity, Health, More) lead to where they are now. */}
          {MOVED.map((path) => <Route key={path} path={path} element={<Moved />} />)}
          <Route path="*" element={<Navigate to="/" replace />} />
        </Routes>
        </PageLoad>
      </main>
      <TabBar />
      <LogHost />
      <RecoveryKeyHost />
    </div>
  );
}

/** An old address: where it is now, keeping what it asked for (a device, a span). */
function Moved() {
  const location = useLocation();
  return <Navigate to={movedTo(location.pathname, location.search) ?? "/"} replace />;
}

/** A feature's page, unless someone else's data is showing and they didn't share that feature. */
function Shared({ id, children }: { id: Module; children: ReactNode }) {
  const viewing = useViewing((s) => s.share);
  if (viewing && !viewing.modules.includes(id)) return <Navigate to="/" replace />;
  return <>{children}</>;
}

/**
 * A page that's all sealed data: while it's locked here (this sign-in waits for the person's own
 * key, or a share's viewer has no key for the owner's), "Locked" under its [title], never the page
 * with empty lists as if nothing were there.
 */
function Sealed({ title, children }: { title: string; children: ReactNode }) {
  const locked = useSession((s) => s.locked);
  const viewing = useViewing((s) => s.share);
  const lock = lockHere(locked, viewing);
  if (lock) return <LockedPage title={title} kind={lock} />;
  return <>{children}</>;
}

/** A page several features share (supplies: bladder and bowel, and periods): reachable if any was shared. */
function SharedAny({ ids, children }: { ids: Module[]; children: ReactNode }) {
  const viewing = useViewing((s) => s.share);
  if (viewing && !ids.some((id) => viewing.modules.includes(id))) return <Navigate to="/" replace />;
  return <>{children}</>;
}

/** The person's pronouns, from their transition profile, shown with their name. */
function usePronouns(enabled: boolean): string | undefined {
  const { data } = useLoad(() => (enabled ? api.transitionProfile().catch(() => null) : Promise.resolve(null)), [enabled]);
  return data?.pronouns ?? undefined;
}

/** "Viewing Alex": whose data is showing, from the people who shared theirs with this account. */
function ViewSwitcher() {
  const viewing = useViewing((s) => s.share);
  const user = useSession((s) => s.user)!;
  const navigate = useNavigate();
  const { data } = useLoad(() => api.shares().catch(() => ({ given: [], received: [] })), [user.id]);
  const received = data?.received ?? [];
  if (received.length === 0 && !viewing) return null;
  return (
    <div className="view-switcher">
      <Menu label="Whose health to show" buttonClass="view-switch-btn" trigger={<><Eye size={18} /><span>{viewing ? viewing.ownerName : "My health"}</span></>} items={[
        { label: "My health", icon: <Users size={18} />, onSelect: () => { startViewing(null); navigate("/"); } },
        ...received.map((s) => ({ label: s.ownerName, icon: <Eye size={18} />, onSelect: () => { startViewing(s); navigate("/"); } })),
      ]} />
    </div>
  );
}

function ViewingBanner() {
  const viewing = useViewing((s) => s.share)!;
  const navigate = useNavigate();
  return (
    <div className="viewing-banner" role="status">
      <Eye size={18} />
      <span><strong>{viewing.ownerName}'s health</strong>, shared with you. You can look; nothing here can be changed.</span>
      <Button variant="primary" onClick={() => { startViewing(null); navigate("/"); }}>Back to mine</Button>
    </div>
  );
}
