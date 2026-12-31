import type {
  IllnessCheckIn, IllnessEpisode, IllnessOverview, IllnessStart, IllnessTest, IllnessView,
  AdminSettings, AuthConfig, CheckIn, DayFeed, DaySummary, Device, Food, FoodDay, FoodEntry, FoodSearch, FoodSuggestions, Meal, Processing, ProcessedRange, Metric, Nutrients,
  OidcSettings, Point, Profile, Sample, ServerSettings, SessionInfo, SleepSummary, Trends, User, WaterEntry, Workout,
  ContinenceEntry, ContinenceSummary, ContinenceWearing, ContinenceDiary, MealiePlan, MealieRecipes, MealieStatus, ShoppingList, ProductStats, CrisisResource, CycleDay, CycleOverview, DoseLog, JournalEntry, LabResult, Medication, MedsDay, MedsHistory, RecordProvider, SecurityStatus, UsdaLocalStatus, BackupSchedule, BackupStatus,
  HealthRecords, RecordAuthorize, RecordConnect, RecordConnection, RecordItem, RecordKeyInfo, RecordKind, RecordOrganization,
  MindSummary, MindfulnessSession, Meditation, MeditationSession, MeditationSettings, MeditationSummary, Module, MoodEntry, ScreenerDefinition, ScreenerResult,
  Appointment, BloodPressure, Digest, DoseChange, Drink, DrinksDay, DrinksSummary, Contraction, Feed, GlucoseReading, Habit,
  HabitStatus, HabitTick, HormoneOverview, HormoneSettings, HotFlash, IntegrationKey, KickSession, LifeStageInfo,
  LifeStageOverview, Migraine, Place, PushKey, PushMessage, PushSubscriptionInfo, ReportSectionKey, Shares, Share,
  SmtpSettings, SuggestedQuestion, SymptomEntry, SymptomsSummary, VitalsSummary, Webhook, WebhookDelivery,
  ConditionDefinition, MyConditions, FieldLayout, FieldChoices, ContinenceSettings, ContinenceProgress, ContinenceCheckIn,
  Supply, SupplyStatus, SupplyAdjustment, CycleSettings, NeuroProfile, OverloadEvent, EnergyDay, NeuroCheckIn, FocusSession, EnergyCheck, EnergyFocus,
  EnergyFocusSettings,
  Routine, RoutineRun, CommunicationCard, NeuroSummary, TransitionOverview, TransitionProfile, MilestoneTemplate, Milestone,
  BodyChange, VoiceSession, HairRemovalSession, GenderMoment, Photo, PhotoAlbum, AiSettings, AiStatus, AiConsent, AiMessage, AiProviderKind, AiModelTestResult, AiModelGuide, AiOwnModel, AiOwnModelInput, AiInsights, AiInsightSettings, AiInsightAction, AiInsight,
  AiChatReply, AiBreakdownReply, AiAuditEntry, LayoutPrefs, ScreenLayout, VoicePlan, VoiceProgram, VoiceProgress, DeviceChoices, FoodPhotoEstimate, PortionEstimate, PortionFood,
  NutrientTargets, RecentReadings, LikelyTemperature, LikelyTemperatureInput, DeviceComparison, DataMap, DataPath, HealthAlerts, HealthAlert, AlertSettings, AlertFeedback, IllnessFeedback,
  AccessHistory, Claim, ClaimStatus, ClaimsSummary, DeviceRequest, DisclaimerStatus, IdleSettings, IdleSignOut, Me, RecoveryCodes, SecurityOverview, SignedIn, SignedOut,
  SignInSession, TwoFactorSetup, TwoFactorStatus, PasswordResetLink, ResetCheck, ResetDone, OwnKeySetup, OwnKeyStatus,
  HaConfirm, HaInfo, HaPairRequest, HaPairingCode, HaPause, HaSettingsChange, HaStatus, Passkey, PasskeyConfirm, PasskeyList, PasskeyOptions,
} from "./types";
import { lockKindOf, lockedText, type LockKind } from "./ownKey";
import { viewingOwner } from "./viewing";
import { ROLE_HEADER, TERM_HEADER, hearTerm, standbyOf, termHeaders, type Standby } from "./ha";

/** Secrets for PUT /api/admin/settings (the server's SettingsChange): never sent back, only set. */
export interface SettingsSecrets {
  oidcClientSecret?: string;
  usdaApiKey?: string;
  recordSecrets?: Partial<Record<RecordProvider, string>>;
}

/** An error from the server, with a message meant for people, and the rest of what it said ([body]: a second step's token, say). */
export class ApiError extends Error {
  constructor(public status: number, message: string, public body?: unknown) {
    super(message);
  }
}

/**
 * A sealed area that didn't open (423): this sign-in doesn't have the person's own key yet
 * ("locked"), or a viewer has no key for an owner's locked parts ("locked_share"). Its message is
 * what to show in that area's place (lib/ownKey.ts), never an empty list as if it were real.
 */
export class LockedError extends ApiError {
  constructor(public kind: LockKind, body?: unknown) {
    super(423, lockedText(kind), body);
  }
}

/**
 * A change sent to the standby server (409, code "standby"): it's made on the main
 * ([standby].main, when known), or, while a main hands over, in a moment. errorToast offers the main.
 */
export class StandbyError extends ApiError {
  constructor(public standby: Standby, body?: unknown) {
    super(409, standby.message, body);
  }
}

/**
 * Told the role each answer says (X-SAMH-Role; null: not paired), and when a change was refused
 * as on a standby, so the app can ask /api/ha again when it isn't what it knew.
 */
let onRole: ((role: string | null, refused: boolean) => void) | null = null;
export function setRoleHandler(handler: (role: string | null, refused: boolean) => void) {
  onRole = handler;
}

/** What every answer says about high availability: the term to send back from now on, and the role. */
function heard(response: Response) {
  hearTerm(response.headers.get(TERM_HEADER));
  onRole?.(response.headers.get(ROLE_HEADER), false);
}

/** Whether [e] is a sealed area that didn't open, and which kind. */
export const lockOf = (e: unknown): LockKind | null => (e instanceof LockedError ? e.kind : null);

/**
 * For a load that falls back to [fallback] when it fails: the fallback, except for a lock, which
 * goes on to the page (it shows "Locked" there rather than nothing as if nothing were there).
 */
export const unlessLocked = <T>(fallback: T) => (e: unknown): T => {
  if (e instanceof LockedError) throw e;
  return fallback;
};

/** Told when the server says this sign-in is locked, so the app can say so (and offer the recovery key). */
let onLocked: (() => void) | null = null;
export function setLockedHandler(handler: () => void) {
  onLocked = handler;
}

/** Told when the server says the sign-in is gone, so the app can show the sign-in page. */
let onSignedOut: (() => void) | null = null;
export function setSignedOutHandler(handler: () => void) {
  onSignedOut = handler;
}

/** The paths that hold a person's health data: the ones someone they share with may read. */
const SHARED_PATHS = [
  "/api/day/", "/api/feed", "/api/trends", "/api/series", "/api/food/", "/api/measurements", "/api/workouts", "/api/sleep", "/api/checkins/",
  "/api/mind/", "/api/cycle", "/api/continence/", "/api/meds", "/api/labs", "/api/vitals/", "/api/drinks", "/api/symptoms/",
  // Likely body temperature: the server gives nothing unless Sleep and Vitals are both shared.
  "/api/temperature/likely",
  "/api/habits", "/api/hormones", "/api/appointments", "/api/supplies", "/api/neuro/", "/api/transition", "/api/photos",
  // Meditation counts as Mind for a share (its settings never: OWN_PATHS).
  "/api/meditations",
  // Their field layout, filtered by the server to the features they shared.
  "/api/fields",
];

/** The person's own settings, never someone's share: no X-SAMH-View, and no changes while viewing one. */
const OWN_PATHS = ["/api/devices/choices", "/api/food/targets", "/api/meditations/settings"];

/** Where a photo's picture is, for an <img> (the session cookie goes with it). */
export const photoUrl = (id: string, thumb = false) => `/api/photos/${encodeURIComponent(id)}/${thumb ? "thumb" : "image"}`;

/**
 * A photo as a blob URL, fetched with the X-SAMH-View header: an <img> can't send headers, so
 * someone's shared photos are fetched this way. The caller revokes the URL when done.
 */
export async function sharedPhotoBlobUrl(id: string, thumb: boolean): Promise<string> {
  const owner = viewingOwner();
  const response = await fetch(photoUrl(id, thumb), { credentials: "same-origin", headers: { ...termHeaders(), ...(owner ? { "X-SAMH-View": owner } : {}) } });
  heard(response);
  if (!response.ok) throw new ApiError(response.status, `The server answered ${response.status}`);
  return URL.createObjectURL(await response.blob());
}

/**
 * Whose data a GET is for while viewing a share: "auto" goes by the path (SHARED_PATHS are the
 * owner's); "own" is always the person's own; "shown" is always the owner's.
 */
type Whose = "auto" | "own" | "shown";

async function request<T>(method: string, path: string, body?: unknown, whose: Whose = "auto"): Promise<T> {
  // The highest term heard from a paired server: an old main that hears of a newer one steps down.
  const headers: Record<string, string> = termHeaders();
  // Every change carries this header, which other sites' pages can't send.
  if (method !== "GET") headers["X-SAMH"] = "1";
  // Viewing someone's shared data: reads of their data say whose, and nothing of theirs can change.
  const owner = whose === "own" && method === "GET" ? null : viewingOwner();
  if (owner && method !== "GET" && OWN_PATHS.some((p) => path.startsWith(p))) {
    throw new ApiError(403, "You're looking at someone else's data, so nothing can be changed here.");
  }
  if (owner && (whose === "shown" || SHARED_PATHS.some((p) => path.startsWith(p))) && !OWN_PATHS.some((p) => path.startsWith(p))) {
    if (method !== "GET") throw new ApiError(403, "You're looking at someone else's data, so nothing can be changed here.");
    headers["X-SAMH-View"] = owner;
  }
  const isForm = body instanceof FormData;
  if (body !== undefined && !isForm) headers["Content-Type"] = "application/json";
  let response: Response;
  try {
    response = await fetch(path, {
      method, headers, credentials: "same-origin",
      body: body === undefined ? undefined : isForm ? body : JSON.stringify(body),
    });
  } catch {
    throw new ApiError(0, "Can't reach the server");
  }
  heard(response);
  const text = await response.text();
  const data = text ? safeJson(text) : null;
  if (!response.ok) {
    if (response.status === 401 && !path.startsWith("/api/auth/")) onSignedOut?.();
    // The standby: changes are made on the main.
    const standby = standbyOf(response.status, data);
    if (standby) {
      onRole?.(response.headers.get(ROLE_HEADER), true);
      throw new StandbyError(standby, data);
    }
    const lock = lockKindOf(response.status, data);
    if (lock) {
      if (lock === "locked") onLocked?.();
      throw new LockedError(lock, data);
    }
    const message = (data && typeof data === "object" && "error" in data && typeof data.error === "string") ? data.error : `The server answered ${response.status}`;
    throw new ApiError(response.status, message, data);
  }
  return data as T;
}

function safeJson(text: string): unknown {
  try {
    return JSON.parse(text);
  } catch {
    return null;
  }
}

/** A file from the server (a PDF, a zip), saved by the browser as [name]. */
async function download(path: string, name: string): Promise<void> {
  let response: Response;
  try {
    response = await fetch(path, { credentials: "same-origin", headers: termHeaders() });
  } catch {
    throw new ApiError(0, "Can't reach the server");
  }
  heard(response);
  if (!response.ok) {
    const data = safeJson(await response.text());
    const lock = lockKindOf(response.status, data);
    if (lock) throw new LockedError(lock, data);
    const message = (data && typeof data === "object" && "error" in data && typeof data.error === "string") ? data.error : `The server answered ${response.status}`;
    throw new ApiError(response.status, message);
  }
  saveFile(await response.blob(), name);
}

/**
 * Hands [blob] to the browser to save as [name]. The link is on the page while it's clicked
 * (some browsers ignore one that isn't), and its address lasts long enough for the download.
 */
export function saveFile(blob: Blob, name: string): void {
  const url = URL.createObjectURL(blob);
  const a = document.createElement("a");
  a.href = url;
  a.download = name;
  document.body.appendChild(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 30_000);
}

const get = <T>(path: string) => request<T>("GET", path);
const post = <T>(path: string, body?: unknown) => request<T>("POST", path, body ?? {});
const patch = <T>(path: string, body: unknown) => request<T>("PATCH", path, body);
const put = <T>(path: string, body: unknown) => request<T>("PUT", path, body);
const del = <T>(path: string) => request<T>("DELETE", path);
const q = encodeURIComponent;

export const api = {
  authConfig: () => get<AuthConfig>("/api/auth/config"),
  /** A 401 with a second step (ApiError.body: SecondStepNeeded) asks for a code next: loginCode. */
  login: (username: string, password: string) => post<SignedIn>("/api/auth/login", { username, password }),
  /** The second step: six digits from the app, or a recovery code. 400 wrong code, 401 the step ran out, 429 too many. */
  loginCode: (token: string, code: string) => post<SignedIn>("/api/auth/login/code", { token, code }),
  /** Passkeys: what the authenticator signs (only [username]'s passkeys, or any for this server), then its answer. */
  passkeyOptions: (username?: string) => post<PasskeyOptions>("/api/auth/passkey/options", username ? { username } : {}),
  passkeySignIn: (token: string, credential: Record<string, unknown>) => post<SignedIn>("/api/auth/passkey", { token, credential }),
  logout: () => post<unknown>("/api/auth/logout"),
  appCode: (challenge: string) => post<{ code: string }>("/api/auth/app/code", { challenge }),
  // Signing in another device with the code it shows (/link).
  deviceRequest: (code: string) => get<DeviceRequest>(`/api/auth/device/request?code=${q(code)}`),
  deviceDecide: (userCode: string, allow: boolean) => post<unknown>("/api/auth/device/decide", { userCode, allow }),

  me: () => get<Me>("/api/me"),
  // Your own key (Security; docs/API.md "Your own key"): never through a share.
  ownKey: () => get<OwnKeyStatus>("/api/keys"),
  startOwnKey: () => post<OwnKeySetup>("/api/keys/start"),
  confirmOwnKey: (setupId: string, groups: string[]) => post<OwnKeyStatus>("/api/keys/confirm", { setupId, groups }),
  turnOffOwnKey: () => post<OwnKeyStatus>("/api/keys/off"),
  unlockOwnKey: (recoveryKey: string) => post<OwnKeyStatus>("/api/keys/unlock", { recoveryKey }),
  approveKeyDevice: (id: string) => post<OwnKeyStatus>(`/api/keys/devices/${q(id)}/approve`),
  turnAwayKeyDevice: (id: string) => del<OwnKeyStatus>(`/api/keys/devices/${q(id)}`),
  ownKeyOfferSeen: () => post<unknown>("/api/keys/offer"),
  updateName: (displayName: string) => patch<User>("/api/me", { displayName }),
  changePassword: (current: string, next: string) => post<unknown>("/api/me/password", { current, new: next }),
  sessions: () => get<SessionInfo[]>("/api/me/sessions"),
  revokeSession: (id: string) => del<unknown>(`/api/me/sessions/${q(id)}`),
  connector: (allowLogging: boolean, modules: Module[]) =>
    post<{ url: string; token: string }>("/api/me/connectors", { allowLogging, modules }),

  profile: () => get<Profile>("/api/profile"),
  /** While viewing a share, the owner's profile as shared (their time zone, for their days). */
  viewedProfile: () => request<Profile>("GET", "/api/profile", undefined, "shown"),
  saveProfile: (profile: Profile) => put<Profile>("/api/profile", profile),
  day: (date: string) => get<DaySummary>(`/api/day/${q(date)}`),
  /** The day as one place: what's live now (today, one's own only) and the timeline, newest first. */
  feed: (date: string) => get<DayFeed>(`/api/feed?date=${q(date)}`),
  trends: (days: number) => get<Trends>(`/api/trends?days=${days}`),
  /** [metric]'s readings from [from] to [to], thinned to about [points] (averaged, or added up for counts like steps). */
  series: (metric: Metric, from: number, to: number, points?: number) => get<Point[]>(`/api/series?metric=${metric}&from=${from}&to=${to}${points ? `&points=${points}` : ""}`),

  foodDay: (date: string) => get<FoodDay>(`/api/food/${q(date)}`),
  nutrientTargets: () => get<NutrientTargets>("/api/food/targets"),
  saveNutrientTargets: (own: Partial<Record<string, number>>) => put<NutrientTargets>("/api/food/targets", { own }),
  logFood: (entry: { date: string; meal: Meal; servings: number; food?: Food; name?: string; nutrients?: Nutrients; serving?: string }) => post<FoodEntry>("/api/food/entries", entry),
  processed: (from: string, to: string) => get<ProcessedRange>(`/api/food/processed?from=${q(from)}&to=${q(to)}`),
  changeEntry: (id: string, change: { meal?: Meal; servings?: number; date?: string; processing?: Processing }) => patch<FoodEntry>(`/api/food/entries/${q(id)}`, change),
  deleteEntry: (id: string) => del<unknown>(`/api/food/entries/${q(id)}`),
  copyMeal: (from: string, to: string, meal?: Meal) => post<{ copied: number }>("/api/food/copy", { from, to, meal }),
  /** Ideas from what's been eaten before, for `meal` (the one it is now, without). */
  foodSuggestions: (date: string, meal?: Meal) => get<FoodSuggestions>(`/api/food/suggestions?date=${q(date)}${meal ? `&meal=${meal}` : ""}`),
  searchFoods: (query: string) => get<FoodSearch>(`/api/foods/search?q=${q(query)}`),
  barcode: (code: string) => get<Food>(`/api/foods/barcode/${q(code)}`),
  recentFoods: () => get<Food[]>("/api/foods/recent"),
  mealie: () => get<MealieStatus>("/api/mealie"),
  connectMealie: (c: { url: string; token?: string }) => put<MealieStatus>("/api/mealie", c),
  disconnectMealie: () => del<unknown>("/api/mealie"),
  mealieRecipes: (query: string) => get<MealieRecipes>(`/api/mealie/recipes?q=${q(query)}`),
  mealiePlan: (date: string) => get<MealiePlan>(`/api/mealie/plan?date=${q(date)}`),
  saveFood: (food: Food) => (food.id ? put<Food>(`/api/foods/${q(food.id)}`, food) : post<Food>("/api/foods", food)),
  deleteFood: (id: string) => del<unknown>(`/api/foods/${q(id)}`),
  /** Clears the person's foods; their diary stays as it is. */
  clearFoods: () => del<{ removed: number }>("/api/foods"),
  shopping: () => get<ShoppingList>("/api/shopping"),
  addShopping: (item: { name?: string; food?: Food }) => post<ShoppingList>("/api/shopping", item),
  tickShopping: (id: string, checked: boolean) => patch<ShoppingList>(`/api/shopping/${q(id)}`, { checked }),
  removeShopping: (id: string) => del<ShoppingList>(`/api/shopping/${q(id)}`),
  clearBought: () => del<ShoppingList>("/api/shopping/bought"),
  addWater: (date: string, ml: number) => post<WaterEntry>("/api/water", { date, ml }),
  deleteWater: (id: string) => del<unknown>(`/api/water/${q(id)}`),

  measurements: (metric: Metric, days = 365) => get<Sample[]>(`/api/measurements?metric=${metric}&days=${days}`),
  addMeasurement: (metric: Metric, value: number, at?: number) => post<Sample>("/api/measurements", { metric, value, at }),
  deleteMeasurement: (id: number) => del<unknown>(`/api/measurements/${id}`),
  workouts: (days = 60) => get<Workout[]>(`/api/workouts?days=${days}`),
  saveWorkout: (w: Workout) => (w.id ? put<Workout>(`/api/workouts/${q(w.id)}`, w) : post<Workout>("/api/workouts", w)),
  deleteWorkout: (id: string) => del<unknown>(`/api/workouts/${q(id)}`),
  sleep: (days = 30) => get<SleepSummary[]>(`/api/sleep?days=${days}`),
  addSleep: (start: number, end: number, note?: string) => post<unknown>("/api/sleep", { start, end, note, stages: [] }),
  deleteSleep: (id: string) => del<unknown>(`/api/sleep/${q(id)}`),
  /** The last [hours] as recorded, from one device or (without one) all of them. Never someone's share: don't call it while viewing one. */
  recent: (hours = 24, device?: string) => get<RecentReadings>(`/api/recent?hours=${hours}${device ? `&device=${q(device)}` : ""}`),
  likelyTemperature: (hours = 24, device?: string) => get<LikelyTemperature>(`/api/temperature/likely?hours=${hours}${device ? `&device=${q(device)}` : ""}`),
  saveLikelyTemperature: (input: LikelyTemperatureInput) => put<LikelyTemperature>("/api/temperature/likely", input),
  checkIn: (date: string) => get<CheckIn>(`/api/checkins/${q(date)}`),
  saveCheckIn: (checkIn: CheckIn) => put<CheckIn>(`/api/checkins/${q(checkIn.date)}`, checkIn),

  /** Health alerts over the last [days] (after a fresh look), and putting them away. Never shared. */
  alerts: (days = 30) => get<HealthAlerts>(`/api/alerts?days=${days}`),
  saveAlertSettings: (s: AlertSettings) => put<AlertSettings>("/api/alerts/settings", s),
  alertsSeen: () => post<unknown>("/api/alerts/seen", {}),
  dismissAlert: (id: string, feedback?: AlertFeedback, illness?: IllnessFeedback) => post<HealthAlert>(`/api/alerts/${q(id)}/dismiss`, { feedback, illness }),
  /** Lets go of what the person's answers taught the illness check; answers with the alerts as they now are. */
  resetAlertTuning: () => del<HealthAlerts>("/api/alerts/tuning"),

  devices: () => get<Device[]>("/api/devices"),
  renameDevice: (id: string, name: string) => patch<Device>(`/api/devices/${q(id)}`, { name }),
  deleteDevice: (id: string) => del<unknown>(`/api/devices/${q(id)}`),
  /** Two devices side by side over [days] nights (1–90); without a and b the server picks. Never shared. */
  compareDevices: (days: number, a?: string, b?: string) =>
    get<DeviceComparison>(`/api/devices/compare?days=${days}${a ? `&a=${q(a)}` : ""}${b ? `&b=${q(b)}` : ""}`),
  // Devices that measure the same thing: one device for a reading, or all combined (always the person's own)
  deviceChoices: () => get<DeviceChoices>("/api/devices/choices"),
  saveDeviceChoices: (c: DeviceChoices) => put<DeviceChoices>("/api/devices/choices", c),
  uploadKey: (name: string) => post<{ id: string; name: string; token: string; url: string }>("/api/devices/upload-keys", { name }),
  importFit: (files: File[]) => {
    const form = new FormData();
    files.forEach((f) => form.append("file", f, f.name));
    return post<{ workouts: number; samples: number; sleep: number; message: string }>("/api/import/fit", form);
  },

  moods: (days = 30) => get<MoodEntry[]>(`/api/mind/moods?days=${days}`),
  saveMood: (m: MoodEntry) => (m.id ? put<MoodEntry>(`/api/mind/moods/${q(m.id)}`, m) : post<MoodEntry>("/api/mind/moods", m)),
  deleteMood: (id: string) => del<unknown>(`/api/mind/moods/${q(id)}`),
  journal: (days = 90) => get<JournalEntry[]>(`/api/mind/journal?days=${days}`),
  saveJournal: (j: JournalEntry) => (j.id ? put<JournalEntry>(`/api/mind/journal/${q(j.id)}`, j) : post<JournalEntry>("/api/mind/journal", j)),
  deleteJournal: (id: string) => del<unknown>(`/api/mind/journal/${q(id)}`),
  screeners: () => get<ScreenerDefinition[]>("/api/mind/screeners"),
  screenerResults: (days = 365) => get<ScreenerResult[]>(`/api/mind/screeners/results?days=${days}`),
  submitScreener: (screener: string, answers: number[]) => post<ScreenerResult>("/api/mind/screeners/results", { screener, at: Date.now(), answers }),
  deleteScreener: (id: string) => del<unknown>(`/api/mind/screeners/results/${q(id)}`),
  mindSessions: (days = 30) => get<MindfulnessSession[]>(`/api/mind/sessions?days=${days}`),
  saveSession: (s: Omit<MindfulnessSession, "id" | "date">) => post<MindfulnessSession>("/api/mind/sessions", s),
  mindSummary: (days = 30) => get<MindSummary>(`/api/mind/summary?days=${days}`),

  // Guided meditation: the meditations (the same for everyone), sessions, the summary and the nightly reminder.
  meditations: () => get<Meditation[]>("/api/meditations"),
  meditationSessions: (days = 30) => get<MeditationSession[]>(`/api/meditations/sessions?days=${days}`),
  saveMeditationSession: (s: MeditationSession) => post<MeditationSession>("/api/meditations/sessions", s),
  updateMeditationSession: (id: string, s: MeditationSession) => put<MeditationSession>(`/api/meditations/sessions/${q(id)}`, s),
  deleteMeditationSession: (id: string) => del<unknown>(`/api/meditations/sessions/${q(id)}`),
  meditationSummary: (days = 30) => get<MeditationSummary>(`/api/meditations/summary?days=${days}`),
  meditationSettings: () => get<MeditationSettings>("/api/meditations/settings"),
  saveMeditationSettings: (s: MeditationSettings) => put<MeditationSettings>("/api/meditations/settings", s),
  resources: () => get<CrisisResource[]>("/api/mind/resources"),

  cycle: (months = 12) => get<CycleOverview>(`/api/cycle?months=${months}`),
  saveCycleDay: (day: CycleDay) => put<CycleDay>(`/api/cycle/days/${q(day.date)}`, day),
  deleteCycleDay: (date: string) => del<unknown>(`/api/cycle/days/${q(date)}`),

  continence: (days = 7) => get<ContinenceEntry[]>(`/api/continence/entries?days=${days}`),
  saveContinence: (e: ContinenceEntry) => (e.id ? put<ContinenceEntry>(`/api/continence/entries/${q(e.id)}`, e) : post<ContinenceEntry>("/api/continence/entries", e)),
  deleteContinence: (id: string) => del<unknown>(`/api/continence/entries/${q(id)}`),
  continenceSummary: (days = 14) => get<ContinenceSummary>(`/api/continence/summary?days=${days}`),
  continenceWearing: () => get<ContinenceWearing>("/api/continence/wearing"),
  continenceDiary: (date?: string) => get<ContinenceDiary>(`/api/continence/diary${date ? `?date=${q(date)}` : ""}`),
  continenceProducts: (days = 90) => get<ProductStats[]>(`/api/continence/products?days=${days}`),

  meds: (all = false) => get<Medication[]>(`/api/meds${all ? "?all=true" : ""}`),
  saveMed: (m: Medication) => (m.id ? put<Medication>(`/api/meds/${q(m.id)}`, m) : post<Medication>("/api/meds", m)),
  deleteMed: (id: string) => del<unknown>(`/api/meds/${q(id)}`),
  medsDay: (date: string) => get<MedsDay>(`/api/meds/day/${q(date)}`),
  medsHistory: (from: string, to: string) => get<MedsHistory>(`/api/meds/history?from=${q(from)}&to=${q(to)}`),
  logDose: (d: DoseLog) => post<DoseLog>("/api/meds/doses", d),
  deleteDose: (id: string) => del<unknown>(`/api/meds/doses/${q(id)}`),
  labs: () => get<LabResult[]>("/api/labs"),
  saveLab: (l: LabResult) => post<LabResult>("/api/labs", l),
  deleteLab: (id: string) => del<unknown>(`/api/labs/${q(id)}`),

  // Blood pressure and glucose
  bloodPressure: (days = 30) => get<BloodPressure[]>(`/api/vitals/bp?days=${days}`),
  addBloodPressure: (bp: BloodPressure) => post<BloodPressure>("/api/vitals/bp", bp),
  deleteBloodPressure: (id: string) => del<unknown>(`/api/vitals/bp/${q(id)}`),
  glucose: (days = 14) => get<GlucoseReading[]>(`/api/vitals/glucose?days=${days}`),
  addGlucose: (g: GlucoseReading) => post<GlucoseReading>("/api/vitals/glucose", g),
  deleteGlucose: (id: string) => del<unknown>(`/api/vitals/glucose/${q(id)}`),
  vitalsSummary: (days = 30) => get<VitalsSummary>(`/api/vitals/summary?days=${days}`),

  // Drinks
  drinksDay: (date: string) => get<DrinksDay>(`/api/drinks/${q(date)}`),
  saveDrink: (d: Drink) => (d.id ? put<Drink>(`/api/drinks/${q(d.id)}`, d) : post<Drink>("/api/drinks", d)),
  deleteDrink: (id: string) => del<unknown>(`/api/drinks/${q(id)}`),
  drinksSummary: (days = 30) => get<DrinksSummary>(`/api/drinks/summary?days=${days}`),

  // Symptoms and migraines
  symptoms: (days = 30) => get<SymptomEntry[]>(`/api/symptoms/entries?days=${days}`),
  saveSymptom: (e: SymptomEntry) => (e.id ? put<SymptomEntry>(`/api/symptoms/entries/${q(e.id)}`, e) : post<SymptomEntry>("/api/symptoms/entries", e)),
  deleteSymptom: (id: string) => del<unknown>(`/api/symptoms/entries/${q(id)}`),
  migraines: (days = 90) => get<Migraine[]>(`/api/symptoms/migraines?days=${days}`),
  saveMigraine: (m: Migraine) => (m.id ? put<Migraine>(`/api/symptoms/migraines/${q(m.id)}`, m) : post<Migraine>("/api/symptoms/migraines", m)),
  deleteMigraine: (id: string) => del<unknown>(`/api/symptoms/migraines/${q(id)}`),
  symptomsSummary: (days = 90) => get<SymptomsSummary>(`/api/symptoms/summary?days=${days}`),
  // Feeling ill: a cold, flu or COVID (part of Symptoms)
  illness: () => get<IllnessOverview>("/api/illness"),
  illnessEpisode: (id: string) => get<IllnessView>(`/api/illness/${q(id)}`),
  startIllness: (s: IllnessStart) => post<IllnessView>("/api/illness", s),
  updateIllness: (e: IllnessEpisode) => put<IllnessView>(`/api/illness/${q(e.id ?? "")}`, e),
  endIllness: (id: string, at?: number) => post<IllnessView>(`/api/illness/${q(id)}/end`, { at }),
  deleteIllness: (id: string) => del<unknown>(`/api/illness/${q(id)}`),
  saveIllnessCheckIn: (episodeId: string, c: IllnessCheckIn) =>
    (c.id ? put<IllnessCheckIn>(`/api/illness/${q(episodeId)}/checkins/${q(c.id)}`, c) : post<IllnessCheckIn>(`/api/illness/${q(episodeId)}/checkins`, c)),
  deleteIllnessCheckIn: (episodeId: string, id: string) => del<unknown>(`/api/illness/${q(episodeId)}/checkins/${q(id)}`),
  addIllnessTest: (episodeId: string, t: IllnessTest) => post<IllnessView>(`/api/illness/${q(episodeId)}/tests`, t),
  deleteIllnessTest: (episodeId: string, id: string) => del<IllnessView>(`/api/illness/${q(episodeId)}/tests/${q(id)}`),
  zipPlace: (zip: string) => get<Place>(`/api/places/zip/${encodeURIComponent(zip)}`),

  // Habits
  habits: (all = false) => get<Habit[]>(`/api/habits${all ? "?all=true" : ""}`),
  saveHabit: (h: Habit) => (h.id ? put<Habit>(`/api/habits/${q(h.id)}`, h) : post<Habit>("/api/habits", h)),
  deleteHabit: (id: string) => del<unknown>(`/api/habits/${q(id)}`),
  habitsToday: (date?: string) => get<HabitStatus[]>(`/api/habits/today${date ? `?date=${q(date)}` : ""}`),
  tickHabit: (id: string, tick: HabitTick) => put<HabitTick>(`/api/habits/${q(id)}/ticks`, tick),
  habitHistory: (id: string, days = 90) => get<HabitTick[]>(`/api/habits/${q(id)}/history?days=${days}`),

  // Hormone therapy
  hormones: () => get<HormoneOverview>("/api/hormones"),
  saveHormoneSettings: (s: HormoneSettings) => put<HormoneSettings>("/api/hormones/settings", s),
  addDoseChange: (c: DoseChange) => post<DoseChange>("/api/hormones/changes", c),
  deleteDoseChange: (id: string) => del<unknown>(`/api/hormones/changes/${q(id)}`),

  // Life stages
  lifeStage: () => get<LifeStageInfo>("/api/cycle/stage"),
  saveLifeStage: (info: LifeStageInfo) => put<LifeStageInfo>("/api/cycle/stage", info),
  lifeStageOverview: (days = 30) => get<LifeStageOverview>(`/api/cycle/stage/overview?days=${days}`),
  saveKicks: (k: KickSession) => (k.id ? put<KickSession>(`/api/cycle/kicks/${q(k.id)}`, k) : post<KickSession>("/api/cycle/kicks", k)),
  deleteKicks: (id: string) => del<unknown>(`/api/cycle/kicks/${q(id)}`),
  saveContraction: (c: Contraction) => (c.id ? put<Contraction>(`/api/cycle/contractions/${q(c.id)}`, c) : post<Contraction>("/api/cycle/contractions", c)),
  deleteContraction: (id: string) => del<unknown>(`/api/cycle/contractions/${q(id)}`),
  saveFeed: (f: Feed) => (f.id ? put<Feed>(`/api/cycle/feeds/${q(f.id)}`, f) : post<Feed>("/api/cycle/feeds", f)),
  deleteFeed: (id: string) => del<unknown>(`/api/cycle/feeds/${q(id)}`),
  addHotFlash: (h: HotFlash) => post<HotFlash>("/api/cycle/hot-flashes", h),
  deleteHotFlash: (id: string) => del<unknown>(`/api/cycle/hot-flashes/${q(id)}`),

  // Appointments
  appointments: (days = 365, upcoming = false) => get<Appointment[]>(`/api/appointments?days=${days}${upcoming ? "&upcoming=true" : ""}`),
  saveAppointment: (a: Appointment) => (a.id ? put<Appointment>(`/api/appointments/${q(a.id)}`, a) : post<Appointment>("/api/appointments", a)),
  deleteAppointment: (id: string) => del<unknown>(`/api/appointments/${q(id)}`),
  appointmentSuggestions: (id: string) => get<SuggestedQuestion[]>(`/api/appointments/${q(id)}/suggestions`),

  // Sharing
  shares: () => get<Shares>("/api/shares"),
  share: (username: string, modules: Module[]) => post<Share>("/api/shares", { username, modules }),
  changeShare: (id: string, modules: Module[]) => put<Share>(`/api/shares/${q(id)}`, { modules }),
  deleteShare: (id: string) => del<unknown>(`/api/shares/${q(id)}`),

  // Browser notifications, reminders, the digest, webhooks, Home Assistant
  pushKey: () => get<PushKey>("/api/push/key"),
  pushSubscriptions: () => get<PushSubscriptionInfo[]>("/api/push/subscriptions"),
  addPushSubscription: (endpoint: string, p256dh: string, auth: string, name: string) =>
    post<PushSubscriptionInfo>("/api/push/subscriptions", { endpoint, p256dh, auth, name }),
  deletePushSubscription: (id: string) => del<unknown>(`/api/push/subscriptions/${q(id)}`),
  testPush: () => post<unknown>("/api/push/test"),
  upcomingReminders: (hours = 24) => get<PushMessage[]>(`/api/reminders/upcoming?hours=${hours}`),
  latestDigest: () => get<Digest>("/api/digest/latest"),
  digest: (week: string) => get<Digest>(`/api/digest?week=${q(week)}`),
  emailDigest: () => post<unknown>("/api/digest/email-test"),
  smtpStatus: () => get<{ configured: boolean }>("/api/digest/smtp"),
  adminSmtp: () => get<{ settings: SmtpSettings; passwordSet: boolean }>("/api/admin/smtp"),
  saveAdminSmtp: (settings: SmtpSettings, password?: string) => put<{ settings: SmtpSettings; passwordSet: boolean }>("/api/admin/smtp", { settings, password }),
  testAdminSmtp: (to: string) => post<unknown>("/api/admin/smtp/test", { to }),
  webhooks: () => get<Webhook[]>("/api/webhooks"),
  saveWebhook: (w: Webhook) => (w.id ? put<Webhook>(`/api/webhooks/${q(w.id)}`, w) : post<Webhook>("/api/webhooks", w)),
  deleteWebhook: (id: string) => del<unknown>(`/api/webhooks/${q(id)}`),
  testWebhook: (id: string) => post<unknown>(`/api/webhooks/${q(id)}/test`),
  webhookDeliveries: () => get<WebhookDelivery[]>("/api/webhooks/deliveries"),
  integrationKeys: () => get<IntegrationKey[]>("/api/integrations/keys"),
  addIntegrationKey: (name: string) => post<IntegrationKey>("/api/integrations/keys", { name }),
  deleteIntegrationKey: (id: string) => del<unknown>(`/api/integrations/keys/${q(id)}`),

  // Reports, export and the watch
  downloadReport: (from: string, to: string, sections: ReportSectionKey[]) =>
    download(`/api/report.pdf?from=${q(from)}&to=${q(to)}&sections=${sections.join(",")}`, `health-report-${from}-to-${to}.pdf`),
  downloadExport: (from: string, to: string) => download(`/api/export.zip?from=${q(from)}&to=${q(to)}`, `health-export-${from}-to-${to}.zip`),
  watchKey: () => post<IntegrationKey>("/api/watch/keys"),
  downloadFit: (from: string, to: string) => download(`/api/export/fit?from=${q(from)}&to=${q(to)}`, `health-fit-${from}-to-${to}.zip`),

  // Conditions and goals, and which fields show
  conditionCatalog: () => get<ConditionDefinition[]>("/api/conditions/catalog"),
  conditions: () => get<MyConditions>("/api/conditions"),
  saveConditions: (c: MyConditions) => put<MyConditions>("/api/conditions", c),
  fields: () => get<FieldLayout>("/api/fields"),
  /** The person's own field layout, also while viewing someone's share. */
  ownFields: () => request<FieldLayout>("GET", "/api/fields", undefined, "own"),
  saveFields: (c: FieldChoices) => put<FieldLayout>("/api/fields", c),

  // How the person has arranged each screen (always their own: never sent with X-SAMH-View)
  layout: () => get<LayoutPrefs>("/api/layout"),
  saveLayout: (key: string, layout: ScreenLayout) => put<LayoutPrefs>(`/api/layout/${q(key)}`, layout),
  resetLayout: (key: string) => del<LayoutPrefs>(`/api/layout/${q(key)}`),
  saveAllLayouts: (prefs: LayoutPrefs) => put<LayoutPrefs>("/api/layout", prefs),

  // Bladder and bowel, in detail; supplies
  continenceSettings: () => get<ContinenceSettings>("/api/continence/settings"),
  saveContinenceSettings: (s: ContinenceSettings) => put<ContinenceSettings>("/api/continence/settings", s),
  continenceProgress: (weeks = 12) => get<ContinenceProgress>(`/api/continence/progress?weeks=${weeks}`),
  continenceCheckIns: (days = 180) => get<ContinenceCheckIn[]>(`/api/continence/check-ins?days=${days}`),
  addContinenceCheckIn: (c: ContinenceCheckIn) => post<ContinenceCheckIn>("/api/continence/check-ins", c),
  deleteContinenceCheckIn: (id: string) => del<unknown>(`/api/continence/check-ins/${q(id)}`),
  supplies: (all = false) => get<Supply[]>(`/api/supplies${all ? "?all=true" : ""}`),
  saveSupply: (s: Supply) => (s.id ? put<Supply>(`/api/supplies/${q(s.id)}`, s) : post<Supply>("/api/supplies", s)),
  deleteSupply: (id: string) => del<unknown>(`/api/supplies/${q(id)}`),
  supplyStatus: () => get<SupplyStatus[]>("/api/supplies/status"),
  adjustSupply: (id: string, a: SupplyAdjustment) => post<SupplyAdjustment>(`/api/supplies/${q(id)}/adjust`, a),
  supplyLog: (id: string, days = 90) => get<SupplyAdjustment[]>(`/api/supplies/${q(id)}/log?days=${days}`),

  // Cycle settings
  cycleSettings: () => get<CycleSettings>("/api/cycle/settings"),
  saveCycleSettings: (s: CycleSettings) => put<CycleSettings>("/api/cycle/settings", s),

  // Autism and ADHD
  neuroProfile: () => get<NeuroProfile>("/api/neuro/profile"),
  saveNeuroProfile: (p: NeuroProfile) => put<NeuroProfile>("/api/neuro/profile", p),
  overloads: (days = 90) => get<OverloadEvent[]>(`/api/neuro/events?days=${days}`),
  saveOverload: (e: OverloadEvent) => (e.id ? put<OverloadEvent>(`/api/neuro/events/${q(e.id)}`, e) : post<OverloadEvent>("/api/neuro/events", e)),
  deleteOverload: (id: string) => del<unknown>(`/api/neuro/events/${q(id)}`),
  energy: (days = 30) => get<EnergyDay[]>(`/api/neuro/energy?days=${days}`),
  saveEnergy: (d: EnergyDay) => put<EnergyDay>(`/api/neuro/energy/${q(d.date)}`, d),
  /** The social battery, 0 empty … 10 full, for [date]. */
  saveSocialBattery: (date: string, socialBattery: number) => put<EnergyDay>(`/api/neuro/energy/${q(date)}`, { date, socialBattery }),
  // Energy and focus: quick check-ins, and the person's own patterns from them.
  energyChecks: (days = 30) => get<EnergyCheck[]>(`/api/neuro/checks?days=${days}`),
  addEnergyCheck: (c: EnergyCheck) => post<EnergyCheck>("/api/neuro/checks", c),
  deleteEnergyCheck: (id: string) => del<unknown>(`/api/neuro/checks/${q(id)}`),
  energyFocus: (days = 42) => get<EnergyFocus>(`/api/neuro/energy-focus?days=${days}`),
  saveEnergyFocusSettings: (s: EnergyFocusSettings) => put<EnergyFocusSettings>("/api/neuro/energy-focus/settings", s),
  neuroCheckIns: (days = 30) => get<NeuroCheckIn[]>(`/api/neuro/check-ins?days=${days}`),
  addNeuroCheckIn: (c: NeuroCheckIn) => post<NeuroCheckIn>("/api/neuro/check-ins", c),
  deleteNeuroCheckIn: (id: string) => del<unknown>(`/api/neuro/check-ins/${q(id)}`),
  focusSessions: (days = 30) => get<FocusSession[]>(`/api/neuro/focus?days=${days}`),
  saveFocus: (f: FocusSession) => (f.id ? put<FocusSession>(`/api/neuro/focus/${q(f.id)}`, f) : post<FocusSession>("/api/neuro/focus", f)),
  deleteFocus: (id: string) => del<unknown>(`/api/neuro/focus/${q(id)}`),
  routines: () => get<Routine[]>("/api/neuro/routines"),
  saveRoutine: (r: Routine) => (r.id ? put<Routine>(`/api/neuro/routines/${q(r.id)}`, r) : post<Routine>("/api/neuro/routines", r)),
  deleteRoutine: (id: string) => del<unknown>(`/api/neuro/routines/${q(id)}`),
  routineRuns: (days = 14) => get<RoutineRun[]>(`/api/neuro/routines/runs?days=${days}`),
  saveRoutineRun: (r: RoutineRun) => put<RoutineRun>(`/api/neuro/routines/${q(r.routineId)}/runs/${q(r.date)}`, r),
  cards: () => get<CommunicationCard[]>("/api/neuro/cards"),
  saveCards: (cards: CommunicationCard[]) => put<CommunicationCard[]>("/api/neuro/cards", cards),
  neuroSummary: (days = 30) => get<NeuroSummary>(`/api/neuro/summary?days=${days}`),

  // Transition
  transition: () => get<TransitionOverview>("/api/transition"),
  transitionProfile: () => get<TransitionProfile>("/api/transition/profile"),
  saveTransitionProfile: (p: TransitionProfile) => put<TransitionProfile>("/api/transition/profile", p),
  milestoneTemplates: () => get<MilestoneTemplate[]>("/api/transition/templates"),
  milestones: () => get<Milestone[]>("/api/transition/milestones"),
  saveMilestone: (m: Milestone) => (m.id ? put<Milestone>(`/api/transition/milestones/${q(m.id)}`, m) : post<Milestone>("/api/transition/milestones", m)),
  deleteMilestone: (id: string) => del<unknown>(`/api/transition/milestones/${q(id)}`),
  bodyChanges: () => get<BodyChange[]>("/api/transition/changes"),
  saveBodyChange: (c: BodyChange) => (c.id ? put<BodyChange>(`/api/transition/changes/${q(c.id)}`, c) : post<BodyChange>("/api/transition/changes", c)),
  deleteBodyChange: (id: string) => del<unknown>(`/api/transition/changes/${q(id)}`),
  voiceSessions: (days = 180) => get<VoiceSession[]>(`/api/transition/voice?days=${days}`),
  addVoiceSession: (v: VoiceSession) => post<VoiceSession>("/api/transition/voice", v),
  deleteVoiceSession: (id: string) => del<unknown>(`/api/transition/voice/${q(id)}`),
  // The voice trainer: the sound stays in the browser; only the numbers are saved
  voiceProgram: () => get<VoiceProgram>("/api/transition/voice/program"),
  voicePlan: () => get<VoicePlan>("/api/transition/voice/plan"),
  saveVoicePlan: (p: VoicePlan) => put<VoicePlan>("/api/transition/voice/plan", p),
  voiceProgress: () => get<VoiceProgress>("/api/transition/voice/progress"),
  hairRemoval: (days = 365) => get<HairRemovalSession[]>(`/api/transition/hair-removal?days=${days}`),
  addHairRemoval: (h: HairRemovalSession) => post<HairRemovalSession>("/api/transition/hair-removal", h),
  deleteHairRemoval: (id: string) => del<unknown>(`/api/transition/hair-removal/${q(id)}`),
  moments: (days = 90) => get<GenderMoment[]>(`/api/transition/moments?days=${days}`),
  addMoment: (m: GenderMoment) => post<GenderMoment>("/api/transition/moments", m),
  deleteMoment: (id: string) => del<unknown>(`/api/transition/moments/${q(id)}`),

  // Progress photos
  photos: (album?: string, days?: number) => get<Photo[]>(`/api/photos?${album ? `album=${q(album)}&` : ""}${days ? `days=${days}` : ""}`),
  photoAlbums: () => get<PhotoAlbum[]>("/api/photos/albums"),
  uploadPhoto: (file: Blob, photo: Photo, name = "photo.jpg") => {
    const form = new FormData();
    form.append("file", file, name);
    form.append("photo", JSON.stringify(photo));
    return post<Photo>("/api/photos", form);
  },
  savePhoto: (p: Photo) => put<Photo>(`/api/photos/${q(p.id!)}`, p),
  deletePhoto: (id: string) => del<unknown>(`/api/photos/${q(id)}`),

  // The AI assistant
  adminAi: () => get<AiSettings>("/api/admin/ai"),
  saveAdminAi: (s: AiSettings) => put<AiSettings>("/api/admin/ai", s),
  setAiKey: (apiKey: string, provider: AiProviderKind = "ANTHROPIC") => put<AiSettings>("/api/admin/ai/key", { apiKey, provider }),
  deleteAiKey: (provider: AiProviderKind = "ANTHROPIC") => del<AiSettings>(`/api/admin/ai/key?provider=${provider}`),
  testAi: () => post<{ ok: boolean; message: string }>("/api/admin/ai/test"),
  /** A made-up month through the model as set up: no one's data. */
  testAiModel: () => post<AiModelTestResult>("/api/admin/ai/model-test"),
  aiStatus: () => get<AiStatus>("/api/ai/status"),
  /** Suggested open models for a self-hosted assistant. */
  aiModels: () => get<AiModelGuide>("/api/ai/models"),
  /** The person's own self-hosted model, where the admin allows it (404 while there's none). */
  aiOwnModel: () => get<AiOwnModel>("/api/ai/own-model"),
  saveAiOwnModel: (m: AiOwnModelInput) => put<AiOwnModel>("/api/ai/own-model", m),
  deleteAiOwnModel: () => del<unknown>("/api/ai/own-model"),
  testAiOwnModel: () => post<AiModelTestResult>("/api/ai/own-model/test"),
  /** What the assistant noticed and the app's data checks: the person's own, never shared. */
  aiInsights: () => get<AiInsights>("/api/ai/insights"),
  saveAiInsightSettings: (s: AiInsightSettings) => put<AiInsightSettings>("/api/ai/insights/settings", s),
  aiInsightAct: (id: string, action: AiInsightAction) => post<AiInsight>(`/api/ai/insights/${q(id)}`, action),
  aiInsightsSeen: () => post<unknown>("/api/ai/insights/seen"),
  aiInsightsRun: () => post<AiInsights>("/api/ai/insights/run"),
  /** Where the person's data can go, and pausing each way out (Settings › Where your data goes). Never shared. */
  privacy: () => get<DataMap>("/api/privacy"),
  pausePrivacy: (path: DataPath, paused: boolean) => put<DataMap>(`/api/privacy/${q(path)}`, { paused }),
  /** Medical records from patient portals (You › Medical records). Always the person's own: never shared. */
  records: () => get<HealthRecords>("/api/records"),
  recordOrganizations: (query: string) => get<RecordOrganization[]>(`/api/records/organizations?q=${q(query)}`),
  connectRecords: (connect: RecordConnect) => post<RecordAuthorize>("/api/records/connect", connect),
  /** Finishes connecting once the portal has sent the browser back with ?confirm=: only then is it connected. */
  confirmRecords: (token: string) => post<RecordConnection>("/api/records/confirm", { token }),
  syncRecords: (id: string) => post<RecordConnection>(`/api/records/${q(id)}/sync`),
  /** Forgets a portal; with [keep], what it brought in stays. */
  disconnectRecords: (id: string, keep: boolean) => del<unknown>(`/api/records/${q(id)}?keep=${keep}`),
  recordItems: (kind?: RecordKind, connection?: string) => {
    const params = new URLSearchParams();
    if (kind) params.set("kind", kind);
    if (connection) params.set("connection", connection);
    const query = params.toString();
    return get<RecordItem[]>(`/api/records/items${query ? `?${query}` : ""}`);
  },
  saveAiConsent: (c: AiConsent) => put<AiConsent>("/api/ai/consent", c),
  withdrawAiConsent: () => del<unknown>("/api/ai/consent"),
  aiChat: (messages: AiMessage[]) => post<AiChatReply>("/api/ai/chat", { messages }),
  aiBreakdown: (task: string, detail?: string) => post<AiBreakdownReply>("/api/ai/breakdown", { task, detail }),
  aiAudit: (days = 30) => get<AiAuditEntry[]>(`/api/ai/audit?days=${days}`),
  /** A photo of a meal (already shrunk and stripped of its details here), estimated. Never while viewing a share. */
  aiFoodPhoto: (photo: Blob, meal?: Meal, note?: string) => {
    if (viewingOwner()) return Promise.reject(new ApiError(403, "You're looking at someone else's data, so nothing can be changed here."));
    const form = new FormData();
    form.append("photo", photo, "meal.jpg");
    if (meal) form.append("meal", meal);
    if (note?.trim()) form.append("note", note.trim());
    return post<FoodPhotoEstimate>("/api/ai/food-photo", form);
  },
  /** "How much did I have?": a photo (and the package's, if given), already shrunk here, as servings of the food. */
  aiPortion: (photo: Blob, pack: Blob | null, food: PortionFood, note?: string) => {
    if (viewingOwner()) return Promise.reject(new ApiError(403, "You're looking at someone else's data, so nothing can be changed here."));
    const form = new FormData();
    form.append("food", JSON.stringify(food));
    if (note?.trim()) form.append("note", note.trim());
    form.append("photo", photo, "food.jpg");
    if (pack) form.append("package", pack, "package.jpg");
    return post<PortionEstimate>("/api/ai/portion", form);
  },

  users: () => get<User[]>("/api/admin/users"),
  /** A new account, with no password: its set-up link (shown this once; emailed to [email] too where mail is set up). */
  createUser: (username: string, displayName: string, role: string, email?: string) =>
    post<PasswordResetLink>("/api/admin/users", { username, displayName, role, ...(email ? { email } : {}) }),
  updateUser: (id: string, change: { displayName?: string; role?: string; disabled?: boolean }) => patch<User>(`/api/admin/users/${q(id)}`, change),
  deleteUser: (id: string) => del<unknown>(`/api/admin/users/${q(id)}`),
  /** Starts a password reset the person finishes themselves: the link, shown this once. [lostTwoFactor]: the reset lets them set two-factor up again. */
  startReset: (id: string, lostTwoFactor = false) => post<PasswordResetLink>(`/api/admin/users/${q(id)}/reset`, { lostTwoFactor }),
  /** The reset page: whose link it is, and whether a code is needed too (410 when it's run out or been used). */
  resetCheck: (token: string) => post<ResetCheck>("/api/auth/reset/check", { token }),
  finishReset: (token: string, password: string, code?: string) => post<ResetDone>("/api/auth/reset", { token, password, ...(code ? { code } : {}) }),
  signOutUser: (id: string) => del<unknown>(`/api/admin/users/${q(id)}/sessions`),
  adminSettings: () => get<AdminSettings>("/api/admin/settings"),
  /** Saves the server's settings; each secret given is changed (an empty one removes it), the rest kept. */
  saveSettings: (settings: ServerSettings, secrets: SettingsSecrets = {}) => put<AdminSettings>("/api/admin/settings", { settings, ...secrets }),
  testOidc: (oidc: OidcSettings) => post<{ ok: boolean; message: string }>("/api/admin/oidc/test", oidc),
  /** Admin › Medical records: a new key to sign with (the one before stays published 30 days). */
  newRecordKey: () => post<RecordKeyInfo[]>("/api/admin/records/keys"),
  testOrchestrator: (url: string) => post<{ ok: boolean; message: string }>("/api/admin/orchestrator/test", { url }),
  // USDA's food list kept on this server (Admin › Food search).
  usdaLocal: () => get<UsdaLocalStatus>("/api/admin/usda-local"),
  downloadUsdaLocal: () => post<UsdaLocalStatus>("/api/admin/usda-local/download"),
  checkUsdaLocal: () => post<UsdaLocalStatus>("/api/admin/usda-local/check"),
  removeUsdaLocal: () => del<UsdaLocalStatus>("/api/admin/usda-local"),
  // Admin › Security: the database's encryption, and encrypted backups.
  security: () => get<SecurityStatus>("/api/admin/security"),

  /** Settings › Security: always the person's own (never a share's). */
  mySecurity: () => get<SecurityOverview>("/api/security"),
  twoFactor: () => get<TwoFactorStatus>("/api/security/two-factor"),
  setUpTwoFactor: () => post<TwoFactorSetup>("/api/security/two-factor/setup"),
  confirmTwoFactor: (code: string) => post<RecoveryCodes>("/api/security/two-factor/confirm", { code }),
  newRecoveryCodes: (code: string) => post<RecoveryCodes>("/api/security/two-factor/recovery-codes", { code }),
  turnOffTwoFactor: (password: string, code: string) => post<TwoFactorStatus>("/api/security/two-factor/off", { password, code }),
  passkeys: () => get<PasskeyList>("/api/security/passkeys"),
  /** "It's you" before adding one: the password (and code), or a passkey's answer to confirmPasskeyOptions. */
  confirmPasskeyOptions: () => post<PasskeyOptions>("/api/security/passkeys/confirm/options"),
  confirmForPasskeys: (confirm: PasskeyConfirm) => post<{ until: number }>("/api/security/passkeys/confirm", confirm),
  addPasskeyOptions: () => post<PasskeyOptions>("/api/security/passkeys/options"),
  addPasskey: (token: string, credential: Record<string, unknown>, name: string) => post<Passkey>("/api/security/passkeys", { token, credential, name }),
  renamePasskey: (id: string, name: string) => patch<Passkey>(`/api/security/passkeys/${q(id)}`, { name }),
  removePasskey: (id: string) => del<PasskeyList>(`/api/security/passkeys/${q(id)}`),
  accessHistory: (days: number) => get<AccessHistory>(`/api/security/history?days=${days}`),
  signIns: () => get<SignInSession[]>("/api/security/sessions"),
  signOutSession: (id: string) => del<SignedOut>(`/api/security/sessions/${q(id)}`),
  signOutOthers: () => post<SignedOut>("/api/security/sessions/sign-out-others"),
  idle: () => get<IdleSettings>("/api/security/idle"),
  saveIdle: (choice: IdleSignOut) => put<IdleSettings>("/api/security/idle", { choice }),
  /** The first-run notice's "Got it". */
  gotNotice: () => post<DisclaimerStatus>("/api/security/disclaimer"),

  /** Insurance claims (Care › Claims): always the person's own, never shared. */
  claims: (days = 730, status?: ClaimStatus) => get<Claim[]>(`/api/claims?days=${days}${status ? `&status=${status}` : ""}`),
  claimsSummary: () => get<ClaimsSummary>("/api/claims/summary"),
  /** One claim; opening it marks it seen. */
  claim: (id: string) => get<Claim>(`/api/claims/${q(id)}`),
  dismissClaim: (id: string) => post<Claim>(`/api/claims/${q(id)}/dismiss`),
  shredUnencryptedCopy: () => del<SecurityStatus>("/api/admin/security/unencrypted-copy"),
  downloadBackup: () => download("/api/admin/backup", `samh-backup-${new Date().toISOString().slice(0, 10)}.zip`),
  /** Admin › Security › Back up automatically. */
  autoBackups: () => get<BackupStatus>("/api/admin/backups"),
  saveAutoBackups: (schedule: BackupSchedule) => put<BackupStatus>("/api/admin/backups", schedule),
  backUpNow: () => post<BackupStatus>("/api/admin/backups/run"),
  /** High availability: which server this is (no sign-in needed). */
  ha: () => get<HaInfo>("/api/ha"),
  /** Admin › Server › High availability. */
  haStatus: () => get<HaStatus>("/api/admin/ha"),
  haPairingCode: () => post<HaPairingCode>("/api/admin/ha/pairing-code"),
  /** Everything on this server is replaced by the main's: [confirm] must be true. */
  haPair: (request: HaPairRequest) => post<HaStatus>("/api/admin/ha/pair", request),
  /** On a standby; 409 main_unreachable unless [force]. */
  haPromote: (body: HaConfirm) => post<HaStatus>("/api/admin/ha/promote", body),
  haMakeStandby: () => post<HaStatus>("/api/admin/ha/make-standby", { confirm: true } satisfies HaConfirm),
  haPause: (paused: boolean) => post<HaStatus>("/api/admin/ha/pause", { paused } satisfies HaPause),
  haUnpair: () => post<HaStatus>("/api/admin/ha/unpair", { confirm: true } satisfies HaConfirm),
  haSettings: (change: HaSettingsChange) => put<HaStatus>("/api/admin/ha/settings", change),
};
