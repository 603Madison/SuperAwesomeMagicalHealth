// The API's models: the web app's copies of shared/src/main/kotlin/com/health/api/*.kt.

export type Role = "ADMIN" | "USER";
export type SessionKind = "WEB" | "APP" | "UPLOAD" | "MCP" | "MCP_WRITE" | "MCP_ALL" | "INTEGRATION" | "WATCH";

export interface User {
  id: string;
  username: string;
  displayName: string;
  role: Role;
  breakGlass: boolean;
  disabled: boolean;
  oidc: boolean;
  hasPassword: boolean;
  createdAt: number;
  lastLoginAt?: number;
  /** An admin chose the password for a new account: until the person chooses their own, only that (and signing out) works. */
  mustChangePassword?: boolean;
  /** When an admin last chose the password (a new account's, or an old-style reset), so the person can notice. */
  passwordSetByAdminAt?: number;
  /** Two-factor sign-in is on (the secret is never sent). */
  twoFactor?: boolean;
  /** When an admin last turned two-factor off (with an old-style password reset), so the person can notice. */
  twoFactorClearedByAdminAt?: number;
  /** When the person last reset their password with a link an admin started. */
  passwordResetAt?: number;
  /** Their reset turned a lost two-factor off: their next password sign-in sets it up again first. */
  twoFactorSetupDue?: boolean;
  /** Admin › People only: where the latest reset an admin started stands (never the link). */
  reset?: PasswordResetStatus;
  /** Their data is locked with their own key (single sign-on accounts; Admin › People sees only this). */
  ownKey?: boolean;
}

/** The sign-in waiting under a code another device shows (/link). */
export interface DeviceRequest {
  userCode: string;
  deviceName: string;
  expiresIn: number;
}

// ---- Password resets (Security.kt): an admin starts one, the person finishes it at /reset ----

export type PasswordResetState = "STARTED" | "COMPLETED" | "EXPIRED";

/** What a link is for: a new account's first password (72 hours), or a reset (24 hours). */
export type PasswordResetPurpose = "RESET" | "SET_UP";

/** Where the latest reset an admin started stands, as Admin › People shows it. */
export interface PasswordResetStatus {
  state: PasswordResetState;
  startedAt: number;
  expiresAt: number;
  completedAt?: number;
  lostTwoFactor?: boolean;
  emailed?: boolean;
  purpose?: PasswordResetPurpose;
}

/** POST /api/admin/users/{id}/reset, and POST /api/admin/users (a new account's set-up link) → PasswordResetLink: shown to the admin this once. */
export interface PasswordResetLink {
  url: string;
  expiresAt: number;
  emailed: boolean;
  lostTwoFactor: boolean;
  user: User;
  purpose?: PasswordResetPurpose;
}

/** POST /api/auth/reset/check {token}. */
export interface ResetCheck {
  username: string;
  displayName: string;
  expiresAt: number;
  /** Two-factor stays on: a current code or a recovery code is needed too. */
  needsCode: boolean;
  /** Two-factor is turned off with the reset, to be set up again at the next sign-in. */
  lostTwoFactor: boolean;
  /** SET_UP: a new account choosing its first password. */
  purpose?: PasswordResetPurpose;
}

/** POST /api/auth/reset {token, password, code?}. */
export interface ResetDone {
  username: string;
  twoFactorSetupNext?: boolean;
  purpose?: PasswordResetPurpose;
}

/** A reset an admin started for this person, not used or run out yet. */
export interface PasswordResetPending {
  startedAt: number;
  expiresAt: number;
  emailed?: boolean;
}

export interface SessionInfo {
  id: string;
  kind: SessionKind;
  name: string;
  createdAt: number;
  lastSeenAt: number;
  expiresAt: number;
  current: boolean;
  scope?: Module[];
}

export interface AuthConfig {
  serverName: string;
  version: string;
  localLogin: boolean;
  oidc?: { label: string };
  /** Whether apps may sign in with a ticket from SuperAwesomeMagicalOrchestrator. */
  orchestrator?: boolean;
  /** Where passkeys sign in (the host they're tied to); absent: not offered. */
  passkeyRpId?: string | null;
}

// ---- Security (shared Security.kt; docs/API.md, "Security") ----

/** The first-run notice (Notices.DISCLAIMER), shown once per person; the server's DisclaimerStatus carries it too. */
export const DISCLAIMER =
  "This app isn't covered by HIPAA and isn't HIPAA compliant. It follows HIPAA's security safeguards where it can, " +
  "but it's software you or someone you trust runs, so put in only what you're comfortable with.";
export const DISCLAIMER_BUTTON = "Got it";

/** POST /api/auth/login with app: true / false. */
export interface LoginRequest {
  username: string;
  password: string;
  app?: boolean;
  deviceName?: string;
}

/** A sign-in. With twoFactorSetupRequired, only setting up two-factor (and the notice, and signing out) works until it's done. */
export interface SignedIn {
  user: User;
  token?: string;
  twoFactorSetupRequired?: boolean;
}

/** GET /api/me. */
export interface Me {
  user: User;
  session: SessionInfo;
  /** Show the first-run notice; "Got it" is POST /api/security/disclaimer. */
  showDisclaimer?: boolean;
  twoFactorSetupRequired?: boolean;
  /** Their own key (OwnKeyStatus); OFF for everyone who hasn't turned it on. */
  ownKey?: OwnKeyState;
  /** This sign-in doesn't have their key yet: sealed areas show OWN_KEY_LOCKED (GET /api/keys for more). */
  locked?: boolean;
  /** Offer "Lock my data with my own key" after the first-run notice, once (POST /api/keys/offer puts it away). */
  offerOwnKey?: boolean;
}

export type SignInMethod = "PASSWORD" | "TWO_FACTOR" | "RECOVERY_CODE" | "SSO" | "ORCHESTRATOR" | "APP_APPROVAL" | "PASSKEY";
export type SecondStepMethod = "TOTP" | "RECOVERY_CODE";

export interface SecondStep {
  token: string;
  expiresAt: number;
  methods: SecondStepMethod[];
}

/** POST /api/auth/login's answer (HTTP 401) when the password was right and a code is needed. */
export interface SecondStepNeeded {
  error: string;
  secondStep: SecondStep;
}

/** POST /api/auth/login/code. */
export interface SecondStepRequest {
  token: string;
  /** Six digits from the authenticator app, or a recovery code ("abcde-fghjk", any case). */
  code: string;
}

export interface TwoFactorStatus {
  available: boolean;
  enabled: boolean;
  enabledAt?: number;
  recoveryCodesLeft: number;
  required: boolean;
  clearedByAdminAt?: number;
}

/** POST /api/security/two-factor/setup: show otpauthUri as a QR code, and secret for typing in. */
export interface TwoFactorSetup {
  secret: string;
  otpauthUri: string;
  issuer: string;
  accountName: string;
  algorithm: string;
  digits: number;
  periodSeconds: number;
  expiresAt: number;
}

export interface CodeRequest {
  code: string;
}

export interface TwoFactorOff {
  password: string;
  code: string;
}

// ---- Passkeys (shared Security.kt; docs/API.md, "Passkeys") ----

/** One of the person's passkeys: never its key. */
export interface Passkey {
  id: string;
  name: string;
  createdAt: number;
  lastUsedAt?: number | null;
  /** "internal", "hybrid", "usb", "nfc", "ble". */
  transports: string[];
  aaguid?: string | null;
  /** Kept by a password manager that syncs it. */
  synced: boolean;
}

/** GET /api/security/passkeys. */
export interface PasskeyList {
  available: boolean;
  passkeys: Passkey[];
  rpId?: string | null;
  why?: string | null;
  /** Until when this sign-in may add one without confirming again. */
  confirmedUntil?: number | null;
  /** Confirming with the password takes a code too. */
  confirmNeedsCode: boolean;
}

/** What the authenticator is handed (WebAuthn's options JSON, base64url), and the token that goes back with its answer. */
export interface PasskeyOptions {
  token: string;
  publicKey: Record<string, unknown>;
  expiresAt: number;
}

/** POST /api/security/passkeys/confirm: the password (and code), or a passkey's answer. */
export interface PasskeyConfirm {
  password?: string;
  code?: string;
  token?: string;
  credential?: Record<string, unknown>;
}

/** Shown once, never again. */
export interface RecoveryCodes {
  codes: string[];
  status: TwoFactorStatus;
}

export type IdleSignOut = "OFF" | "MINUTES_15" | "HOUR_1" | "HOURS_8" | "DAY_1" | "WEEK_1";

/** Each choice's words (IdleSignOut.label). */
export const IDLE_SIGN_OUT_LABELS: Record<IdleSignOut, string> = {
  OFF: "Off", MINUTES_15: "15 minutes", HOUR_1: "1 hour", HOURS_8: "8 hours", DAY_1: "1 day", WEEK_1: "1 week",
};

/** GET/PUT /api/security/idle. */
export interface IdleSettings {
  choice: IdleSignOut;
  /** What applies (the admin's maximum if that's shorter); absent: off. */
  effectiveMinutes?: number | null;
  adminMaximum?: IdleSignOut | null;
  choices: IdleSignOut[];
}

export interface IdleChange {
  choice: IdleSignOut;
}

/** GET /api/security/sessions: browsers and apps signed in. */
export interface SignInSession {
  id: string;
  kind: SessionKind;
  device: string;
  createdAt: number;
  lastSeenAt: number;
  expiresAt: number;
  current: boolean;
  signedInFrom?: string;
  method?: SignInMethod;
}

export interface SignedOut {
  count: number;
}

/** Kinds a newer server adds read as OTHER on the Kotlin side; show them by `what`. */
export type AccessKind =
  | "SIGN_IN" | "SIGN_IN_FAILED" | "SIGN_OUT" | "KEY_MADE" | "TWO_FACTOR_ON" | "TWO_FACTOR_OFF" | "RECOVERY_CODES_MADE"
  | "RECOVERY_CODE_USED" | "PASSWORD_CHANGED" | "SHARE_VIEWED" | "CONNECTOR_USED" | "RECORDS_SYNCED" | "EXPORT" | "REPORT"
  | "DATA_PATH_CHANGED" | "OWN_KEY_ON" | "OWN_KEY_OFF" | "DEVICE_APPROVED" | "RECOVERY_KEY_USED" | "KEY_WRAPPED"
  | "PASSKEY_ADDED" | "PASSKEY_REMOVED" | "PASSKEY_USED"
  /** The assistant: turned on or off, its model changed, each insights run (counts only). */
  | "ASSISTANT" | "OTHER";

export interface AccessEvent {
  id: string;
  at: number;
  kind: AccessKind;
  what: string;
  /** A day's summary: the last time. */
  until?: number;
  count?: number;
  method?: SignInMethod;
  ip?: string;
  device?: string;
  sessionId?: string;
  session?: string;
  newDevice?: boolean;
  attention?: boolean;
}

/** GET /api/security/history?days= (1–400, default 30). */
export interface AccessHistory {
  events: AccessEvent[];
  days: number;
  keptDays: number;
}

export interface DisclaimerStatus {
  text: string;
  button: string;
  version: number;
  acknowledgedAt?: number;
  show: boolean;
}

/** GET /api/security. */
export interface SecurityOverview {
  twoFactor: TwoFactorStatus;
  idle: IdleSettings;
  disclaimer: DisclaimerStatus;
  passwordSetByAdminAt?: number;
  historyKeptDays: number;
  /** When the person last reset their password with a link an admin started. */
  passwordResetAt?: number;
  /** A reset an admin started for them that can still be used. */
  resetPending?: PasswordResetPending;
}

export type Metric =
  | "HEART_RATE" | "RESTING_HEART_RATE" | "HRV" | "SPO2" | "RESPIRATORY_RATE" | "SKIN_TEMPERATURE" | "TEMPERATURE_DEVIATION"
  | "STRESS" | "STEPS" | "DISTANCE" | "ACTIVE_CALORIES" | "FLOORS" | "WEIGHT" | "BODY_FAT"
  | "BLOOD_PRESSURE_SYSTOLIC" | "BLOOD_PRESSURE_DIASTOLIC" | "BLOOD_GLUCOSE"
  | "WAIST" | "HIPS" | "CHEST" | "BUST" | "UNDERBUST" | "SHOULDERS" | "NECK" | "UPPER_ARM" | "THIGH" | "CALF"
  /** From a chest strap's beat-to-beat timing: the share (0–100) of a five-minute window's stretches that looked irregular. */
  | "IRREGULAR_RHYTHM"
  /** A thermometer's reading of the body (°C), unlike SKIN_TEMPERATURE, a ring's or watch's through the night. */
  | "BODY_TEMPERATURE"
  /** From a body composition scale: muscle in kg, water as a share of weight. */
  | "MUSCLE_MASS" | "BODY_WATER";

/** Each reading's name (Metric.label). */
export const METRIC_LABELS: Record<Metric, string> = {
  HEART_RATE: "Heart rate", RESTING_HEART_RATE: "Resting heart rate", HRV: "Heart rate variability", SPO2: "Blood oxygen",
  RESPIRATORY_RATE: "Respiratory rate", SKIN_TEMPERATURE: "Skin temperature", TEMPERATURE_DEVIATION: "Temperature deviation",
  STRESS: "Stress", STEPS: "Steps", DISTANCE: "Distance", ACTIVE_CALORIES: "Active calories", FLOORS: "Floors climbed",
  WEIGHT: "Weight", BODY_FAT: "Body fat", BLOOD_PRESSURE_SYSTOLIC: "Systolic blood pressure", BLOOD_PRESSURE_DIASTOLIC: "Diastolic blood pressure",
  BLOOD_GLUCOSE: "Blood glucose", WAIST: "Waist", HIPS: "Hips", CHEST: "Chest", BUST: "Bust", UNDERBUST: "Underbust",
  SHOULDERS: "Shoulders", NECK: "Neck", UPPER_ARM: "Upper arm", THIGH: "Thigh", CALF: "Calf", IRREGULAR_RHYTHM: "Irregular rhythm",
  BODY_TEMPERATURE: "Body temperature", MUSCLE_MASS: "Muscle mass", BODY_WATER: "Body water",
};

export interface Sample {
  metric: Metric;
  start: number;
  end?: number;
  value: number;
  id?: number;
  source?: string;
}

export type SleepStage = "AWAKE" | "LIGHT" | "DEEP" | "REM" | "ASLEEP";

export interface StageSpan {
  stage: SleepStage;
  start: number;
  end: number;
}

export type WorkoutType =
  | "WALK" | "RUN" | "CYCLE" | "SWIM" | "STRENGTH" | "HIIT" | "YOGA" | "PILATES" | "HIKE" | "ROW" | "ELLIPTICAL"
  | "DANCE" | "SPORT" | "CLIMB" | "SKI" | "OTHER";

export interface Workout {
  type: WorkoutType;
  start: number;
  end: number;
  name?: string;
  distanceM?: number;
  activeCalories?: number;
  avgHeartRate?: number;
  maxHeartRate?: number;
  steps?: number;
  effort?: number;
  note?: string;
  id?: string;
  deviceId?: string;
  source?: string;
  manual?: boolean;
}

/**
 * Where data comes from. HEART_RATE_STRAP: any standard Bluetooth heart rate strap, worn on the chest.
 * BP_MONITOR, GLUCOSE_METER, SCALE, THERMOMETER, PULSE_OXIMETER: devices using Bluetooth's standard
 * health profiles, read by the phone app itself. FITNESS_SENSOR (bike speed and cadence, running) and
 * FITNESS_MACHINE (indoor bikes, treadmills, rowers, cross trainers): recorded by the phone during a workout.
 */
export type DeviceKind =
  | "COLMI_RING" | "PEBBLE" | "GARMIN" | "HEALTH_CONNECT" | "GADGETBRIDGE" | "FIT_FILE" | "PHONE" | "HEART_RATE_STRAP" | "BP_MONITOR" | "GLUCOSE_METER"
  | "SCALE" | "THERMOMETER" | "PULSE_OXIMETER" | "FITNESS_SENSOR" | "FITNESS_MACHINE"
  | "MANUAL" | "OTHER";

export interface Device {
  id: string;
  kind: DeviceKind;
  identifier: string;
  name: string;
  model?: string;
  firmware?: string;
  battery?: number;
  lastSyncAt?: number;
  createdAt: number;
  samples: number;
}

/** A night (or a nap): in bed from [start] to [end], with the stages when the device knows them. */
export interface SleepSession {
  start: number;
  end: number;
  stages: StageSpan[];
  id?: string;
  deviceId?: string;
  /** The device's name. */
  source?: string;
  /** Entered by the person rather than recorded. */
  manual?: boolean;
  note?: string;
}

// ---------------------------------------------------------------- The last 24 hours (Health.kt)

/** One reading in [RecentSeries]: at a time, or (for counts like steps) the total from [at] for its bucket. */
export interface RecentPoint {
  at: number;
  value: number;
}

/**
 * One kind of reading over the window (GET /api/recent): its points, oldest first, and a summary.
 * [metric] is missing for a kind the server knows and this version doesn't: skip it. Counts (steps)
 * come as totals per [bucketMinutes], with [total]; the rest with [min], [max], [average] and [latest].
 */
export interface RecentSeries {
  metric?: Metric;
  points: RecentPoint[];
  min?: number;
  max?: number;
  average?: number;
  latest?: RecentPoint;
  total?: number;
  bucketMinutes?: number;
}

/** A device with something recorded in the window (for choosing one). */
export interface RecentDevice {
  id: string;
  name: string;
  kind?: DeviceKind;
  lastSyncAt?: number;
}

/**
 * The last [hours] as recorded (GET /api/recent?hours=24&device=): the nights and naps in it with
 * their stages, and each kind of reading, from [device] alone or (missing) every device.
 * [devices] are every device with something in it. Never reachable through a share.
 */
export interface RecentReadings {
  from: number;
  to: number;
  hours: number;
  device?: string;
  devices: RecentDevice[];
  sleep: SleepSession[];
  series: RecentSeries[];
}

// ---------------------------------------------------------------- Likely body temperature (Health.kt)

/** A time of day a ring's skin reads differently at: the night (10 pm to 8 am) and the day. */
export type DayPart = "NIGHT" | "DAY";

/** How much warmer the body is than the ring's skin at one part of the day (°C). */
export interface LikelyOffset {
  part?: DayPart;
  offset: number;
  pairs: number;
}

/**
 * Likely body temperature (GET /api/temperature/likely?hours=24&device=): an estimate, never a
 * measurement, from the ring's skin adjusted by the person's own thermometer readings. Kept
 * nowhere, never a BODY_TEMPERATURE reading, never used by an alert. All °C.
 */
export interface LikelyTemperature {
  /** The person's choice (off until they turn it on). */
  show: boolean;
  /** At least 5 readings on 3 days are in. */
  ready: boolean;
  deviceId?: string;
  device?: string;
  /** Thermometer readings used, and on how many days. */
  used: number;
  days: number;
  /** How many more, on different days, until it's ready. */
  needed: number;
  /** About how far off it can be, ± °C. */
  spread?: number;
  offsets: LikelyOffset[];
  /** The estimate at the latest skin reading, and that reading. */
  latest?: RecentPoint;
  skin?: RecentPoint;
  /** The window's estimates, for a dashed line. */
  points: RecentPoint[];
  /** An earlier ring whose adjustment is ready, offered to keep for a new one. */
  previousId?: string;
  previous?: string;
  /** Kept from that ring. */
  keptFrom?: string;
}

/** PUT /api/temperature/likely: show it or not; keep (true) the earlier ring's adjustment, or (false) start over. */
export interface LikelyTemperatureInput {
  show?: boolean;
  keep?: boolean;
}

// ---------------------------------------------------------------- Two devices side by side (Health.kt)

/** What two devices are compared on (GET /api/devices/compare), in the server's order. Labels and units: lib/compare.ts. */
export type CompareKey =
  | "ASLEEP" | "DEEP" | "LIGHT" | "REM" | "AWAKE" | "BEDTIME" | "WAKE" | "NIGHT_HEART_RATE" | "LOWEST_HEART_RATE" | "HRV" | "SPO2"
  | "RESPIRATORY_RATE" | "SKIN_TEMPERATURE" | "DAY_HEART_RATE" | "STEPS";

/**
 * Two devices' values for one thing on one night (or day). Readings are compared only over the
 * time both measured (for steps, the hours both were counting), [pairs] being how many such spells
 * there were; sleep is each device's own (pairs 0). For BEDTIME and WAKE, minutes after 6 pm the
 * evening before.
 */
export interface ComparedValue {
  key: CompareKey;
  a?: number;
  b?: number;
  pairs?: number;
}

/** One night: each device's own sleep (missing without one) and the values both had. [date] is the morning it ended. */
export interface ComparedNight {
  date: string;
  a?: SleepSession;
  b?: SleepSession;
  values: ComparedValue[];
}

/** Over every night both measured: their averages and how far apart they were. */
export interface ComparedMetric {
  key: CompareKey;
  /** Nights (for steps, days) both had it. */
  count: number;
  a: number;
  b: number;
  /** [b] minus [a], on average: how much higher (or, below 0, lower) b reads. */
  difference: number;
  /** How far apart they were on average, either way. */
  apart: number;
  /** The smallest and largest difference on a night: how steady it is. */
  lowest: number;
  highest: number;
  /** The spells both measured in, over all of them: for steps, the hours both were counting. Missing from older servers. */
  pairs?: number;
}

/**
 * Two devices side by side (GET /api/devices/compare?a=&b=&days=14): each night, and over them all
 * how far apart they read. [a] is the one to compare against (a chest strap, say), [b] the one being
 * checked. Without a and b, the server picks. [devices] are every device with readings in the time.
 * Never reachable through a share.
 */
export interface DeviceComparison {
  days: number;
  from: string;
  to: string;
  a?: RecentDevice;
  b?: RecentDevice;
  devices: RecentDevice[];
  metrics: ComparedMetric[];
  /** Newest first; only nights either device recorded something in. */
  nights: ComparedNight[];
}

// ---------------------------------------------------------------- Devices measuring the same thing (Devices.kt)

/** One device's part in a combined value. */
export interface SourceValue {
  deviceId: string;
  /** "Colmi R02", "Pebble Time 2". */
  device: string;
  kind?: DeviceKind;
  value: number;
  /** Its share of the result, 0–1 (1 for a device the person chose, 0 for one left out). */
  weight: number;
  /** How many readings it had. */
  readings: number;
  /** Why it counted for less, or not at all. */
  note?: string;
}

/** A number more than one device measured, and the app's own from them. */
export interface CombinedValue {
  metric: Metric;
  value: number;
  sources: SourceValue[];
  /** In plain words: "The average of both, weighted to the ring at night." */
  how: string;
  /** Set when the person chose one device for this reading. */
  chosenDeviceId?: string;
}

/** A night more than one device recorded. */
export interface CombinedSleep {
  sources: SleepSource[];
  how: string;
  /** The device whose stages are shown. */
  stagesFrom?: string;
}

export interface SleepSource {
  deviceId: string;
  device: string;
  start: number;
  end: number;
  asleepMinutes: number;
  staged: boolean;
}

/** Which device to use for a reading: no [deviceId] (or no entry) combines them all. */
export interface MetricChoice {
  metric: Metric;
  deviceId?: string;
}

/** The person's choices (GET/PUT /api/devices/choices): one device per reading, and one for sleep. */
export interface DeviceChoices {
  choices: MetricChoice[];
  sleepDeviceId?: string;
}

export interface CheckIn {
  date: string;
  mood?: number;
  energy?: number;
  stress?: number;
  soreness?: number;
  tags: string[];
  note?: string;
}

export interface Point {
  t: number;
  v: number;
}

export type Meal = "BREAKFAST" | "LUNCH" | "DINNER" | "SNACK";

export interface Nutrients {
  calories: number;
  protein: number;
  carbs: number;
  fat: number;
  fiber?: number;
  sugar?: number;
  saturatedFat?: number;
  sodiumMg?: number;
  /** Vitamins, minerals and the finer fats, where known, each in its unit (lib/micros.ts). Missing means unknown, never none. */
  micros?: Partial<Record<Micronutrient, number>>;
}

/** Food.kt's Micronutrient: labels, units and groups are in lib/micros.ts. */
export type Micronutrient =
  | "TRANS_FAT" | "MONO_FAT" | "POLY_FAT" | "OMEGA_3" | "CHOLESTEROL"
  | "POTASSIUM" | "CALCIUM" | "IRON" | "MAGNESIUM" | "ZINC" | "PHOSPHORUS" | "SELENIUM" | "IODINE"
  | "VITAMIN_A" | "VITAMIN_C" | "VITAMIN_D" | "VITAMIN_E" | "VITAMIN_K" | "THIAMIN" | "RIBOFLAVIN" | "NIACIN" | "VITAMIN_B6" | "FOLATE" | "VITAMIN_B12";
export type MicroGroup = "FATS" | "MINERALS" | "VITAMINS";
/** Whether more is better (up to a point) or less is. */
export type MicroAim = "AT_LEAST" | "AT_MOST";
/** Fibre, sugar, saturated fat and sodium: Nutrients' own fields, each with a target on NutritionTarget. */
export type ExtraNutrient = "FIBER" | "SUGAR" | "SATURATED_FAT" | "SODIUM";

/** A day's target for one nutrient: to reach (AT_LEAST) or stay under (AT_MOST), with an upper limit where one is set. */
export interface MicroTarget {
  micro: Micronutrient;
  amount: number;
  upper?: number;
  /** The person's own, not the reference intake. */
  custom: boolean;
}

/** One nutrient in the targets settings (GET /api/food/targets): `key` is an ExtraNutrient or Micronutrient. */
export interface NutrientTargetSetting {
  key: ExtraNutrient | Micronutrient;
  reference?: number;
  upper?: number;
  own?: number;
}

export interface NutrientTargets {
  items: NutrientTargetSetting[];
  /** "Adult reference intake, female values". */
  basis: string;
  source: string;
}

export interface Food {
  name: string;
  nutrients: Nutrients;
  serving: string;
  servingGrams?: number;
  brand?: string;
  barcode?: string;
  source: "CUSTOM" | "OPEN_FOOD_FACTS" | "MEALIE" | "USDA";
  id?: string;
  uses: number;
  /** Where it came from, to know it again: "mealie:<recipe id>". */
  ref?: string;
  /** Its page there (a Mealie recipe). */
  link?: string;
  /** The whole package in grams, when the food database says. */
  packageGrams?: number;
  /** A Mealie recipe's yield: how many servings it makes. */
  recipeServings?: number;
  /** How well it fits the person's goals, worked out for them; absent while grades are off. */
  grade?: FoodGrade;
  /** How processed it is (NOVA), where it can be told, and how that was told. */
  processing?: Processing;
  processingFrom?: ProcessingFrom;
}

/** How processed a food is, on the NOVA scale (groups 1 to 4). A description, never a score. */
export type Processing = "UNPROCESSED" | "CULINARY" | "PROCESSED" | "ULTRA_PROCESSED";

/** Where a food's processing came from: the person, Open Food Facts, its ingredients, or a best guess from its name. */
export type ProcessingFrom = "YOU" | "OPEN_FOOD_FACTS" | "INGREDIENTS" | "NAME";

/** The share of calories from ultra-processed foods; unknown calories never count as not ultra-processed. */
export interface ProcessedShare {
  calories: number;
  knownCalories: number;
  ultraCalories: number;
  guessedCalories: number;
}

export interface ProcessedDay {
  date: string;
  share: ProcessedShare;
}

/** GET /api/food/processed?from=&to= */
export interface ProcessedRange {
  from: string;
  to: string;
  days: ProcessedDay[];
  total: ProcessedShare;
}

/** A food's grade for the person (A, B, C, D or F) with two or three reasons in plain words. */
export interface FoodGrade { letter: string; reasons: string[] }

/** One thing on the shopping list: by name, or a food found by search or barcode. */
export interface ShoppingItem {
  id: string;
  name: string;
  brand?: string;
  food?: Food;
  checked: boolean;
  addedAt: number;
}

export interface ShoppingList { items: ShoppingItem[] }

export interface FoodEntry {
  date: string;
  meal: Meal;
  name: string;
  nutrients: Nutrients;
  servings: number;
  serving: string;
  brand?: string;
  foodId?: string;
  id?: string;
  loggedAt?: number;
  processing?: Processing;
  processingFrom?: ProcessingFrom;
}

export interface WaterEntry {
  date: string;
  ml: number;
  id?: string;
  at?: number;
}

export interface NutritionTarget {
  calories: number;
  protein: number;
  carbs: number;
  fat: number;
  waterMl: number;
  basis: string;
  micros?: MicroTarget[];
  fiberG?: number;
  sugarG?: number;
  saturatedFatG?: number;
  sodiumMg?: number;
  /** Where the nutrient targets come from: "Adult reference intake, female values". */
  microBasis?: string;
}

export interface FoodDay {
  date: string;
  entries: FoodEntry[];
  water: WaterEntry[];
  totals: Nutrients;
  waterMl: number;
  target: NutritionTarget;
  burned?: number;
  /** The share of the day's calories from ultra-processed foods; absent while it's hidden. */
  processed?: ProcessedShare;
}

export interface FoodSearch {
  mine: Food[];
  online: Food[];
  onlineError?: string;
}

/**
 * Something the person has eaten before, offered for a meal: one food, or a whole meal they've had
 * (then `items` holds each part). `items` are ready to log, one POST /api/food/entries each
 * (`entryInput`); `why` never names an amount.
 */
export interface FoodSuggestion {
  name: string;
  brand?: string;
  serving: string;
  servings: number;
  nutrients: Nutrients;
  meal: Meal;
  items: FoodEntry[];
  why: string;
  timesEaten: number;
  lastEaten?: string;
}

/** GET /api/food/suggestions: ideas for `meal`, best first. With `showNumbers` false, no amounts show at all. */
export interface FoodSuggestions {
  meal: Meal;
  gap?: Nutrients;
  items: FoodSuggestion[];
  showNumbers: boolean;
}

/** Logging a past entry again on `date` at `meal`: the person's food when it was one, else its name and nutrients (as Food.kt's toInput). */
export function entryInput(e: FoodEntry, date: string, meal: Meal): { date: string; meal: Meal; servings: number; food?: Food; name?: string; nutrients?: Nutrients } {
  const f = e.servings > 0 ? 1 / e.servings : 1;
  const each: Nutrients = {
    calories: e.nutrients.calories * f, protein: e.nutrients.protein * f, carbs: e.nutrients.carbs * f, fat: e.nutrients.fat * f,
    ...(e.nutrients.fiber != null ? { fiber: e.nutrients.fiber * f } : {}),
    ...(e.nutrients.sugar != null ? { sugar: e.nutrients.sugar * f } : {}),
    ...(e.nutrients.saturatedFat != null ? { saturatedFat: e.nutrients.saturatedFat * f } : {}),
    ...(e.nutrients.sodiumMg != null ? { sodiumMg: e.nutrients.sodiumMg * f } : {}),
    ...(e.nutrients.micros ? { micros: Object.fromEntries(Object.entries(e.nutrients.micros).map(([k, v]) => [k, (v ?? 0) * f])) } : {}),
  };
  return e.foodId
    ? { date, meal, servings: e.servings, food: { name: e.name, nutrients: each, serving: e.serving, brand: e.brand, id: e.foodId, source: "CUSTOM", uses: 0 } }
    : { date, meal, servings: e.servings, name: e.name, nutrients: each };
}

export type EnergyProfile = "FEMALE" | "MALE" | "AVERAGE";
export type Units = "METRIC" | "IMPERIAL";

export interface Goals {
  steps: number;
  activeCalories: number;
  sleepMinutes: number;
  calories?: number | null;
  protein?: number | null;
  carbs?: number | null;
  fat?: number | null;
  waterMl: number;
  workoutsPerWeek: number;
  targetWeightKg?: number | null;
  weeklyChangeKg: number;
}

export interface Profile {
  birthYear?: number | null;
  heightCm?: number | null;
  energyProfile: EnergyProfile;
  units: Units;
  timezone: string;
  goals: Goals;
  modules: Module[];
  reminders: ReminderPrefs;
  digest: DigestPrefs;
  place?: Place | null;
  vitalsTargets: VitalsTargets;
}

export interface Contributor {
  key: string;
  label: string;
  score: number;
  value: string;
  detail?: string;
}

export interface Score {
  score: number;
  label: string;
  contributors: Contributor[];
}

export interface SleepSummary {
  start: number;
  end: number;
  asleepMinutes: number;
  inBedMinutes: number;
  efficiency: number;
  deepMinutes: number;
  remMinutes: number;
  lightMinutes: number;
  awakeMinutes: number;
  staged: boolean;
  latencyMinutes?: number;
  lowestHeartRate?: number;
  avgHeartRate?: number;
  avgHrv?: number;
  stages: StageSpan[];
  source?: string;
  sessionId?: string;
  /** Where more than one device recorded this night: each one's version, and how the night was worked out. */
  combined?: CombinedSleep;
}

/** Something worth knowing about the day. "alert": a health alert that could need care now (a "warn" one is worth a look). */
export interface Insight {
  tone: "good" | "info" | "warn" | "alert";
  title: string;
  body: string;
  icon: string;
  module?: Module;
  /** The page a tap opens; without one, the module's page (`insightPage`). */
  link?: AppPage;
  /** Food ideas (the protein insight, today only), each logged with one tap. */
  suggestions?: FoodSuggestion[];
  /** The Today card that already shows the same thing: left out while it shows. */
  shownBy?: TodaySection;
}

/** The apps' pages, for an insight to open (Summary.kt's AppPage). */
export type AppPage =
  | "TODAY" | "FOOD" | "MEDS" | "MIND" | "CYCLE" | "CONTINENCE" | "SUPPLIES" | "VITALS" | "HABITS" | "SYMPTOMS" | "HORMONES"
  | "APPOINTMENTS" | "NEURO" | "TRANSITION" | "PHOTOS" | "BODY" | "SLEEP" | "ACTIVITY" | "TRENDS" | "DEVICES" | "ALERTS"
  /** Guided meditation: everyone's (a viewer reaches its sessions only with Mind shared). */
  | "MEDITATION"
  /** Insurance claims: the person's own, never shared. */
  | "CLAIMS"
  /** Feeling ill: a cold, flu or COVID episode (part of Symptoms). */
  | "ILLNESS";

/** A feature's own page (AppPage.of). */
export const MODULE_PAGE: Record<Module, AppPage> = {
  ACTIVITY: "ACTIVITY", SLEEP: "SLEEP", NUTRITION: "FOOD", BODY: "BODY", MIND: "MIND", CYCLE: "CYCLE", CONTINENCE: "CONTINENCE",
  MEDICATIONS: "MEDS", VITALS: "VITALS", HABITS: "HABITS", SYMPTOMS: "SYMPTOMS", HORMONES: "HORMONES", APPOINTMENTS: "APPOINTMENTS",
  NEURO: "NEURO", TRANSITION: "TRANSITION", PHOTOS: "PHOTOS",
};

/** The page an insight opens: its link, else its feature's page; undefined when it's about nothing in particular. */
export function insightPage(i: Insight): AppPage | undefined {
  return i.link ?? (i.module ? MODULE_PAGE[i.module] : undefined);
}

export interface DaySummary {
  date: string;
  readiness?: Score;
  sleep?: Score;
  activity?: Score;
  steps: number;
  distanceM: number;
  activeCalories: number;
  restingCalories?: number;
  floors?: number;
  restingHeartRate?: number;
  avgHeartRate?: number;
  minHeartRate?: number;
  maxHeartRate?: number;
  hrv?: number;
  spo2?: number;
  respiratoryRate?: number;
  temperatureDeviation?: number;
  stress?: number;
  stressDay?: StressDay;
  resilience?: Resilience;
  sleepSummary?: SleepSummary;
  naps: SleepSummary[];
  workouts: Workout[];
  nutrition: Nutrients;
  nutritionTarget?: NutritionTarget;
  waterMl: number;
  drinks?: DrinksDay;
  weightKg?: number;
  bodyFat?: number;
  checkIn?: CheckIn;
  insights: Insight[];
  hourlySteps: number[];
  heartRate: Point[];
  goals: Goals;
  hasData: boolean;
  modules: ModulesToday;
  /** The day's numbers that more than one device measured: each device's value, and the app's own. */
  combined: CombinedValue[];
}

export interface TrendDay {
  date: string;
  readiness?: number;
  sleepScore?: number;
  activityScore?: number;
  steps?: number;
  activeCalories?: number;
  restingHeartRate?: number;
  hrv?: number;
  sleepMinutes?: number;
  deepMinutes?: number;
  remMinutes?: number;
  spo2?: number;
  temperatureDeviation?: number;
  weightKg?: number;
  bodyFat?: number;
  calories?: number;
  protein?: number;
  carbs?: number;
  fat?: number;
  waterMl?: number;
  /** Only where a food that day carried them. */
  fiber?: number;
  sugar?: number;
  saturatedFat?: number;
  sodiumMg?: number;
  micros?: Partial<Record<Micronutrient, number>>;
  workouts: number;
  workoutMinutes: number;
  mood?: number;
  anxiety?: number;
  mindfulMinutes?: number;
  flow?: Flow;
  voids?: number;
  nightVoids?: number;
  leaks?: number;
  dosesTaken?: number;
  dosesDue?: number;
  stressedMinutes?: number;
  restoredMinutes?: number;
  caffeineMg?: number;
  standardDrinks?: number;
  systolic?: number;
  diastolic?: number;
  glucose?: number;
  symptomWorst?: number;
  migraine?: boolean;
  habitsDone?: number;
  habitsDue?: number;
  hotFlashes?: number;
}

export interface Trends {
  from: string;
  to: string;
  days: TrendDay[];
  /** The last day's food targets, for a nutrient's chart. */
  nutritionTarget?: NutritionTarget;
}

export interface OidcSettings {
  enabled: boolean;
  issuer: string;
  clientId: string;
  scopes: string;
  buttonLabel: string;
  usernameClaim: string;
  groupsClaim: string;
  userGroup: string;
  adminGroup: string;
  autoCreateUsers: boolean;
}

export interface ServerSettings {
  serverName: string;
  publicUrl: string;
  localLogin: boolean;
  /** SuperAwesomeMagicalOrchestrator's address; blank: apps don't sign in through it. */
  orchestratorUrl?: string;
  /** Also ask Open Food Facts when USDA doesn't know a food (off for new servers). */
  foodDatabase: boolean;
  crisisResources: CrisisResource[];
  oidc: OidcSettings;
  /** Air pressure for symptom patterns (a rough place goes to the National Weather Service). */
  weather?: boolean;
  smtp?: SmtpSettings;
  /** Let webhooks call addresses on private networks. */
  webhooksPrivateNetworks?: boolean;
  /** Search USDA FoodData Central once an API key is set. */
  usdaFoods?: boolean;
  /** USDA's food list kept on this server instead of asking its online service. */
  usdaLocal?: UsdaLocalSettings;
  /** Medical records: the app registered with each system (secrets are set apart). */
  records?: RecordsSettings;
  /** Ask everyone with a password to use two-factor (set up at their next sign-in). */
  requireTwoFactor?: boolean;
  /** The longest anyone's automatic sign-out may be; null: no limit. */
  maxIdleSignOut?: IdleSignOut | null;
  /** With httpsOnly ON, still take plain HTTP from home-network addresses (AdminSettings.plainHttpRisk says the risk). */
  plainHttpOnHomeNetwork?: boolean;
  /** What plain HTTP gets: WARN by default; ON only from an HTTPS request (else 409). */
  httpsOnly?: HttpsOnly;
}

/** OFF: answered; WARN: answered and noted (the default); ON: sent to HTTPS or refused. */
export type HttpsOnly = "OFF" | "WARN" | "ON";

/** AdminSettings.plainHttp: "Some requests reached this server over plain HTTP (last: …, from a home-network/outside address)". */
export interface PlainHttpStatus {
  lastAt?: number;
  fromHomeNetwork: boolean;
  watchingSince: number;
  /** "Ready to turn on": a day watched, none in the last 24 hours. */
  readyToTurnOn: boolean;
}

/**
 * How a records app proves it's itself to the portal (server ClientAuth): this server's key
 * (`private_key_jwt`, its public half at /api/records/jwks.json) or the client secret (a public client without one).
 */
export type ClientAuth = "SECRET" | "KEY";

/** One registered medical records app: on or off, the client ID the system gave it, and how it proves it's the app. */
export interface PortalApp {
  enabled: boolean;
  clientId: string;
  /** Left out by servers before the choice: SECRET. */
  auth?: ClientAuth;
  /** An insurer's one address (Anthem's sandbox or production, from AdminSettings.recordPresets): https, no slash at the end. */
  fhirBaseUrl?: string;
}

/** An insurer's address to choose from on the admin page (the server's RecordPreset). */
export interface RecordPreset {
  provider: RecordProvider;
  /** "Production", "Sandbox (test members)". */
  label: string;
  /** What it's called where people connect: "Anthem Blue Cross and Blue Shield". */
  organization: string;
  fhirBaseUrl: string;
}

/** One of the server's records keys (never the key itself). */
export interface RecordKeyInfo {
  kid: string;
  createdAt: number;
  /** The one that signs now. */
  current: boolean;
  /** A replaced key: published until then. */
  publishedUntil?: number | null;
}

export interface RecordsSettings {
  epic: PortalApp;
  athena: PortalApp;
  /** Anthem's Patient Access API, for claims (left out by servers before it). */
  anthem?: PortalApp;
}

/** Mail for weekly digests; the password is set apart, at /api/admin/smtp. */
export interface SmtpSettings {
  enabled: boolean;
  host: string;
  port: number;
  security: "NONE" | "STARTTLS" | "TLS";
  username: string;
  from: string;
}

/** The server's UsdaLocalSettings: use the copy on this server; with packaged foods; update by itself. */
export interface UsdaLocalSettings {
  use: boolean;
  packaged: boolean;
  autoUpdate: boolean;
}

/** GET /api/admin/usda-local: USDA's food list kept on this server (the server's UsdaLocalStatus). Sizes in bytes, times in ms. */
export interface UsdaLocalStatus {
  ready: boolean;
  working?: boolean;
  phase?: string | null;
  progress?: number | null;
  release?: string | null;
  packaged?: boolean;
  foods?: number;
  bytes?: number;
  lastUpdated?: number | null;
  lastChecked?: number | null;
  nextCheck?: number | null;
  newer?: string | null;
  error?: string | null;
  errorAt?: number | null;
  everydayDownload: number;
  everydayDisk: number;
  allDownload: number;
  allDisk: number;
}

/** GET /api/admin/security: how the data is kept on disk (the server's SecurityStatus). Times in ms. */
export interface SecurityStatus {
  databaseEncrypted: boolean;
  cipher?: string | null;
  /** "data-folder", "key-file" or "environment"; null for a test server in memory. */
  keySource?: string | null;
  /** "Database encrypted · key from …", or what's wrong. */
  line: string;
  warnings?: string[];
  /** The unencrypted copy from before encryption is shredded after this. */
  unencryptedCopyUntil?: number | null;
  photosSealed?: boolean;
}

/** Admin › Security › Back up automatically (the server's BackupSchedule). A blank folder is `<data>/backups`. */
export interface BackupSchedule {
  every: "OFF" | "DAILY" | "WEEKLY";
  keep: number;
  folder: string;
}

/** GET /api/admin/backups (the server's BackupStatus). Times in ms. */
export interface BackupStatus {
  schedule: BackupSchedule;
  /** Where they go now. */
  folder: string;
  defaultFolder: string;
  running?: boolean;
  lastAt?: number | null;
  lastFile?: string | null;
  lastBytes?: number | null;
  /** Why the last try made no backup, in plain words. */
  lastError?: string | null;
  lastErrorAt?: number | null;
  nextAt?: number | null;
  /** How many of its backups are in the folder. */
  kept?: number;
}

export interface AdminSettings {
  settings: ServerSettings;
  oidcClientSecretSet: boolean;
  redirectUri: string;
  /** Whether a USDA FoodData Central API key is saved (never sent back). */
  usdaApiKeySet?: boolean;
  /** The medical records apps whose client secret is saved (never sent back). */
  recordSecretsSet?: RecordProvider[];
  /** The address to register with Epic and athenahealth as the redirect URI. */
  recordsRedirectUri?: string;
  /** The JWK Set URL to register with Epic: this server's public keys. */
  recordsJwksUrl?: string;
  /** The JWK Set URL for Epic's non-production (test) systems. */
  recordsTestJwksUrl?: string;
  /** Where an insurer's API is, to choose from (Anthem's sandbox and production). */
  recordPresets?: RecordPreset[];
  /** The keys published there; empty until the first is needed. */
  recordKeys?: RecordKeyInfo[];
  fromEnvironment: string[];
  version: string;
  /** SAMH_ALLOW_HTTP is on: plain HTTP from anywhere (development and tests only). */
  allowHttpForDevelopment?: boolean;
  /** Whether this request reached the server over HTTPS. */
  requestOverHttps?: boolean;
  /** What to say beside the home-network plain HTTP option before it's turned on. */
  plainHttpRisk?: string;
  /** Plain HTTP that HTTPS only would turn away, lately. */
  plainHttp?: PlainHttpStatus;
}

// ---- Health modules (shared/src/main/kotlin/com/health/api/Modules.kt) ----

export type Module =
  | "ACTIVITY" | "SLEEP" | "NUTRITION" | "BODY" | "MIND" | "CYCLE" | "CONTINENCE" | "MEDICATIONS"
  | "VITALS" | "HABITS" | "SYMPTOMS" | "HORMONES" | "APPOINTMENTS" | "NEURO" | "TRANSITION" | "PHOTOS";

export const SENSITIVE: Module[] = [
  "MIND", "CYCLE", "CONTINENCE", "MEDICATIONS", "SYMPTOMS", "HORMONES", "APPOINTMENTS", "NEURO", "TRANSITION", "PHOTOS",
];

export interface MoodEntry {
  at: number;
  mood: number;
  energy?: number;
  anxiety?: number;
  feelings: string[];
  context: string[];
  note?: string;
  id?: string;
  date?: string;
}

export type JournalKind = "FREE" | "GRATITUDE" | "THOUGHT_RECORD";

export interface ThoughtRecord {
  situation: string;
  thought: string;
  feelings?: string;
  beliefBefore?: number;
  evidenceFor?: string;
  evidenceAgainst?: string;
  balancedThought?: string;
  beliefAfter?: number;
}

export interface JournalEntry {
  at: number;
  kind: JournalKind;
  title?: string;
  text: string;
  prompt?: string;
  gratitude: string[];
  thought?: ThoughtRecord;
  id?: string;
  date?: string;
}

export type Screener = "PHQ9" | "GAD7" | "EPDS";

export interface ScreenerDefinition {
  id: Screener;
  title: string;
  about: string;
  question: string;
  items: string[];
  options: string[];
  bands: { from: number; label: string }[];
  source: string;
  /** Where each question has its own answers (the EPDS). */
  itemOptions?: string[][];
  itemScores?: number[][];
  /** The question about self-harm. */
  flagItem?: number;
}

export interface ScreenerResult {
  screener: Screener;
  at: number;
  answers: number[];
  score: number;
  severity: string;
  flagged: boolean;
  id?: string;
  date?: string;
}

export interface MindfulnessSession {
  at: number;
  minutes: number;
  kind: string;
  moodBefore?: number;
  moodAfter?: number;
  note?: string;
  id?: string;
  date?: string;
}

// ---------------------------------------------------------------- Meditation (Meditation.kt)

/** The kinds of guided meditation. */
export type MeditationKind = "WIND_DOWN" | "BODY_SCAN" | "BREATHING" | "DRIFTING_OFF" | "GRATITUDE";

/** A breathing pacer, shown after a step's words and before its pause: `rounds` breaths of in, rest (0 for none), out. */
export interface BreathPacing {
  inSeconds: number;
  holdSeconds: number;
  outSeconds: number;
  rounds: number;
}

/** A recorded voice: `id` is stable ("warm", "soft"); `label` is shown. */
export interface MeditationVoice {
  id: string;
  label: string;
}

/** A step's recording in one voice: GET /api/meditations/audio/{voice}/{file}. Named by its content, so never changes. */
export interface MeditationClip {
  file: string;
  /** How long it plays. */
  seconds: number;
}

/**
 * One step: its recording (or, without one, `say` read by the device's own text-to-speech) played
 * to its end, with `say` shown; then the pacer, if any; then `pauseSeconds` of silence.
 */
export interface MeditationStep {
  say: string;
  pauseSeconds: number;
  breath?: BreathPacing;
  /** The step's recording in each voice, by voice id; a voice missing here falls back to `say`. */
  audio: Record<string, MeditationClip>;
}

/** A guided meditation (GET /api/meditations). `id` is stable ("wind-down-10"). */
export interface Meditation {
  id: string;
  title: string;
  /** One line: what it's like. */
  about: string;
  /** About how long it takes in the default voice (the first of `voices`), with its pauses and pacer. */
  minutes: number;
  kind: MeditationKind;
  steps: MeditationStep[];
  /** The voices it's recorded in, the default first; the same for every meditation. */
  voices: MeditationVoice[];
}

/** A meditation done (or begun), logged when it ends; sealed on the server. */
export interface MeditationSession {
  /** When it began (epoch ms). */
  startedAt: number;
  /** How long it actually went on (more than 0, up to 600). */
  minutes: number;
  /** Heard to the end; false for one stopped partway. */
  finished: boolean;
  /** One of the server's meditations; none for sitting quietly without one. */
  meditationId?: string;
  /** 1 (still unsettled) to 5 (very settled); optional (field "meditation.feltAfter"). */
  feltAfter?: number;
  /** Set by the server. */
  id?: string;
  date?: string;
  title?: string;
  kind?: MeditationKind;
}

/** The nightly reminder (GET/PUT /api/meditations/settings): off to start; `time` "HH:mm" in the person's time zone. */
export interface MeditationSettings {
  reminder: boolean;
  time: string;
}

/** Nights after meditating in the evening against nights without: only with at least 5 of each. */
export interface MeditationNights {
  nightsAfter: number;
  nightsWithout: number;
  scoreAfter?: number;
  scoreWithout?: number;
  /** Average minutes asleep. */
  asleepAfter?: number;
  asleepWithout?: number;
}

/** GET /api/meditations/summary?days=30. */
export interface MeditationSummary {
  days: number;
  sessions: number;
  finished: number;
  minutes: number;
  /** The last 7 days, today included. */
  weekMinutes: number;
  daysMeditated: number;
  lastMeditationId?: string;
  nights?: MeditationNights;
  /** Said as what happened, never as a cause. */
  insights: Insight[];
}

export interface CrisisResource {
  name: string;
  contact: string;
  region?: string;
  url?: string;
  note?: string;
}

export interface MindDay {
  date: string;
  mood?: number;
  energy?: number;
  anxiety?: number;
  entries: number;
  mindfulMinutes: number;
  journal: number;
}

export interface Count {
  name: string;
  count: number;
}

export interface MindSummary {
  days: MindDay[];
  averageMood?: number;
  feelings: Count[];
  context: Count[];
  patterns: Insight[];
  latest: ScreenerResult[];
  mindfulMinutes: number;
}

export type Flow = "SPOTTING" | "LIGHT" | "MEDIUM" | "HEAVY";
export type OvulationTest = "NEGATIVE" | "POSITIVE" | "PEAK";
export type Mucus = "DRY" | "STICKY" | "CREAMY" | "WATERY" | "EGG_WHITE";
export type CyclePhase = "PERIOD" | "FOLLICULAR" | "FERTILE" | "LUTEAL" | "UNKNOWN";

export interface CycleDay {
  date: string;
  flow?: Flow;
  symptoms: string[];
  pain?: number;
  mucus?: Mucus;
  ovulationTest?: OvulationTest;
  temperature?: number;
  note?: string;
  products?: ProductUse[];
  clots?: Clots;
  color?: string;
  painAreas?: string[];
  symptomSeverity?: Record<string, number>;
  mood?: string[];
  energy?: number;
  libido?: number;
  sex?: SexEntry;
  cervix?: Cervix;
  lh?: number;
  pregnancyTest?: PregnancyTest;
  discharge?: string;
  tags?: string[];
  details?: Record<string, string>;
}

export interface Cycle {
  start: string;
  length?: number;
  periodLength: number;
  ovulation?: string;
}

export interface CyclePrediction {
  nextPeriod: string;
  earliest: string;
  latest: string;
  fertileStart?: string;
  fertileEnd?: string;
  ovulation?: string;
  confidence: "low" | "medium" | "high";
}

export interface CycleOverview {
  days: CycleDay[];
  cycles: Cycle[];
  averageCycle?: number;
  averagePeriod?: number;
  variation?: number;
  prediction?: CyclePrediction;
  cycleDay?: number;
  phase: CyclePhase;
  daysUntilPeriod?: number;
  temperatures: { date: string; value: number }[];
  caveat: string;
}

export type ContinenceKind = "URINATION" | "LEAK" | "BOWEL" | "PAD_CHANGE" | "PELVIC_FLOOR" | "BOWEL_LEAK" | "CATHETER" | "BEDWETTING";
export type LeakSize = "DROPS" | "SMALL" | "MEDIUM" | "LARGE" | "FULL";

export interface ContinenceEntry {
  at: number;
  kind: ContinenceKind;
  volumeMl?: number;
  urgency?: number;
  leak?: LeakSize;
  triggers: string[];
  bristol?: number;
  pain: boolean;
  blood: boolean;
  reps?: number;
  holdSeconds?: number;
  note?: string;
  id?: string;
  date?: string;
  night: boolean;
  contents?: LeakContents;
  activity?: string[];
  awareness?: Awareness;
  reachedToilet?: ReachedToilet;
  warningSeconds?: number;
  location?: string;
  /** The product, and how full it was: for a PAD_CHANGE, what was taken off ([putOnSupplyId] is what went on); for a leak, what was worn. */
  supplyId?: string;
  fullness?: Fullness;
  padWeightG?: number;
  lossG?: number;
  changedClothes?: boolean;
  changedBedding?: boolean;
  leakedThrough?: boolean;
  skin?: number;
  utiSigns?: string[];
  count?: number;
  tags?: string[];
  details?: Record<string, string>;
  /** For PAD_CHANGE: what was put on (one comes off its stock). Only this: a "put on". */
  putOnSupplyId?: string;
  /** For PAD_CHANGE: taken off, with nothing on for now. */
  nothingOn?: boolean;
  /** Set by the server: how long the product taken off was worn. */
  wornMinutes?: number;
}

/** What's on now (GET /api/continence/wearing); every field missing when nothing is known. */
export interface ContinenceWearing {
  supplyId?: string;
  name?: string;
  kind?: SupplyKind;
  /** When it went on (or, with nothing on, when the last one came off). */
  since?: number;
  minutes?: number;
  /** How long this product is usually worn. */
  typicalMinutes?: number;
  /** When a change reminder is due (ContinenceSettings.changeReminderHours). */
  changeDueAt?: number;
  nothingOn?: boolean;
  /** What's on now as a wear: how full it is, and the accidents since it went on. */
  wear?: ContinenceWear;
}

/** One product's time on, from the change that put it on to the one that took it off, with the accidents while it was on. */
export interface ContinenceWear {
  supplyId: string;
  name?: string;
  kind?: SupplyKind;
  /** The change that put it on, when that's in the diary. */
  on?: ContinenceEntry;
  /** The change that took it off: missing while it's on, or when the diary skips its removal. */
  off?: ContinenceEntry;
  start?: number;
  end?: number;
  /** It's what's on now. */
  current?: boolean;
  minutes?: number;
  /** How full it was when it came off, or, until then, as the latest accident left it. */
  fullness?: Fullness;
  leakedThrough?: boolean;
  /** Leaks, bowel accidents and wet nights while it was on, oldest first. */
  accidents?: ContinenceEntry[];
  /** What went on after it, by name. */
  nextName?: string;
}

/** A day of the diary, grouped (GET /api/continence/diary?date=), newest first. */
export interface ContinenceDiary {
  date: string;
  items: ContinenceDiaryItem[];
}

/** A wear (with its changes and accidents) or an entry on its own. */
export interface ContinenceDiaryItem {
  at: number;
  wear?: ContinenceWear;
  entry?: ContinenceEntry;
}

/** How one product goes (GET /api/continence/products?days=90). */
export interface ProductStats {
  supplyId: string;
  name: string;
  changes: number;
  avgWornMinutes?: number;
  typicalFullness?: Fullness;
  leakedThroughPct: number;
  /** 0 to 1. */
  nightShare: number;
  leakedThrough: number;
  kind?: SupplyKind;
}

export interface ContinenceDay {
  date: string;
  voids: number;
  nightVoids: number;
  leaks: number;
  bowel: number;
  pads: number;
  pelvicFloor: number;
  voidedMl?: number;
  fluidMl: number;
  urgentTrips: number;
  bowelLeaks: number;
  wetNights: number;
  /** Products changed (each change's count). */
  products: number;
  leakedThrough: number;
  catheters: number;
  catheterMl?: number;
  /** Grams lost, from weighed pads. */
  lossG?: number;
  /** On Today only: what's being worn now. */
  wearing?: ContinenceWearing;
}

export interface ContinenceSummary {
  days: ContinenceDay[];
  averageVoids?: number;
  averageNightVoids?: number;
  averageLeaks?: number;
  triggers: Count[];
  averageInterval?: number;
  patterns: Insight[];
}

export type MedForm = "PILL" | "CAPSULE" | "LIQUID" | "INJECTION" | "PATCH" | "GEL" | "SPRAY" | "INHALER" | "CREAM" | "DROPS" | "IMPLANT" | "SUPPLEMENT" | "OTHER";
export type ScheduleKind = "DAILY" | "WEEKLY" | "EVERY_N_DAYS" | "AS_NEEDED";

export interface MedSchedule {
  kind: ScheduleKind;
  times: string[];
  everyDays: number;
  weekdays: number[];
  startDate?: string;
}

export interface Medication {
  name: string;
  dose?: string;
  form: MedForm;
  schedule: MedSchedule;
  purpose?: string;
  notes?: string;
  sites: string[];
  reminders: boolean;
  active: boolean;
  stock?: number;
  id?: string;
  hormone?: boolean;
  startedOn?: string;
}

export interface DoseLog {
  medicationId: string;
  at: number;
  status: "TAKEN" | "SKIPPED";
  scheduledFor?: number;
  site?: string;
  note?: string;
  id?: string;
  date?: string;
}

export interface DueDose {
  medicationId: string;
  name: string;
  dose?: string;
  form: MedForm;
  scheduledFor: number;
  log?: DoseLog;
  nextSite?: string;
}

export interface MedsDay {
  date: string;
  due: DueDose[];
  asNeeded: Medication[];
  extra: DoseLog[];
  adherence7d?: number;
  lowStock: Medication[];
}

/** One day of the medication history (GET /api/meds/history), as the server's MedsHistoryDay. */
export interface MedsHistoryDay {
  date: string;
  /** Doses scheduled that day. */
  scheduled: number;
  taken: number;
  skipped: number;
  /** Scheduled on a day that's over, and never marked. */
  missed: number;
  /** Today's, not marked yet (later today included). */
  open: number;
  /** Doses taken that weren't scheduled: as-needed ones, or ones from an earlier schedule. */
  extra: number;
}

/** The medication history, oldest first, [from] to [to] both included. */
export interface MedsHistory {
  from: string;
  to: string;
  days: MedsHistoryDay[];
}

export interface LabResult {
  name: string;
  value: number;
  unit: string;
  at: number;
  low?: number;
  high?: number;
  note?: string;
  id?: string;
  date?: string;
  /** Where it came from when it wasn't entered here: the organization of a connected medical record. */
  source?: string;
  /** Set by the server for one from a medical record, to know it again. */
  ref?: string;
}

export interface CycleToday {
  cycleDay?: number;
  phase: CyclePhase;
  daysUntilPeriod?: number;
  logged?: CycleDay;
}

export interface ModulesToday {
  mind?: MindDay;
  cycle?: CycleToday;
  continence?: ContinenceDay;
  meds?: MedsDay;
  vitals?: VitalsToday;
  habits?: HabitStatus[];
  symptoms?: SymptomsDay;
  hormones?: HormonesToday;
  lifeStage?: LifeStageToday;
  appointments?: Appointment[];
  lowSupplies?: SupplyStatus[];
  neuro?: NeuroToday;
  transition?: TransitionToday;
}

// ---- Blood pressure and glucose, drinks, symptoms, stress, habits, hormones, life stages, appointments
//      (shared/src/main/kotlin/com/health/api/Tracking.kt) ----

export interface BloodPressure {
  at: number;
  systolic: number;
  diastolic: number;
  pulse?: number;
  arm?: string;
  note?: string;
  id?: string;
  date?: string;
  source?: string;
  /** The monitor noticed an irregular pulse during the reading; absent where it can't tell. */
  irregularPulse?: boolean;
}

export type BpCategory = "LOW" | "NORMAL" | "ELEVATED" | "STAGE_1" | "STAGE_2" | "CRISIS";
export type GlucoseContext = "FASTING" | "BEFORE_MEAL" | "AFTER_MEAL" | "BEDTIME" | "OTHER" | "CGM";
export type GlucoseUnit = "MMOL_L" | "MG_DL";

export interface GlucoseReading {
  at: number;
  mmolL: number;
  context: GlucoseContext;
  note?: string;
  id?: string;
  date?: string;
  source?: string;
}

export interface VitalsTargets {
  systolicHigh: number;
  diastolicHigh: number;
  glucoseLow: number;
  glucoseHigh: number;
  glucoseUnit: GlucoseUnit;
}

export interface VitalsSummary {
  days: number;
  bloodPressure: BloodPressure[];
  glucose: GlucoseReading[];
  systolicAverage?: number;
  diastolicAverage?: number;
  category?: BpCategory;
  glucoseAverage?: number;
  fastingAverage?: number;
  timeBelow?: number;
  timeInRange?: number;
  timeAbove?: number;
  gmi?: number;
  targets: VitalsTargets;
  patterns: Insight[];
}

export interface VitalsToday {
  bloodPressure?: BloodPressure;
  category?: BpCategory;
  glucose?: GlucoseReading;
  timeInRange?: number;
  targets: VitalsTargets;
}

export type DrinkKind =
  | "WATER" | "COFFEE" | "ESPRESSO" | "TEA" | "GREEN_TEA" | "ENERGY_DRINK" | "SODA" | "DECAF"
  | "BEER" | "WINE" | "SPIRITS" | "COCKTAIL" | "OTHER";

export interface Drink {
  at: number;
  kind: DrinkKind;
  volumeMl: number;
  caffeineMg: number;
  alcoholG: number;
  name?: string;
  id?: string;
  date?: string;
}

export interface DrinksDay {
  date: string;
  drinks: Drink[];
  caffeineMg: number;
  alcoholG: number;
  standardDrinks: number;
  lastCaffeineAt?: number;
  caffeineAtBedtimeMg?: number;
  fluidMl: number;
}

export interface DrinksSummary {
  days: DrinksDay[];
  averageCaffeineMg?: number;
  averageStandardDrinks?: number;
  patterns: Insight[];
}

export interface SymptomEntry {
  at: number;
  symptom: string;
  severity: number;
  bodyAreas: string[];
  durationMinutes?: number;
  triggers: string[];
  relief: string[];
  reliefHelped?: number;
  note?: string;
  id?: string;
  date?: string;
}

export interface Migraine {
  start: number;
  end?: number;
  severity: number;
  aura: boolean;
  symptoms: string[];
  triggers: string[];
  medications: string[];
  reliefHelped?: number;
  missedPlans: boolean;
  note?: string;
  id?: string;
  date?: string;
}

export interface Correlation {
  factor: string;
  text: string;
  withRate: number;
  withoutRate: number;
  days: number;
}

export interface SymptomsDay {
  date: string;
  entries: SymptomEntry[];
  migraines: Migraine[];
  worst?: number;
}

export interface SymptomsSummary {
  days: SymptomsDay[];
  counts: Count[];
  migraineDays: number;
  triggers: Count[];
  correlations: Correlation[];
  weather: boolean;
  /** Where the air pressure comes from and how much is kept, or that there's none for the place. */
  weatherNote?: string | null;
}

export interface Place {
  name: string;
  latitude: number;
  longitude: number;
}

export type StressState = "STRESSED" | "ENGAGED" | "RELAXED" | "RESTORED";

export interface StressSpan {
  start: number;
  end: number;
  state: StressState;
}

export interface StressDay {
  date: string;
  stressedMinutes: number;
  engagedMinutes: number;
  relaxedMinutes: number;
  restoredMinutes: number;
  summary: string;
  spans: StressSpan[];
}

export type ResilienceLevel = "LIMITED" | "ADEQUATE" | "SOLID" | "STRONG" | "EXCEPTIONAL";

export interface Resilience {
  level: ResilienceLevel;
  contributors: Contributor[];
  trend: "up" | "down" | "steady";
}

export type HabitSource =
  | "MANUAL" | "STEPS_GOAL" | "SLEEP_GOAL" | "WATER_GOAL" | "WORKOUT" | "MOOD_LOGGED" | "JOURNAL" | "MINDFUL"
  | "MEDS_TAKEN" | "PELVIC_FLOOR" | "NO_ALCOHOL" | "CAFFEINE_CUTOFF";

export interface Habit {
  name: string;
  icon: string;
  source: HabitSource;
  timesPerWeek: number;
  perDay: number;
  reminderTime?: string;
  active: boolean;
  id?: string;
}

export interface HabitStatus {
  habit: Habit;
  date: string;
  count: number;
  done: boolean;
  weekDone: number;
  streakWeeks: number;
  streakDays: number;
  /** The last 14 days, oldest first: true done, false missed, null before it began. */
  recent: (boolean | null)[];
}

export interface HabitTick {
  date: string;
  count: number;
}

export interface DoseChange {
  medicationId: string;
  at: number;
  from?: string;
  to: string;
  note?: string;
  id?: string;
}

export interface LabTarget {
  name: string;
  unit: string;
  low?: number;
  high?: number;
  note?: string;
}

export interface HormoneSettings {
  labsEveryWeeks?: number | null;
  targets: LabTarget[];
}

export interface LabSeries {
  name: string;
  unit: string;
  target?: LabTarget;
  results: LabResult[];
}

export interface HormoneMed {
  medication: Medication;
  since?: string;
  changes: DoseChange[];
}

export interface HormoneOverview {
  medications: HormoneMed[];
  labs: LabSeries[];
  settings: HormoneSettings;
  lastLabs?: string;
  nextLabsDue?: string;
}

export interface HormonesToday {
  medications: number;
  nextLabsDue?: string;
  outOfRange: string[];
}

export type LifeStage = "CYCLING" | "TRYING" | "PREGNANT" | "POSTPARTUM" | "PERIMENOPAUSE" | "MENOPAUSE";

export interface LifeStageInfo {
  stage: LifeStage;
  dueDate?: string;
  lastPeriod?: string;
  birthDate?: string;
  since?: string;
}

export interface KickSession {
  start: number;
  end?: number;
  kicks: number;
  id?: string;
}

export interface Contraction {
  start: number;
  end?: number;
  id?: string;
}

export type FeedKind = "LEFT" | "RIGHT" | "BOTH" | "BOTTLE" | "PUMP";

export interface Feed {
  start: number;
  end?: number;
  kind: FeedKind;
  amountMl?: number;
  note?: string;
  id?: string;
}

export interface HotFlash {
  at: number;
  intensity: number;
  night: boolean;
  id?: string;
}

export interface PregnancyStatus {
  week: number;
  day: number;
  trimester: number;
  dueDate: string;
  daysToGo: number;
}

export interface LifeStageOverview {
  info: LifeStageInfo;
  pregnancy?: PregnancyStatus;
  weeksSinceBirth?: number;
  monthsSinceLastPeriod?: number;
  kicks: KickSession[];
  contractions: Contraction[];
  contractionsPattern?: string;
  feeds: Feed[];
  hotFlashes: HotFlash[];
  hotFlashesPerDay?: number;
  tips: Insight[];
}

export interface LifeStageToday {
  stage: LifeStage;
  headline: string;
  pregnancy?: PregnancyStatus;
  feedsToday: number;
  lastFeed?: Feed;
  hotFlashesToday: number;
}

export interface AppointmentQuestion {
  text: string;
  done: boolean;
  suggested: boolean;
}

export interface Appointment {
  at: number;
  title: string;
  durationMinutes?: number;
  with?: string;
  place?: string;
  questions: AppointmentQuestion[];
  notes?: string;
  remindBefore: number[];
  id?: string;
  date?: string;
  /**
   * A video visit's link, https only (lib/videoLink.ts; F.APPOINTMENTS_VIDEO). The person's own: never
   * sent to someone viewing a share, the AI, reports, exports, digests or notifications. Left out: none.
   */
  videoLink?: string;
}

export interface SuggestedQuestion {
  text: string;
  why: string;
  module?: Module;
}

// ---- Sharing, reminders, digest, webhooks, push, reports, watch (shared/…/Platform.kt) ----

export interface Share {
  id: string;
  ownerId: string;
  ownerName: string;
  viewerId: string;
  viewerName: string;
  modules: Module[];
  createdAt: number;
  lastViewedAt?: number;
  /** The owner's data is locked with their own key. */
  ownerKey?: boolean;
  /** The viewer has their own key on (needed to see an owner's sealed data when ownerKey). */
  viewerKey?: boolean;
  /** Whether the viewer sees the owner's sealed parts (always, unless ownerKey without a key sealed to the viewer's). */
  sealedShared?: boolean;
  /** A plain note for both when sealedShared is false. */
  keyNote?: string;
}

export interface Shares {
  given: Share[];
  received: Share[];
}

export interface ReminderPrefs {
  remindAgainMinutes: number;
  remindAgainTimes: number;
  missedAfterMinutes: number;
  refillDays: number;
  refillTime: string;
  showNames: boolean;
  quietFrom?: string | null;
  quietTo?: string | null;
  habits: boolean;
  appointments: boolean;
}

export interface DigestPrefs {
  enabled: boolean;
  day: number;
  hour: number;
  email?: string | null;
  emailEnabled: boolean;
  emailModules: Module[];
}

export interface DigestSection {
  title: string;
  module?: Module;
  tone: "good" | "info" | "warn";
  lines: string[];
}

export interface Digest {
  weekStart: string;
  weekEnd: string;
  generatedAt: number;
  headline: string;
  sections: DigestSection[];
}

export type WebhookEvent =
  | "MORNING" | "READINESS_LOW" | "DOSE_DUE" | "DOSE_MISSED" | "DOSE_TAKEN" | "REFILL" | "BP_HIGH" | "GLUCOSE_LOW"
  | "GLUCOSE_HIGH" | "MIGRAINE" | "HABIT_DUE" | "APPOINTMENT_SOON" | "DEVICE_BATTERY_LOW" | "DEVICE_QUIET" | "DIGEST" | "TEST"
  | "BLADDER_TRAINING" | "CONTINENCE_CHANGE" | "SUPPLIES_LOW" | "CYCLE_REMINDER" | "VOICE_PRACTICE" | "HEALTH_ALERT"
  /** The nightly meditation reminder ("meditation.reminder"): only ever "time to wind down". */
  | "WIND_DOWN"
  /** Feeling ill: time for another COVID home test, 48 hours after a negative one ("illness.retest"). */
  | "ILLNESS_RETEST";

export interface Webhook {
  name: string;
  url: string;
  events: WebhookEvent[];
  enabled: boolean;
  includeDetails: boolean;
  id?: string;
  createdAt?: number;
  lastDelivery?: WebhookDelivery;
  secret?: string;
}

export interface WebhookDelivery {
  at: number;
  event: WebhookEvent;
  ok: boolean;
  status?: number;
  error?: string;
  webhookId?: string;
}

export interface IntegrationKey {
  id: string;
  name: string;
  token: string;
  url: string;
}

export interface PushKey {
  publicKey: string;
}

export interface PushSubscriptionInfo {
  id: string;
  name: string;
  createdAt: number;
  lastOkAt?: number;
}

export interface ReminderAction {
  action: "taken" | "skip" | "snooze" | "open";
  title: string;
}

export interface PushMessage {
  title: string;
  body: string;
  tag: string;
  url: string;
  actions: ReminderAction[];
  medicationId?: string;
  scheduledFor?: number;
  /** When it's for (in /api/reminders/upcoming). */
  at?: number;
  /** Whose it is: a browser acts on it only while that account is signed in. */
  userId?: string;
}

export type ReportSectionKey =
  | "OVERVIEW" | "SLEEP" | "ACTIVITY" | "STRESS" | "BODY" | "NUTRITION" | "VITALS" | "MEDICATIONS" | "HORMONES"
  | "MIND" | "CYCLE" | "CONTINENCE" | "SYMPTOMS" | "HABITS" | "APPOINTMENTS" | "NEURO" | "TRANSITION";

export interface WatchToday {
  date: string;
  readiness?: number;
  sleep?: number;
  activity?: number;
  steps: number;
  stepGoal: number;
  waterMl: number;
  waterGoal: number;
  modules: Module[];
  doses: { medicationId: string; scheduledFor: number; name: string; time: string; taken: boolean }[];
  habits: { id: string; name: string; done: boolean }[];
  stress?: StressState;
  /** Whether water is tracked (`nutrition.water`); off, waterMl and waterGoal are 0 and the watch offers no water. */
  water: boolean;
}

// ---------------------------------------------------------------- Conditions and goals (Conditions.kt)

export type ConditionKind = "CONDITION" | "GOAL" | "LIFE";
export const CONDITION_KINDS: { id: ConditionKind; label: string }[] = [
  { id: "CONDITION", label: "Conditions" }, { id: "GOAL", label: "Goals" }, { id: "LIFE", label: "Life" },
];

export interface ConditionDefinition {
  id: string;
  name: string;
  kind: ConditionKind;
  group: string;
  about: string;
  modules: Module[];
  fields: string[];
  symptoms: string[];
  triggers: string[];
  aliases: string[];
}

export type ConditionStatus = "DIAGNOSED" | "SELF_IDENTIFIED" | "SUSPECTED" | "MANAGING" | "PAST";
export const CONDITION_STATUSES: { id: ConditionStatus; label: string }[] = [
  { id: "DIAGNOSED", label: "Diagnosed" }, { id: "SELF_IDENTIFIED", label: "Self-identified" }, { id: "SUSPECTED", label: "Wondering" },
  { id: "MANAGING", label: "Managing" }, { id: "PAST", label: "In the past" },
];

export interface MyCondition {
  id: string;
  name: string;
  kind: ConditionKind;
  status?: ConditionStatus;
  since?: string;
  notes?: string;
  modules: Module[];
  fields: string[];
}

export interface MyConditions {
  conditions: MyCondition[];
}

export interface FieldLayout {
  effective: string[];
  show: string[];
  hide: string[];
  because: Record<string, string>;
  /** False for people in eating disorder recovery: no amounts of food anywhere (still logged quietly). Older servers leave it out. */
  foodNumbers?: boolean;
}

export interface FieldChoices {
  show: string[];
  hide: string[];
}

export type CustomFieldType = "TEXT" | "NUMBER" | "SCALE" | "CHOICE" | "MULTI" | "YES_NO";

export interface CustomField {
  key: string;
  label: string;
  type: CustomFieldType;
  options: string[];
  min: number;
  max: number;
  unit?: string;
}

// ---------------------------------------------------------------- Bladder and bowel, in detail

export type Fullness = "DRY" | "DAMP" | "WET" | "FULL" | "SOAKED" | "LEAKED";
export const FULLNESS: { id: Fullness; label: string; level: number }[] = [
  { id: "DRY", label: "Dry", level: 0 }, { id: "DAMP", label: "Damp", level: 1 }, { id: "WET", label: "Wet", level: 2 },
  { id: "FULL", label: "Full", level: 3 }, { id: "SOAKED", label: "Soaked", level: 4 }, { id: "LEAKED", label: "Leaked through", level: 5 },
];
export type Awareness = "FELT_IT" | "FELT_DURING" | "NOTICED_AFTER" | "DIDNT_NOTICE";
export const AWARENESS: { id: Awareness; label: string }[] = [
  { id: "FELT_IT", label: "Felt it coming" }, { id: "FELT_DURING", label: "Felt it happening" },
  { id: "NOTICED_AFTER", label: "Noticed afterwards" }, { id: "DIDNT_NOTICE", label: "Didn't notice" },
];
export type ReachedToilet = "YES" | "PARTLY" | "NO" | "NOT_TRYING";
export const REACHED_TOILET: { id: ReachedToilet; label: string }[] = [
  { id: "YES", label: "Made it" }, { id: "PARTLY", label: "Partly" }, { id: "NO", label: "Didn't make it" }, { id: "NOT_TRYING", label: "Wasn't trying" },
];
export type LeakContents = "URINE" | "STOOL" | "WIND" | "BOTH";
export const LEAK_CONTENTS: { id: LeakContents; label: string }[] = [
  { id: "URINE", label: "Urine" }, { id: "STOOL", label: "Stool" }, { id: "WIND", label: "Wind" }, { id: "BOTH", label: "Urine and stool" },
];

export interface BladderTraining {
  enabled: boolean;
  intervalMinutes: number;
  from: string;
  to: string;
  stepMinutes: number;
  stepEveryDays: number;
  goalMinutes: number;
  startedOn?: string;
}

export interface ContinenceSettings {
  quickButtons: ContinenceKind[];
  triggers: string[];
  activities: string[];
  locations: string[];
  customFields: CustomField[];
  defaultSupplyId?: string;
  nightFrom?: string;
  nightTo?: string;
  bladderTraining: BladderTraining;
  /** A discreet "Time for a check" this many hours after a product goes on. */
  changeReminderHours?: number;
  /** Let it come in the night hours too; otherwise it waits for the morning. */
  changeReminderAtNight?: boolean;
}

export interface ContinenceCheckIn {
  date: string;
  bother: number;
  compared?: number;
  impact: string[];
  note?: string;
  id?: string;
}

export type Verdict = "IMPROVING" | "STEADY" | "WORSENING" | "NOT_ENOUGH";
export const VERDICT_LABEL: Record<Verdict, string> = {
  IMPROVING: "Getting better", STEADY: "About the same", WORSENING: "Getting worse", NOT_ENOUGH: "Not enough to tell yet",
};

export interface ProgressMetric {
  key: string;
  label: string;
  before?: number;
  after?: number;
  unit: string;
  lowerIsBetter: boolean;
  verdict: Verdict;
}

export interface ProgressWeek {
  weekStart: string;
  days: number;
  voidsPerDay?: number;
  nightVoidsPerDay?: number;
  leaksPerDay?: number;
  bowelLeaksPerDay?: number;
  urgency?: number;
  productsPerDay?: number;
  fullness?: number;
  lossGPerDay?: number;
  bother?: number;
  pelvicFloorSets: number;
}

export interface ContinenceProgress {
  verdict: Verdict;
  headline: string;
  recentWeeks: number;
  metrics: ProgressMetric[];
  weeks: ProgressWeek[];
  notes: string[];
}

// ---------------------------------------------------------------- Supplies

export type SupplyCategory = "CONTINENCE" | "PERIOD" | "OTHER";
export type SupplyKind =
  | "LINER" | "PAD" | "BOOSTER" | "PULL_UP" | "BRIEF" | "BED_PAD" | "REUSABLE_UNDERWEAR" | "CATHETER" | "WIPES" | "BARRIER_CREAM"
  | "PERIOD_PAD" | "TAMPON" | "CUP" | "DISC" | "PERIOD_UNDERWEAR" | "OTHER";
export const SUPPLY_KINDS: { id: SupplyKind; label: string; category: SupplyCategory }[] = [
  { id: "LINER", label: "Liner", category: "CONTINENCE" },
  { id: "PAD", label: "Pad", category: "CONTINENCE" },
  { id: "BOOSTER", label: "Booster pad", category: "CONTINENCE" },
  { id: "PULL_UP", label: "Pull-up / protective underwear", category: "CONTINENCE" },
  { id: "BRIEF", label: "Brief / diaper (with tabs)", category: "CONTINENCE" },
  { id: "BED_PAD", label: "Bed pad", category: "CONTINENCE" },
  { id: "REUSABLE_UNDERWEAR", label: "Reusable underwear", category: "CONTINENCE" },
  { id: "CATHETER", label: "Catheter", category: "CONTINENCE" },
  { id: "WIPES", label: "Wipes", category: "OTHER" },
  { id: "BARRIER_CREAM", label: "Barrier cream", category: "OTHER" },
  { id: "PERIOD_PAD", label: "Period pad", category: "PERIOD" },
  { id: "TAMPON", label: "Tampon", category: "PERIOD" },
  { id: "CUP", label: "Cup", category: "PERIOD" },
  { id: "DISC", label: "Disc", category: "PERIOD" },
  { id: "PERIOD_UNDERWEAR", label: "Period underwear", category: "PERIOD" },
  { id: "OTHER", label: "Other", category: "OTHER" },
];
export const supplyKindLabel = (k: SupplyKind) => SUPPLY_KINDS.find((x) => x.id === k)?.label ?? "Other";

export interface Supply {
  name: string;
  kind: SupplyKind;
  brand?: string;
  size?: string;
  absorbency?: string;
  dryWeightG?: number;
  onHand: number;
  perPack?: number;
  lowAt?: number;
  reusable: boolean;
  notes?: string;
  active: boolean;
  id?: string;
}

export type SupplyReason = "USED" | "RESTOCKED" | "COUNTED" | "GAVE_AWAY";

export interface SupplyAdjustment {
  at: number;
  delta: number;
  reason: SupplyReason;
  note?: string;
  id?: string;
  supplyId?: string;
}

export interface SupplyStatus {
  supply: Supply;
  perDay?: number;
  daysLeft?: number;
  low: boolean;
  lastRestocked?: string;
}

// ---------------------------------------------------------------- Cycle, in detail

export interface ProductUse {
  kind: SupplyKind;
  count: number;
  fullness?: Fullness;
  supplyId?: string;
}
export type Clots = "NONE" | "SMALL" | "LARGE";
export const CLOTS: { id: Clots; label: string }[] = [{ id: "NONE", label: "None" }, { id: "SMALL", label: "Small" }, { id: "LARGE", label: "Larger than a coin" }];
export interface SexEntry {
  had: boolean;
  protected?: boolean;
  note?: string;
}
export interface Cervix {
  position?: string;
  firmness?: string;
  opening?: string;
}
export type PregnancyTest = "NEGATIVE" | "FAINT" | "POSITIVE";
export const PREGNANCY_TESTS: { id: PregnancyTest; label: string }[] = [
  { id: "NEGATIVE", label: "Negative" }, { id: "FAINT", label: "Faint line" }, { id: "POSITIVE", label: "Positive" },
];

export interface CycleSettings {
  symptoms: string[];
  hiddenSymptoms: string[];
  moods: string[];
  painAreas: string[];
  customFields: CustomField[];
  cycleLength?: number;
  periodLength?: number;
  lutealLength?: number;
  remindBeforePeriod?: number;
  remindLateAfter?: number;
  dailyReminder?: string;
  neutralWording: boolean;
}

// ---------------------------------------------------------------- Autism and ADHD (Neuro.kt)

export type Wording = "IDENTITY_FIRST" | "PERSON_FIRST";
export type Sense = "SOUND" | "LIGHT" | "TOUCH" | "SMELL" | "TASTE" | "TEMPERATURE" | "MOVEMENT" | "BODY_SIGNALS" | "CROWDS";
export const SENSES: { id: Sense; label: string }[] = [
  { id: "SOUND", label: "Sound" }, { id: "LIGHT", label: "Light" }, { id: "TOUCH", label: "Touch and textures" }, { id: "SMELL", label: "Smell" },
  { id: "TASTE", label: "Taste" }, { id: "TEMPERATURE", label: "Temperature" }, { id: "MOVEMENT", label: "Movement and balance" },
  { id: "BODY_SIGNALS", label: "Body signals (hunger, thirst, needing the toilet)" }, { id: "CROWDS", label: "Crowds and busy places" },
];
export const senseLabel = (s: Sense) => SENSES.find((x) => x.id === s)?.label ?? s;

export interface SensePreference {
  sense: Sense;
  response: number;
  notes?: string;
  helps: string[];
}

export interface NeuroProfile {
  identities: string[];
  wording: Wording;
  senses: SensePreference[];
  communication: string[];
  whatHelps: string[];
  accommodations: string[];
  warningSigns: string[];
  interests: string[];
  stims: string[];
  aboutMe?: string;
}

export type OverloadKind = "OVERWHELM" | "SENSORY_OVERLOAD" | "MELTDOWN" | "SHUTDOWN" | "PANIC";
export const OVERLOAD_KINDS: { id: OverloadKind; label: string }[] = [
  { id: "OVERWHELM", label: "Overwhelm" }, { id: "SENSORY_OVERLOAD", label: "Sensory overload" }, { id: "MELTDOWN", label: "Meltdown" },
  { id: "SHUTDOWN", label: "Shutdown" }, { id: "PANIC", label: "Panic" },
];

export interface OverloadEvent {
  start: number;
  end?: number;
  kind: OverloadKind;
  intensity: number;
  senses: Sense[];
  triggers: string[];
  warningSigns: string[];
  whereAt?: string;
  whatHelped: string[];
  recoveryMinutes?: number;
  note?: string;
  id?: string;
  date?: string;
}

export interface EnergySpend {
  what: string;
  amount: number;
  at?: number;
}

export interface EnergyDay {
  date: string;
  startWith?: number;
  spends: EnergySpend[];
  socialBattery?: number;
  note?: string;
}

export interface NeuroCheckIn {
  at: number;
  masking?: number;
  socialLoad?: number;
  sensoryLoad?: number;
  starting?: number;
  focus?: number;
  organising?: number;
  remembering?: number;
  switching?: number;
  restlessness?: number;
  emotions?: number;
  burnout?: number;
  medEffect?: number;
  woreOffAt?: string;
  note?: string;
  id?: string;
  date?: string;
}

export type FocusKind = "FOCUS" | "BODY_DOUBLING" | "INTEREST" | "HYPERFOCUS";
export const FOCUS_KINDS: { id: FocusKind; label: string }[] = [
  { id: "FOCUS", label: "Focus timer" }, { id: "BODY_DOUBLING", label: "Body doubling" },
  { id: "INTEREST", label: "Special interest time" }, { id: "HYPERFOCUS", label: "Hyperfocus" },
];

export interface FocusSession {
  start: number;
  end?: number;
  kind: FocusKind;
  task?: string;
  estimateMinutes?: number;
  breaks: number;
  rating?: number;
  note?: string;
  id?: string;
}

export interface RoutineStep {
  text: string;
  minutes?: number;
}

export interface Routine {
  name: string;
  steps: RoutineStep[];
  reminder?: string;
  days: number[];
  icon: string;
  active: boolean;
  id?: string;
}

export interface RoutineRun {
  routineId: string;
  date: string;
  done: number[];
  at?: number;
  id?: string;
}

export interface CommunicationCard {
  text: string;
  detail?: string;
  color?: string;
  id?: string;
}

export interface NeuroSummary {
  days: number;
  overloads: number;
  byKind: Count[];
  triggers: Count[];
  whatHelped: Count[];
  averageMasking?: number;
  averageEnergyUsed?: number;
  focusMinutes: number;
  estimateRatio?: number;
  patterns: Insight[];
  burnoutRisk?: string;
}

export interface NeuroToday {
  overloadsToday: number;
  /** Mind's own energy budget only (Mind on, Autism & ADHD off): Autism & ADHD's budget is gone. */
  energyLeft?: number;
  socialBattery?: number;
  routinesDue: string[];
  focusMinutes: number;
  /** Today's latest energy and focus check-in. */
  lastCheck?: EnergyCheck;
  /** When focus is usually best, once there's enough to say: "9 AM – noon". */
  bestFocus?: string;
}

/*
 * Energy and focus (GET /api/neuro/energy-focus): quick check-ins through the day (ecological
 * momentary assessment), and the person's own patterns from them. Patterns are associations in
 * their own data, never causes, and only shown with enough of it.
 */

/** What else was going on at a check-in. */
export type CheckTag = "STRESSED" | "UNWELL" | "OVERSTIMULATED" | "HYPERFOCUS";
export const CHECK_TAGS: { id: CheckTag; label: string }[] = [
  { id: "STRESSED", label: "Stressed" }, { id: "UNWELL", label: "Unwell" }, { id: "OVERSTIMULATED", label: "Overstimulated" },
  { id: "HYPERFOCUS", label: "In a hyperfocus" },
];

/** A check-in: energy 1 (running on empty) … 5 (plenty), focus 1 (all over the place) … 5 (locked in), each where given. */
export interface EnergyCheck {
  at: number;
  energy?: number;
  focus?: number;
  tags: CheckTag[];
  note?: string;
  id?: string;
}

export interface EnergyFocusSettings {
  /** The ADHD medication, for focus since a dose; unset: worked out from the medications' names (unless noMedication). */
  medicationId?: string;
  /** "None of these": no medication counts as the ADHD one, whatever the names say. */
  noMedication?: boolean;
  /** Gentle reminders to check in, at these local times ("10:00"); none by default. */
  reminders: string[];
}

/** A stretch of hours (of the day, or since a dose) with its average energy and focus, from [count] check-ins. */
export interface TimeBlock {
  from: number;
  to: number;
  energy?: number;
  focus?: number;
  count: number;
}

export type FactorKind = "SLEEP" | "MEDICATION" | "MOVEMENT" | "MEAL" | "STRESS";

/** One thing that goes with better or worse energy or focus in the person's own check-ins. */
export interface EnergyFactor {
  kind: FactorKind;
  title: string;
  sentence: string;
  /** "energy" or "focus": which one moved. */
  measure: string;
  with: number;
  without: number;
  withCount: number;
  withoutCount: number;
}

export interface EnergyFocus {
  settings: EnergyFocusSettings;
  /** The ADHD medication's name, as found or chosen. */
  medication?: string;
  today: EnergyCheck[];
  /** When today's doses of the ADHD medication were taken. */
  dosesToday: number[];
  checks: number;
  days: number;
  /** Enough check-ins to show patterns. */
  enough: boolean;
  /** "6 more check-ins over 2 more days and your patterns start to show." */
  needed?: string;
  /** Three-hour blocks of the day. */
  byHour: TimeBlock[];
  /** Hours since the day's first dose of the ADHD medication. */
  sinceDose: TimeBlock[];
  bestFocus?: TimeBlock;
  factors: EnergyFactor[];
  /** The patterns in plain sentences, most useful first (the factors' sentences among them). */
  summary: string[];
  /** How it works and what it can't tell, with the research behind it. */
  about: string;
  sources: string[];
}

// ---------------------------------------------------------------- Transition (Transition.kt)

export type MilestoneArea = "SOCIAL" | "LEGAL" | "MEDICAL" | "VOICE" | "OTHER";
export const MILESTONE_AREAS: { id: MilestoneArea; label: string }[] = [
  { id: "SOCIAL", label: "Social" }, { id: "LEGAL", label: "Legal and documents" }, { id: "MEDICAL", label: "Medical" },
  { id: "VOICE", label: "Voice" }, { id: "OTHER", label: "Other" },
];
export type MilestoneStatus = "IDEA" | "PLANNED" | "IN_PROGRESS" | "DONE";
export const MILESTONE_STATUSES: { id: MilestoneStatus; label: string }[] = [
  { id: "IDEA", label: "Thinking about it" }, { id: "PLANNED", label: "Planned" }, { id: "IN_PROGRESS", label: "In progress" }, { id: "DONE", label: "Done" },
];

export interface ChecklistItem {
  text: string;
  done: boolean;
}

export interface Milestone {
  title: string;
  area: MilestoneArea;
  status: MilestoneStatus;
  date?: string;
  notes?: string;
  checklist: ChecklistItem[];
  id?: string;
}

export interface MilestoneTemplate {
  title: string;
  area: MilestoneArea;
  checklist: string[];
  about?: string;
}

export interface BodyChange {
  date: string;
  area: string;
  note: string;
  feeling?: number;
  id?: string;
}

export interface VoiceSession {
  at: number;
  minutes: number;
  exercises: string[];
  pitchAvgHz?: number;
  pitchMinHz?: number;
  pitchMaxHz?: number;
  feeling?: number;
  note?: string;
  id?: string;
  /** From the voice trainer: the lesson, each exercise's result, and the session's averages. */
  lessonId?: string;
  results: ExerciseResult[];
  resonance?: number;
  weight?: number;
  /** The person felt strain or discomfort: the trainer suggests rest, and the next session starts gently. */
  strain: boolean;
}

// ---------------------------------------------------------------- The voice trainer (Voice.kt)

export type VoiceGoal = "LIGHTER" | "DEEPER" | "EXPLORING";
export const VOICE_GOALS: { id: VoiceGoal; label: string; about: string }[] = [
  { id: "LIGHTER", label: "Lighter and brighter", about: "A higher, brighter, lighter-sounding voice" },
  { id: "DEEPER", label: "Deeper and fuller", about: "A lower, darker, fuller-sounding voice" },
  { id: "EXPLORING", label: "Exploring", about: "Somewhere in between, or finding out what feels like you" },
];

export type VoiceSkill = "HEALTH" | "WARM_UP" | "PITCH" | "RESONANCE" | "WEIGHT" | "INTONATION" | "SPEECH";
export const VOICE_SKILLS: { id: VoiceSkill; label: string }[] = [
  { id: "HEALTH", label: "Looking after your voice" }, { id: "WARM_UP", label: "Breath and warm-up" }, { id: "PITCH", label: "Pitch" },
  { id: "RESONANCE", label: "Resonance" }, { id: "WEIGHT", label: "Vocal weight" }, { id: "INTONATION", label: "Intonation" },
  { id: "SPEECH", label: "Into everyday speech" },
];

/** What an exercise asks for, which decides how the trainer runs and scores it. */
export type ExerciseKind = "GUIDED" | "HOLD" | "GLIDE" | "MATCH" | "RESONANCE" | "SAY" | "READ" | "SPEAK";

/** What the trainer shows while the person practises. */
export type VoiceMeter = "PITCH" | "RESONANCE" | "WEIGHT" | "INTONATION" | "LOUDNESS";

export interface VoiceExercise {
  id: string;
  title: string;
  skill: VoiceSkill;
  kind: ExerciseKind;
  /** What to do, step by step. */
  steps: string[];
  seconds: number;
  meters: VoiceMeter[];
  /** Words, phrases, passages or prompts, for SAY, READ and SPEAK. */
  texts: string[];
  /** For MATCH: the notes to play, in semitones from the middle of the person's target range. */
  notes: number[];
  /** The goals it suits (empty: all). */
  goals: VoiceGoal[];
  tip?: string;
}

export interface VoiceLesson {
  id: string;
  /** Lessons come in units, in order; a unit unlocks when the one before has been done once. */
  unit: number;
  title: string;
  about: string;
  skill: VoiceSkill;
  exerciseIds: string[];
  minutes: number;
  /** The goals it suits (empty: all). Its exercises can differ by goal too. */
  goals: VoiceGoal[];
}

/** A unit's name and what it's about, for headings. */
export interface VoiceUnit {
  unit: number;
  title: string;
  about: string;
}

/** The whole programme (GET /api/transition/voice/program). */
export interface VoiceProgram {
  lessons: VoiceLesson[];
  exercises: VoiceExercise[];
  health: string[];
  /** The daily routine, in plain lines. */
  daily: string[];
  units: VoiceUnit[];
}

/** The person's plan (GET/PUT /api/transition/voice/plan). Target range in Hz. */
export interface VoicePlan {
  goal: VoiceGoal;
  targetLowHz?: number;
  targetHighHz?: number;
  /** Resonance to aim for, 0 darker … 100 brighter. */
  targetResonance?: number;
  baselinePitchHz?: number;
  baselineResonance?: number;
  baselineAt?: number;
  dailyMinutes: number;
  /** "HH:mm": a gentle reminder to practise. */
  reminder?: string;
  /** ISO days of the week to rest (1 Monday … 7 Sunday). */
  restDays: number[];
}

/** How one exercise went: only what it measured. */
export interface ExerciseResult {
  exerciseId: string;
  seconds: number;
  pitchAvgHz?: number;
  pitchMinHz?: number;
  pitchMaxHz?: number;
  /** Share of voiced time inside the target range, 0–100. */
  inRange?: number;
  resonance?: number;
  weight?: number;
  intonation?: number;
  /** For MATCH: notes matched within a semitone, of how many. */
  matched?: number;
  of?: number;
  /** How it felt, 1–5. */
  feeling?: number;
}

export interface VoiceWeek {
  weekStart: string;
  minutes: number;
  sessions: number;
  pitchAvgHz?: number;
  inRange?: number;
  resonance?: number;
}

/** GET /api/transition/voice/progress. */
export interface VoiceProgress {
  plan: VoicePlan;
  lessonsDone: string[];
  nextLessonId?: string;
  streakDays: number;
  minutesThisWeek: number;
  weeks: VoiceWeek[];
  highlights: string[];
  /** After a session with strain: a gentle note to rest. */
  restNote?: string;
}

export type HairRemovalMethod = "LASER" | "ELECTROLYSIS" | "IPL" | "WAXING" | "OTHER";
export const HAIR_METHODS: { id: HairRemovalMethod; label: string }[] = [
  { id: "LASER", label: "Laser" }, { id: "ELECTROLYSIS", label: "Electrolysis" }, { id: "IPL", label: "IPL" },
  { id: "WAXING", label: "Waxing" }, { id: "OTHER", label: "Other" },
];

export interface HairRemovalSession {
  at: number;
  method: HairRemovalMethod;
  area: string;
  minutes?: number;
  pulses?: number;
  provider?: string;
  pain?: number;
  cost?: number;
  note?: string;
  id?: string;
}

export type MomentKind = "EUPHORIA" | "DYSPHORIA";

export interface GenderMoment {
  at: number;
  kind: MomentKind;
  intensity: number;
  context: string[];
  note?: string;
  id?: string;
}

export interface TransitionProfile {
  pronouns?: string;
  startedOn?: string;
  goals: string[];
  voiceTargetHz?: number;
}

export interface TransitionOverview {
  profile: TransitionProfile;
  sinceStart?: string;
  onHormones?: string;
  milestones: Milestone[];
  recentChanges: BodyChange[];
  voice: VoiceSession[];
  hairByArea: Count[];
  euphoria: number;
  dysphoria: number;
  highlights: string[];
  /** Body measurements (cm) over the last two years, oldest first, when Fields.TRANSITION_MEASUREMENTS is on. */
  measurements: MeasurementSet[];
}

/** One time's body measurements, in cm, by metric. */
export interface MeasurementSet {
  at: number;
  values: Partial<Record<Metric, number>>;
}

export interface TransitionToday {
  headline?: string;
  milestonesDue: string[];
  euphoriaThisWeek: number;
}

// ---------------------------------------------------------------- Progress photos

export type Pose = "FRONT" | "SIDE" | "BACK" | "FACE" | "FACE_SIDE" | "OTHER";
export const POSES: { id: Pose; label: string }[] = [
  { id: "FRONT", label: "Front" }, { id: "SIDE", label: "Side" }, { id: "BACK", label: "Back" }, { id: "FACE", label: "Face" },
  { id: "FACE_SIDE", label: "Face, side" }, { id: "OTHER", label: "Other" },
];

export interface Photo {
  album: string;
  pose: Pose;
  at: number;
  note?: string;
  tags: string[];
  id?: string;
  date?: string;
  width?: number;
  height?: number;
  weightKg?: number;
  onHormones?: string;
}

export interface PhotoAlbum {
  name: string;
  count: number;
  latest?: string;
  coverId?: string;
}

/** Body measurements, in cm, saved as Metric samples like weight. */
export const BODY_MEASUREMENTS: { id: Metric; label: string }[] = [
  { id: "WAIST", label: "Waist" }, { id: "HIPS", label: "Hips" }, { id: "CHEST", label: "Chest" }, { id: "BUST", label: "Bust" },
  { id: "UNDERBUST", label: "Underbust" }, { id: "SHOULDERS", label: "Shoulders" }, { id: "NECK", label: "Neck" },
  { id: "UPPER_ARM", label: "Upper arm" }, { id: "THIGH", label: "Thigh" }, { id: "CALF", label: "Calf" },
];

// ---------------------------------------------------------------- The AI assistant (Ai.kt)

/** Where the assistant's model runs. */
export type AiProviderKind = "SELF_HOSTED" | "ANTHROPIC" | "OPENAI";

/** One OpenAI-style endpoint: OpenAI's own (its address is fixed) or a self-hosted one. */
export interface AiEndpoint {
  baseUrl: string;
  model: string;
  hasKey: boolean;
  /** Whether the model can look at photos. */
  vision: boolean;
}

export interface AiSettings {
  enabled: boolean;
  provider: AiProviderKind;
  /** An Anthropic model id (with provider ANTHROPIC). */
  model: string;
  effort: string;
  dailyLimit: number;
  allowLogging: boolean;
  acknowledgedAt?: number;
  /** Which cloud provider that acknowledgement was for. */
  acknowledgedFor?: AiProviderKind;
  hasKey: boolean;
  openAi: AiEndpoint;
  selfHosted: AiEndpoint;
  /** Whether people may use a self-hosted model of their own. */
  allowOwnModels: boolean;
  /** Whether people may turn on "What your assistant noticed". */
  allowInsights: boolean;
}

/** PUT /api/admin/ai/key. */
export interface AiKey {
  apiKey: string;
  provider: AiProviderKind;
}

export interface AiConsent {
  modules: Module[];
  allowLogging: boolean;
  acknowledged: boolean;
  sensitiveAcknowledged: boolean;
  since?: number;
}

export interface AiStatus {
  available: boolean;
  /** Who runs the model, in words: "Anthropic", "OpenAI", "This server's own model", "Your own model". */
  provider: string;
  model?: string;
  providerKind: AiProviderKind;
  /** Whether what it looks at goes to a company's cloud. */
  cloud: boolean;
  /** A self-hosted model's host. */
  host?: string;
  ownModel: boolean;
  ownModelsAllowed: boolean;
  insightsAllowed: boolean;
  /** Whether the model can look at photos. */
  vision: boolean;
  consent?: AiConsent;
  usedToday: number;
  dailyLimit: number;
  /** Whether the admin lets people allow it to log entries for them. */
  loggingAllowed: boolean;
  dataNotice: string;
  /** The company's terms and privacy policy (none for a self-hosted model). */
  termsUrl?: string;
  privacyUrl?: string;
  /** Paused by the person in Settings › Where your data goes: nothing is sent while it is. */
  paused?: boolean;
}

// ---------------------------------------------------------------- The assistant's insights and models (AiInsights.kt)

export interface AiOwnModel {
  baseUrl: string;
  model: string;
  hasKey: boolean;
  vision: boolean;
  use: boolean;
}

/** Saving one's own model: apiKey undefined keeps the one saved, "" removes it. */
export interface AiOwnModelInput {
  baseUrl: string;
  model: string;
  apiKey?: string;
  vision: boolean;
  use: boolean;
}

export interface AiInsightSettings {
  enabled: boolean;
  dataChecks: boolean;
  notify: boolean;
}

export type AiInsightKind = "TREND" | "PATTERN" | "NUDGE" | "CELEBRATION" | "DATA";
export type AiInsightFeedback = "HELPFUL" | "NOT_HELPFUL" | "FIXED";
export type AiFixKind = "DELETE_MEASUREMENT" | "DELETE_SLEEP" | "DELETE_WORKOUT" | "OPEN";

/** A data check's fix: always asked first, through the endpoint that already does it. */
export interface AiFix {
  kind: AiFixKind;
  label: string;
  confirm?: string;
  ref?: string;
  page?: AppPage;
}

export interface AiInsight {
  id: string;
  kind: AiInsightKind;
  title: string;
  body: string;
  module?: Module;
  page?: AppPage;
  /** Which model wrote it; none for the app's own data checks. */
  model?: string;
  createdAt: number;
  updatedAt: number;
  feedback?: AiInsightFeedback;
  dismissedAt?: number;
  fix?: AiFix;
}

export interface AiInsights {
  insights: AiInsight[];
  settings: AiInsightSettings;
  lastRunAt?: number;
  /** Why insights aren't coming now, where they aren't. */
  waiting?: string;
  model?: string;
  cloud: boolean;
}

export interface AiInsightAction {
  feedback?: AiInsightFeedback;
  dismiss?: boolean;
}

export interface AiModelSuggestion {
  pull: string;
  name: string;
  download: string;
  why: string;
  tools: boolean;
  vision: boolean;
  contextK?: number;
}

export interface AiModelTier {
  memory: string;
  note: string;
  models: AiModelSuggestion[];
}

export interface AiModelGuide {
  checked: string;
  tiers: AiModelTier[];
  notes: string[];
  sources: string[];
}

export interface AiModelCheck {
  name: string;
  passed: boolean;
  detail: string;
}

export interface AiModelTestResult {
  ok: boolean;
  model: string;
  millis: number;
  checks: AiModelCheck[];
  summary: string;
}

export interface AiMessage {
  role: "user" | "assistant";
  text: string;
}

export interface AiLook {
  tool: string;
  module?: Module;
  summary: string;
}

export interface AiChatReply {
  text: string;
  looked: AiLook[];
  modules: Module[];
  usedToday: number;
}

export interface AiBreakdownReply {
  steps: RoutineStep[];
}

export interface AiAuditEntry {
  at: number;
  kind: string;
  modules: Module[];
  tools: string[];
  model: string;
  inputTokens: number;
  outputTokens: number;
}

/** How close a food photo's estimate is likely to be. */
export type EstimateConfidence = "LOW" | "MEDIUM" | "HIGH";

/** One food or drink seen in a photo: its portion (grams, or ml when unit is "ml") and what it holds, estimated. */
export interface FoodPhotoItem {
  name: string;
  grams: number;
  nutrients: Nutrients;
  confidence: EstimateConfidence;
  /** What it assumed: "assumed cooked weight". */
  assumption: string;
  /** One of the person's own foods with a similar name, to log instead. */
  match?: Food;
  unit: "g" | "ml";
}

/** POST /api/ai/food-photo (multipart: photo, meal?, note?). */
export interface FoodPhotoEstimate {
  items: FoodPhotoItem[];
  notes: string;
  refused: boolean;
  usedToday: number;
  /** Eating-disorder recovery: show foods and portions without calorie or macro numbers (they're still here, for logging). */
  hideNumbers: boolean;
}

/** The food in POST /api/ai/portion: only these words go with the photo (PortionFood). */
export interface PortionFood {
  name: string;
  serving: string;
  servingGrams?: number;
  brand?: string;
  packageGrams?: number;
  recipeServings?: number;
}

/** POST /api/ai/portion (multipart: photo, package?, food, note?): how many servings the photo shows. */
export interface PortionEstimate {
  servings: number;
  /** One short sentence on how it judged it. */
  note: string;
  /** Couldn't tell (note says what to try); servings is 0. */
  refused: boolean;
  usedToday: number;
}

// ---------------------------------------------------------------- Arranging screens (Layouts.kt)

/** One screen: its sections in the person's order, and those hidden. */
export interface ScreenLayout {
  order: string[];
  hidden: string[];
}

/** Every screen the person has arranged (GET/PUT /api/layout), by key. */
export interface LayoutPrefs {
  screens: Record<string, ScreenLayout>;
}

/** Keys shared with the phone app; other screens are "web.<screen>". */
export const LAYOUT_TODAY = "today";
export const LAYOUT_QUICK = "today.quick";
export const LAYOUT_NAV = "nav";
export const layoutKey = (screen: string) => `web.${screen}`;
export const LAYOUT_MAX_SECTIONS = 80;

export type TodaySection =
  | "SCORES" | "UP_NEXT" | "INSIGHTS" | "QUICK" | "MEDS" | "MIND" | "CYCLE" | "CONTINENCE" | "SUPPLIES" | "NEURO" | "TRANSITION"
  | "VITALS" | "DRINKS" | "SYMPTOMS" | "HABITS" | "HORMONES" | "LIFE_STAGE" | "APPOINTMENTS" | "ACTIVITY" | "SLEEP"
  | "HEART" | "STRESS" | "FOOD" | "WATER" | "WORKOUTS" | "BODY" | "ALSO" | "DAY";

export type QuickAction =
  | "FOOD" | "WATER" | "MOOD" | "PERIOD" | "BLADDER" | "DOSE" | "WEIGHT" | "COFFEE" | "DRINK" | "WORKOUT" | "SLEEP"
  | "CHECK_IN" | "SYMPTOM" | "BLOOD_PRESSURE" | "GLUCOSE" | "HABIT" | "ENERGY" | "OVERLOAD" | "CALM" | "MOMENT"
  | "PHOTO" | "MEASUREMENTS" | "APPOINTMENT" | "MEDITATE" | "ILL" | "TEMPERATURE";

/** Quick actions, in the default order, with the feature each needs (null: always). */
export const QUICK_ACTIONS: { id: QuickAction; label: string; module: Module | null }[] = [
  { id: "FOOD", label: "Log food", module: "NUTRITION" }, { id: "WATER", label: "Water", module: "NUTRITION" },
  { id: "MOOD", label: "Mood", module: "MIND" }, { id: "PERIOD", label: "Period", module: "CYCLE" },
  { id: "BLADDER", label: "Bladder & bowel", module: "CONTINENCE" }, { id: "DOSE", label: "Medications", module: "MEDICATIONS" },
  { id: "WEIGHT", label: "Weight", module: "BODY" }, { id: "COFFEE", label: "Coffee", module: "NUTRITION" },
  { id: "DRINK", label: "A drink", module: "NUTRITION" }, { id: "WORKOUT", label: "Workout", module: "ACTIVITY" },
  { id: "SLEEP", label: "Add a night", module: "SLEEP" }, { id: "CHECK_IN", label: "Check in", module: null },
  { id: "SYMPTOM", label: "Symptom", module: "SYMPTOMS" }, { id: "BLOOD_PRESSURE", label: "Blood pressure", module: "VITALS" },
  { id: "GLUCOSE", label: "Glucose", module: "VITALS" }, { id: "HABIT", label: "Habits", module: "HABITS" },
  { id: "ENERGY", label: "Energy & focus", module: "NEURO" }, { id: "OVERLOAD", label: "Too much", module: "NEURO" },
  { id: "CALM", label: "Calm", module: "MIND" }, { id: "MOMENT", label: "Euphoria", module: "TRANSITION" },
  { id: "PHOTO", label: "Photo", module: "PHOTOS" }, { id: "MEASUREMENTS", label: "Measurements", module: "BODY" },
  { id: "APPOINTMENT", label: "Appointment", module: "APPOINTMENTS" },
  { id: "MEDITATE", label: "Meditate", module: null },
  { id: "ILL", label: "Feeling ill", module: "SYMPTOMS" },
  // A thermometer reading: with Vitals, or where the day feed offers it (DayFeed.logTemperature).
  { id: "TEMPERATURE", label: "Temperature", module: null },
];
/* How many quick actions show in Today's row (QuickAction.SHOWN) is lib/today.ts's QUICK_ROW. */

export type NavPage = "TODAY" | "TRENDS" | "FOOD" | "REPORTS" | "DEVICES" | "CONDITIONS" | "ASSISTANT" | "ALERTS" | "MEDITATION"
  /** Insurance claims: a Care area once an insurer is connected (its id is Care's card id too). Never shared. */
  | "CLAIMS";

/** Applies a saved layout to a screen's sections (ids in the default order): the person's order, then new ones where they'd be. */
export function arrange<T>(defaults: T[], id: (t: T) => string, layout?: ScreenLayout): T[] {
  if (!layout || layout.order.length === 0) return defaults;
  const byId = new Map(defaults.map((d) => [id(d), d] as const));
  const placed: T[] = layout.order.map((k) => byId.get(k)).filter((d): d is T => d !== undefined);
  defaults.forEach((item, i) => {
    if (layout.order.includes(id(item))) return;
    const before = defaults.slice(0, i).reverse().find((prev) => placed.includes(prev));
    placed.splice(before === undefined ? 0 : placed.indexOf(before) + 1, 0, item);
  });
  return placed;
}

/** arrange(), less what's hidden. */
export function visible<T>(defaults: T[], id: (t: T) => string, layout?: ScreenLayout): T[] {
  const hidden = new Set(layout?.hidden ?? []);
  return arrange(defaults, id, layout).filter((d) => !hidden.has(id(d)));
}

// ---------------------------------------------------------------- Mealie

/** The person's Mealie (GET /api/mealie): connected or not, as of connecting. The token never comes back. */
export interface MealieStatus {
  connected: boolean;
  url?: string;
  user?: string;
  version?: string;
  /** Paused in Settings › Where your data goes: still connected, but nothing is asked of it. */
  paused?: boolean;
}

/** A recipe in Mealie: [food] is one serving, ready to log; missing when it has no nutrition there. */
export interface MealieRecipe {
  slug: string;
  name: string;
  food?: Food;
  servings?: number;
  link?: string;
}

export interface MealieRecipes { items: MealieRecipe[]; problem?: string }

/** A day's meal plan in Mealie, in the day's meal order. */
export interface MealiePlan { date: string; entries: MealiePlanEntry[]; problem?: string }

export interface MealiePlanEntry {
  meal: Meal;
  title: string;
  recipe?: MealieRecipe;
  note?: string;
  /** Already in the diary that day. */
  logged?: boolean;
}

// ---------------------------------------------------------------- Where your data goes (Privacy.kt)

/** Every way something about a person can leave the server (GET /api/privacy). */
export type DataPath =
  | "FOOD_DATABASE" | "WEATHER" | "MEALIE" | "AI_ASSISTANT" | "AI_CONNECTORS" | "WEBHOOKS" | "BROWSER_PUSH" | "EMAIL" | "SHARES"
  | "HOME_ASSISTANT" | "SIGN_IN" | "USDA_FOODS" | "HEALTH_RECORDS"
  /** A connected health insurer (Anthem), for claims and coverage. */
  | "INSURER"
  /** The owner's other server (high availability): everything, kept the same way. Not pausable (pausable false). */
  | "OTHER_SERVER"
  /** A self-hosted model of the person's own (the assistant and its insights). */
  | "AI_OWN_MODEL";

/** ON: set up and in use. PAUSED: set up, but paused by the person. NOT_SET_UP: nothing goes. OFF_ON_SERVER: the admin turned it off for everyone. */
export type DataPathState = "ON" | "PAUSED" | "NOT_SET_UP" | "OFF_ON_SERVER";

/** One way out, said plainly. */
export interface DataDestination {
  path: DataPath;
  /** "Open Food Facts". */
  name: string;
  /** Who's at the other end: "A non-profit food database", "Anthropic, who make Claude". */
  who: string;
  /** The addresses it goes to, where known. */
  hosts?: string[];
  /** What goes, and what never does. */
  what: string;
  /** When it goes. */
  whenSent: string;
  state: DataPathState;
  /** How many are set up (links, webhooks, browsers, shares, keys), where that's a thing. */
  count?: number;
  /** Whether the person can pause it here (signing in can't be). */
  pausable?: boolean;
  /** Where it's set up in the apps: settings.connections, settings.ai, settings.sharing… */
  setUp?: string;
}

export interface DataMap {
  destinations: DataDestination[];
  /** What stays put: everything else. */
  note: string;
  /** What the server's admins can and can't see, said honestly. */
  admins?: string;
}

/** Pausing or resuming one way out (PUT /api/privacy/{path}). */
export interface DataPathChange {
  paused: boolean;
}

// ---------------------------------------------------------------- Health alerts (Alerts.kt)

/** How soon to act: URGENT could need care now (its advice says when to call emergency services), DOCTOR is worth a doctor's look soon, WATCH worth keeping an eye on. */
export type AlertLevel = "URGENT" | "DOCTOR" | "WATCH";

export type AlertKind =
  | "HIGH_HEART_RATE" | "LOW_HEART_RATE" | "IRREGULAR_RHYTHM" | "LOW_OXYGEN" | "OXYGEN_DIPS" | "GETTING_SICK" | "RESTING_HEART_RISE"
  // Each of these is off until the person turns it on (ExtraAlerts).
  | "POSSIBLE_FEVER" | "INFECTION_SIGNS" | "FAST_BREATHING" | "HIGH_BLOOD_PRESSURE" | "LOW_BLOOD_PRESSURE" | "LOW_GLUCOSE" | "HIGH_GLUCOSE" | "WEIGHT_GAIN"
  // A thermometer's 35 °C (95 °F) or under (thermometer or fever on); a cuff's irregular-pulse flag on 2+ readings in 14 days (rhythm on).
  | "LOW_TEMPERATURE" | "IRREGULAR_PULSE";

/** The alerts that are off until the person turns them on (AlertSettings.extra). */
export interface ExtraAlerts {
  fever: boolean;
  infection: boolean;
  fastBreathing: boolean;
  oxygenAtRest: boolean;
  bloodPressure: boolean;
  glucose: boolean;
  weightGain: boolean;
  /** Thermometer readings (also watched with fever on). An older server leaves it out: off. */
  thermometer?: boolean;
}

/** Each one's name and what it watches for (ExtraAlert.label and .help), in the server's order. */
export const EXTRA_ALERTS: { key: keyof ExtraAlerts; label: string; help: string }[] = [
  {
    key: "fever", label: "Possible fever",
    help: "When your skin temperature stays 1 °C (1.8 °F) above your usual for that time of day for 2 hours, or 0.6 °C (1.1 °F) with your resting heart rate and breathing up. " +
      "A ring or watch can't measure a fever itself, so it asks you to check with a thermometer. Your thermometer's readings are watched too.",
  },
  {
    key: "thermometer", label: "Thermometer readings",
    help: "When a thermometer reads 38 °C (100.4 °F) or more, a fever: 39.4 °C (103 °F) means calling a doctor now, and 40 °C (104 °F), or a fever with a fast heart rate and fast breathing, " +
      "could need care now. 35 °C (95 °F) or under is too cold and could need care now. On with Possible fever too.",
  },
  { key: "infection", label: "Signs that can come with a serious infection", help: "When a raised skin temperature comes with a resting heart rate of 100 or more and 22 or more breaths a minute, in the same hours." },
  { key: "fastBreathing", label: "Fast breathing at rest", help: "When you take 24 or more breaths a minute, asleep or at rest, for half an hour or more, and more than you usually do." },
  { key: "oxygenAtRest", label: "Low blood oxygen at rest", help: "When three readings within an hour, awake and still, are 92% or under. 88% or under could need care now." },
  { key: "bloodPressure", label: "Blood pressure out of range", help: "180/120 or higher, or under 90/60 with dizziness noted or a fast heart rate." },
  { key: "glucose", label: "Blood glucose out of range", help: "Under 3.9 mmol/L (70 mg/dL), and under 3.0 (54) could need care now; over 16.7 (300), or over 13.9 (250) twice." },
  { key: "weightGain", label: "Quick weight gain", help: "1 kg (2 lb) in a day, or 2 kg (5 lb) in a week, from a scale's weigh-ins (not ones entered by hand)." },
];

/** What the person said about an alert when putting it away. */
export type AlertFeedback = "ACTIVE" | "EXPECTED" | "DEVICE" | "DOCTOR" | "OTHER";

/** Each answer's words (AlertFeedback.label), in the server's order. */
export const ALERT_FEEDBACK_LABELS: Record<AlertFeedback, string> = {
  ACTIVE: "I was active",
  EXPECTED: "I know why",
  DEVICE: "The device slipped or misread",
  DOCTOR: "I'm getting it checked",
  OTHER: "Something else",
};

/** What the person said about an alert on getting ill (GETTING_SICK, RESTING_HEART_RISE); the first two tune the check. */
export type IllnessFeedback = "FELT_FINE" | "GETTING_SICK" | "SOMETHING_ELSE";

/** Each answer's words (IllnessFeedback.label), in the server's order. */
export const ILLNESS_FEEDBACK_LABELS: Record<IllnessFeedback, string> = {
  FELT_FINE: "I felt fine",
  GETTING_SICK: "I was getting sick",
  SOMETHING_ELSE: "Something else explains it (alcohol, workout, stress…)",
};

/** The four signs of getting ill. */
export type IllnessSign = "RESTING_HEART_RATE" | "HRV" | "TEMPERATURE" | "BREATHING";

/** How readily the signs of getting ill raise an alert: 3 of 4 signs, 2 of 4 (the default), or 2 of 4 at lower thresholds. */
export type IllnessSensitivity = "FEWER" | "BALANCED" | "EARLIER";

/** Each sensitivity's words (IllnessSensitivity.label and .help), in the server's order. */
export const ILLNESS_SENSITIVITY: Record<IllnessSensitivity, { label: string; help: string }> = {
  FEWER: { label: "Fewer alerts", help: "Only when three of the four signs show together." },
  BALANCED: { label: "Balanced", help: "When two of the four signs show together." },
  EARLIER: { label: "Earlier", help: "When two signs show, even a little smaller. More heads-ups, and more that turn out to be nothing." },
};

/** One sign the person's answers have tuned (HealthAlerts.tuning). */
export interface AlertTuning {
  sign: IllnessSign;
  /** Its thresholds times this: 1.1–1.5. */
  factor: number;
  feltFine: number;
  gettingSick?: number;
  /** "Tuned to you: temperature counts a little less (3 alerts you said you felt fine)". */
  text: string;
}

/** One reading behind an alert: "Highest" · "146 bpm". */
export interface AlertReading {
  label: string;
  value: string;
}

export interface HealthAlert {
  id: string;
  kind: AlertKind;
  level: AlertLevel;
  title: string;
  body: string;
  /** What to do. For URGENT, it starts with when to call emergency services. */
  advice: string;
  evidence?: AlertReading[];
  /** When it began and (for a spell) ended. */
  start: number;
  end?: number;
  /** The devices whose readings it came from. */
  devices?: string[];
  createdAt: number;
  seenAt?: number;
  dismissedAt?: number;
  feedback?: AlertFeedback;
  /** The signs behind an alert on getting ill. */
  signs?: IllnessSign[];
  /** What the person said about an alert on getting ill. */
  illnessFeedback?: IllnessFeedback;
}

/** Each person's alert settings (PUT /api/alerts/settings); the server keeps the numbers within ALERT_LIMITS. */
export interface AlertSettings {
  enabled: boolean;
  /** Heart rate (bpm) that counts as high when it stays there for 10 minutes at rest: 100–180. */
  highHeartRate: number;
  /** Heart rate (bpm) that counts as low when it stays there for 10 minutes while awake: 30–60. */
  lowHeartRate: number;
  /** Blood oxygen (%) that counts as low: 85–94. */
  lowOxygen: number;
  /** Watch for the signs of getting ill (resting heart rate, HRV, temperature and breathing together). */
  illness: boolean;
  /** Watch a chest strap's rhythm. */
  rhythm: boolean;
  /** Tell the person by notification (the phone, and the browser if it's set up). */
  notify: boolean;
  /** How readily the signs of getting ill raise an alert (the server always sends it). */
  illnessSensitivity?: IllnessSensitivity;
  /** The alerts that are off until turned on (the server always sends it). */
  extra?: ExtraAlerts;
  /** Whether the phone's emergency alarm is armed, as the phone last said (it lives on the phone). */
  emergencyAlarm?: boolean;
}

/** What the alerts can watch with the person's devices: "Heart rhythm" · "Needs a chest strap…". */
export interface AlertWatch {
  what: string;
  how: string;
  watching: boolean;
}

/** GET /api/alerts?days=30. Never shared. */
export interface HealthAlerts {
  /** Newest first. */
  alerts: HealthAlert[];
  settings: AlertSettings;
  watching: AlertWatch[];
  /** What they can and can't do, plainly. */
  limits: string;
  checkedAt?: number;
  /** The signs the person's answers have tuned (none: each as it started). */
  tuning?: AlertTuning[];
}

/** Putting an alert away, with what the person said about it (POST /api/alerts/{id}/dismiss): feedback, or illness for one on getting ill. */
export interface AlertDismiss {
  feedback?: AlertFeedback;
  illness?: IllnessFeedback;
}

// ---------------------------------------------------------------- Today's feed (Timeline.kt)

/** What a timeline item is. OTHER stands in for a kind this version doesn't know (a newer server's). */
export type TimelineKind =
  | "SLEEP" | "NAP" | "WORKOUT" | "MEAL" | "DRINK" | "DOSE_TAKEN" | "DOSE_SKIPPED" | "DOSE_CHANGE"
  | "BATHROOM" | "LEAK" | "PRODUCT_CHANGE" | "PELVIC_FLOOR" | "MOOD" | "CHECK_IN" | "CALM" | "JOURNAL"
  | "ENERGY" | "OVERLOAD" | "FOCUS" | "ROUTINE" | "SYMPTOM" | "BLOOD_PRESSURE" | "GLUCOSE" | "WEIGHT" | "MEASUREMENT"
  | "HABIT" | "APPOINTMENT" | "VOICE_PRACTICE" | "TRANSITION_MOMENT" | "CYCLE_DAY" | "PHOTO" | "HEALTH_ALERT"
  /** A claim the insurer denied, on the day of the care (never shared). */
  | "CLAIM"
  /** Something the assistant noticed (the person's own, never shared). */
  | "INSIGHT"
  /** Feeling ill: it began, a check-in, a home test, feeling better. */
  | "ILLNESS" | "OTHER";

/** One thing in the day's timeline ("Your day"). */
export interface TimelineItem {
  /** Stable: the kind and the source's own id ("dose_taken:4f2a…"). */
  id: string;
  kind: TimelineKind;
  /** When it happened (or began). */
  at: number;
  /** When it ended, for things that last (a night, a workout, a migraine). */
  end?: number;
  /** Something of the day without a time of its own (a cycle day, a habit ticked, the check-in): `at` is the day's start. */
  allDay?: boolean;
  /** Short and plain: "Sleep", "Night brief", "Porridge and banana". */
  title: string;
  /** A factual line: "Changed · the one before was damp after 2 h 30 min", "Lunch · 610 kcal". */
  detail?: string;
  /** The feature it comes from (shown to someone viewing a share only if it's shared). */
  module?: Module;
  /** The page a tap opens. */
  page?: AppPage;
  /** What the apps can open or edit: the entry's id (a date, YYYY-MM-DD, for a day's entry like the cycle or the check-in). */
  ref?: string;
  /** An appointment's video visit link, for Join, until it's over (lib/videoLink.ts): the person's own feed only, never a share's. */
  videoLink?: string;
}

/** What's live now ("Right now"). OTHER stands in for a kind this version doesn't know. */
export type NowKind =
  | "WEARING" | "DOSE_DUE" | "DOSE_OVERDUE" | "FOOD_TODAY" | "APPOINTMENT_SOON" | "ENERGY_TODAY" | "VOICE_PRACTICE_DUE" | "HEALTH_ALERT"
  /** The evening's wind-down time: a guided meditation to start. */
  | "WIND_DOWN"
  /** A claim newly denied, not opened or put away yet (never shared). */
  | "CLAIM_DENIED"
  /** The account itself: a password reset an admin started, or one just done (never shared). */
  | "ACCOUNT"
  /** Something new the assistant noticed, or a data check found (never shared). */
  | "INSIGHT"
  /** Feeling ill: today's check-in, not done yet (or a nudge about it). */
  | "ILLNESS_CHECK_IN" | "OTHER";

/** What a "Right now" item's one action does (NowAction's keys). */
export type NowActionKey =
  | "continence.change" | "dose.take" | "food.add" | "energy.add" | "voice.start" | "appointment.open" | "alert.open"
  /** Joins a video visit: this device opens ids.url (an https link), never the server (ids: appointmentId, url). */
  | "appointment.join"
  /** Opens a guided meditation, ready to start (ids: meditationId). */
  | "meditation.open"
  /** Opens a claim (GET /api/claims/{claimId}, which marks it seen) (ids: claimId). */
  | "claim.open"
  /** Opens Security (two-factor, sign-ins, access history). */
  | "security.open"
  /** Opens a sign-in waiting for the person's own key, to approve or turn away (ids: requestId). */
  | "key.approve"
  /** Opens what the assistant noticed (ids: insightId). */
  | "insight.open"
  /** Opens today's check-in for an illness (ids: episodeId). */
  | "illness.checkin";

/** The one thing a "Right now" item offers. */
export interface NowAction {
  /** The button's words: "Change", "Take", "Add", "Start", "Open". */
  label: string;
  /** What it does. A newer server may send a key this version doesn't know: leave the button out then. */
  action: NowActionKey;
  /** What it needs, by name: medicationId, scheduledFor (epoch ms), supplyId, meal, date, lessonId, appointmentId, alertId, meditationId, claimId. */
  ids?: Record<string, string>;
}

/** One live thing ("Right now"). */
export interface NowItem {
  /** Stable while it's the same thing ("dose:<medication>:<time>"). */
  id: string;
  kind: NowKind;
  title: string;
  detail?: string;
  /** How far along, 0–1, where that means something (food against the day's target, time on against the usual). */
  progress?: number;
  module?: Module;
  page?: AppPage;
  action?: NowAction;
  /** Higher comes first: 100 could need care now, 80s a dose, 70 time for a check, down to 20 for a gentle nudge. */
  priority: number;
  /** The moment it's about: a dose's time, an appointment's, when something went on. */
  at?: number;
}

/**
 * GET /api/feed?date=: `now` only for today and only for the person's own account (empty while
 * viewing a share); `items` newest first, then the day's untimed things.
 */
export interface DayFeed {
  date: string;
  now: NowItem[];
  items: TimelineItem[];
  /** Some of the day is locked with the person's own key, not in hand on this sign-in (or for this viewer). */
  locked?: boolean;
  /**
   * Whether + offers a thermometer reading (TEMPERATURE) without Vitals on: thermometer or possible
   * fever alerts on, feeling ill, or a ring's skin temperature (likely body temperature). Own only.
   */
  logTemperature?: boolean;
}

// ---------------------------------------------------------------- Medical records (Records.kt)

/** The health record systems this server can read from; ANTHEM is an insurer (claims, not a record). */
export type RecordProvider = "EPIC" | "ATHENA" | "ANTHEM";
export const RECORD_PROVIDERS: Record<RecordProvider, string> = { EPIC: "Epic", ATHENA: "athenahealth", ANTHEM: "Anthem" };

/** Somewhere to connect: an organization on Epic, or athenahealth's practices. */
export interface RecordOrganization {
  name: string;
  fhirBaseUrl: string;
  provider: RecordProvider;
}

export type RecordKind = "LAB" | "VITAL" | "MEDICATION" | "CONDITION" | "ALLERGY" | "IMMUNIZATION" | "PROCEDURE";
export const RECORD_KINDS: Record<RecordKind, string> = {
  LAB: "Lab results", VITAL: "Vital signs", MEDICATION: "Medications", CONDITION: "Conditions",
  ALLERGY: "Allergies", IMMUNIZATION: "Immunizations", PROCEDURE: "Procedures",
};
export type RecordFlag = "HIGH" | "LOW" | "ABNORMAL";

/** One patient portal connected. Its access never leaves the server. */
export interface RecordConnection {
  id: string;
  organization: string;
  fhirBaseUrl: string;
  provider: RecordProvider;
  connectedAt: number;
  lastSyncAt?: number;
  /** What went wrong last time, said plainly; missing when all's well. */
  problem?: string;
  /** Whether it brings itself up to date once a day; otherwise each sign-in does once. */
  keepsUpdating: boolean;
  counts: Partial<Record<RecordKind, number>>;
  /** For an insurer: how many claims came from it. */
  claims?: number;
}

export interface HealthRecords {
  /** The systems the server's admin has set up; none, and there's nothing to connect to. */
  providers: RecordProvider[];
  paused: boolean;
  connections: RecordConnection[];
  /** Insurers paused in Settings › Where your data goes (DataPath INSURER), apart from records. */
  insurerPaused?: boolean;
}

export interface RecordItem {
  id: string;
  connectionId: string;
  kind: RecordKind;
  title: string;
  detail?: string;
  date?: string;
  at?: number;
  status?: string;
  flag?: RecordFlag;
  organization: string;
  /** For a medication: to offer as a new medication here. */
  medication?: Medication;
}

export interface RecordConnect {
  organization: string;
  fhirBaseUrl: string;
  provider: RecordProvider;
  app?: boolean;
}

export interface RecordAuthorize {
  url: string;
}

// ---------------------------------------------------------------- Insurance claims (Claims.kt)

/** What a claim was for. */
export type ClaimType = "MEDICAL" | "PHARMACY" | "DENTAL" | "VISION" | "HOSPITAL_STAY";
export const CLAIM_TYPES: Record<ClaimType, string> = {
  MEDICAL: "Medical", PHARMACY: "Pharmacy", DENTAL: "Dental", VISION: "Vision", HOSPITAL_STAY: "Hospital stay",
};

/** Where a claim stands. */
export type ClaimStatus = "PAID" | "PARTLY_PAID" | "DENIED" | "PENDING";

/** One service or item on a claim. Amounts in whole cents (US dollars). */
export interface ClaimLine {
  what?: string;
  date?: string;
  billedCents?: number;
  allowedCents?: number;
  planPaidCents?: number;
  youOweCents?: number;
  denialReasons?: string[];
}

/** One claim (an explanation of benefits), in plain words. Amounts in whole cents, missing where the insurer didn't say. */
export interface Claim {
  id: string;
  connectionId: string;
  type: ClaimType;
  status: ClaimStatus;
  /** "Paid", "Went toward your deductible", "Partly paid", "Denied", "Pending". */
  statusText: string;
  /** The day of the care (or the fill), YYYY-MM-DD. */
  serviceDate?: string;
  serviceEnd?: string;
  /** Who gave the care, or the pharmacy. */
  provider?: string;
  /** What it was for, in plain words. */
  what?: string;
  diagnoses?: string[];
  billedCents?: number;
  allowedCents?: number;
  planPaidCents?: number;
  youOweCents?: number;
  /** Why it wasn't paid (or not all of it), in plain words. */
  denialReasons?: string[];
  /** The insurer's notes. */
  notes?: string[];
  drug?: string;
  daysSupply?: number;
  fillDate?: string;
  insurer: string;
  /** The insurer's claim number, to quote when calling or appealing. */
  claimNumber?: string;
  processedOn?: string;
  lines?: ClaimLine[];
  /** For a denial: when this server first saw it denied (news until opened or put away). */
  deniedSeenAt?: number;
  seenAt?: number;
  dismissedAt?: number;
}

/** One plan the person is covered by. */
export interface CoverageSummary {
  id: string;
  connectionId: string;
  insurer: string;
  plan?: string;
  /** "Medical", "Dental", "Vision", "Pharmacy". */
  kind?: string;
  memberSince?: string;
  until?: string;
  active: boolean;
}

/** GET /api/claims/summary: this year at a glance (amounts in whole cents). */
export interface ClaimsSummary {
  year: number;
  claims: number;
  billedCents: number;
  planPaidCents: number;
  youOwedCents: number;
  denied: number;
  /** The newest denials (any year), newest first: at most five. */
  newestDenials: Claim[];
  /** Denials not opened or put away: what the phone tells after a sync, and Right now shows. */
  newDenials: Claim[];
  coverage: CoverageSummary[];
  connected: boolean;
  lastSyncAt?: number;
}

// ---------------------------------------------------------------- Your own key (OwnKey.kt)

/** "Lock my data with my own key" (Security; single sign-on accounts only). */
export type OwnKeyState = "OFF" | "TURNING_ON" | "ON" | "TURNING_OFF";

/** How far turning it on or off has got. */
export interface OwnKeyProgress {
  done: number;
  total: number;
}

/** A sign-in waiting for the person's key: approve (POST /api/keys/devices/{id}/approve) or turn away (DELETE /api/keys/devices/{id}). */
export interface KeyDeviceRequest {
  id: string;
  kind: SessionKind;
  device: string;
  ip?: string;
  agent?: string;
  method?: SignInMethod;
  at: number;
}

/** GET /api/keys. unlocked false: sealed areas answer 423 with ErrorBody.code "locked"; show lockedText there. */
export interface OwnKeyStatus {
  available: boolean;
  unavailableReason?: string;
  state: OwnKeyState;
  unlocked: boolean;
  progress?: OwnKeyProgress;
  since?: number;
  recoveryKeyAt?: number;
  devices: KeyDeviceRequest[];
  /** Background work waiting for one of the person's devices: "Medical records and claims", "Reminders and the weekly digest". */
  waiting: string[];
  waitingSince?: number;
  cacheHours: number;
  /** What sealed areas say while this sign-in is locked. */
  lockedText: string;
  /** What the key covers, and (notCovered) what it doesn't yet: show both with the setting. */
  covers: string;
  notCovered: string;
}

/** POST /api/keys/start: shown once; nothing is saved until POST /api/keys/confirm. */
export interface OwnKeySetup {
  setupId: string;
  /** Eight groups of four letters and digits. */
  recoveryKey: string;
  /** Which groups (1–8) to type back. */
  confirmGroups: number[];
  expiresAt: number;
  tradeOffs: string[];
  newRecoveryKey: boolean;
}

/** POST /api/keys/confirm: the groups asked for, in confirmGroups' order. */
export interface OwnKeyConfirm {
  setupId: string;
  groups: string[];
}

/** POST /api/keys/unlock. */
export interface OwnKeyUnlock {
  recoveryKey: string;
}

/**
 * Any error's body: code "locked" (this sign-in lacks the person's own key), "locked_share" (a viewer
 * without a key for it), or "standby" (409 on a standby server: make the change on `main`).
 */
export interface ErrorBody {
  error: string;
  code?: "locked" | "locked_share" | "standby" | string;
  /** With code "standby": the main's address. */
  main?: string;
  /** With code "standby": the term this server knows of. */
  term?: number;
}

export const OWN_KEY_LOCKED = "Locked: approve from your phone or enter your recovery key";

// ---------------------------------------------------------------- High availability (Ha.kt)

/** ALONE: an ordinary server. MAIN: takes every change. STANDBY: copies the main; reads only. */
export type HaRole = "ALONE" | "MAIN" | "STANDBY";

/**
 * GET /api/ha (no sign-in). Paired servers also send X-SAMH-Role and X-SAMH-Term on every /api
 * answer; send back the highest term seen as X-SAMH-Term.
 */
export interface HaInfo {
  role: HaRole;
  term: number;
  /** Where changes go. */
  main?: string;
  /** Both servers' addresses, this one first; empty when not paired. */
  servers: string[];
  /** Changes are refused here (show the standby banner). */
  readOnly: boolean;
}

export type HaState =
  | "ALONE" | "MAIN" | "STANDBY_AWAY" | "COPYING" | "CATCHING_UP" | "IN_SYNC" | "MAIN_AWAY" | "PAUSED"
  | "VERSION_MISMATCH" | "RECONCILING" | "HANDING_OVER" | "PAIRING_LOST";

export type HaEventKind =
  | "PAIRED" | "PROMOTED" | "FAILOVER" | "DEMOTED" | "RECONCILED" | "COPIED" | "PAUSED" | "RESUMED" | "UNPAIRED"
  | "VERSION_MISMATCH" | "SETTINGS";

export interface HaEvent {
  at: number;
  kind: HaEventKind;
  detail: string;
  /** The admin who did it; absent when the server did it by itself. */
  by?: string;
}

/** One row both servers changed while cut off: table and times only. */
export interface HaConflict {
  table: string;
  theirsAt: number;
  oursAt: number;
  kept: "theirs" | "ours";
  change: "insert" | "update" | "delete";
}

/** "Reconciled N changes, M conflicts". */
export interface HaReconcileReport {
  at: number;
  fromTerm: number;
  changes: number;
  inserted: number;
  updated: number;
  deleted: number;
  unchanged: number;
  conflicts: number;
  skipped: number;
  items: HaConflict[];
}

export interface HaCopyProgress {
  bytes: number;
  total: number;
  files: number;
}

/** GET /api/admin/ha: Admin › Server › High availability. */
export interface HaStatus {
  role: HaRole;
  term: number;
  state: HaState;
  problem?: string;
  thisUrl?: string;
  peerUrl?: string;
  pairedAt?: number;
  schema: number;
  version: string;
  /** Derived from the key (never the key): both servers must show the same. */
  keyId: string;
  lastSeq: number;
  appliedSeq: number;
  lagChanges: number;
  lagSeconds: number;
  lastContactAt?: number;
  logChanges: number;
  failoverWaitMinutes: number;
  autoFailover: boolean;
  failoverAt?: number;
  paused: boolean;
  copy?: HaCopyProgress;
  filesPending: number;
  allowHttp: boolean;
  reports: HaReconcileReport[];
  events: HaEvent[];
}

/** POST /api/admin/ha/pairing-code: shown once; 10 minutes; single use. */
export interface HaPairingCode {
  code: string;
  expiresAt: number;
  mainUrl: string;
}

/** POST /api/admin/ha/pair: everything on this server is replaced by the main's, so confirm must be true. */
export interface HaPairRequest {
  mainUrl: string;
  code: string;
  thisUrl?: string;
  confirm: boolean;
}

/** POST /api/admin/ha/promote (force: though the main doesn't answer), /make-standby, /unpair. */
export interface HaConfirm {
  confirm: boolean;
  force?: boolean;
}

/** POST /api/admin/ha/pause. */
export interface HaPause {
  paused: boolean;
}

/** PUT /api/admin/ha/settings. */
export interface HaSettingsChange {
  /** 2 to 1440. */
  failoverWaitMinutes?: number;
  autoFailover?: boolean;
}

export const HA_TEXT = {
  STANDBY: "This is the standby server: it shows everything, but changes are made on the main.",
  STANDBY_BANNER: "You're on the standby server. Everything is here to read; to change anything, use the main.",
  HANDING_OVER: "This server is handing over to the other one: try again in a moment.",
} as const;

// ---------------------------------------------------------------- Feeling ill: cold, flu or COVID (Illness.kt, with SYMPTOMS)

export type IllnessLike = "COLD" | "FLU" | "COVID";

/** Each one's name, alone ("Cold") and in a sentence ("a cold"). */
export const ILLNESS_LIKE: Record<IllnessLike, { label: string; inSentence: string }> = {
  COLD: { label: "Cold", inSentence: "a cold" },
  FLU: { label: "Flu", inSentence: "flu" },
  COVID: { label: "COVID", inSentence: "COVID" },
};

export type IllnessSymptom =
  | "FEVER" | "CHILLS" | "COUGH" | "SORE_THROAT" | "RUNNY_NOSE" | "SNEEZING" | "HEADACHE" | "BODY_ACHES" | "TIREDNESS"
  | "TASTE_SMELL" | "SHORT_OF_BREATH" | "NAUSEA" | "DIARRHOEA";

/** What a check-in asks, in order (IllnessSymptom's labels). */
export const ILLNESS_SYMPTOMS: { id: IllnessSymptom; label: string }[] = [
  { id: "FEVER", label: "Fever or feeling feverish" }, { id: "CHILLS", label: "Chills" }, { id: "COUGH", label: "Cough" },
  { id: "SORE_THROAT", label: "Sore throat" }, { id: "RUNNY_NOSE", label: "Runny or stuffy nose" }, { id: "SNEEZING", label: "Sneezing" },
  { id: "HEADACHE", label: "Headache" }, { id: "BODY_ACHES", label: "Body aches" }, { id: "TIREDNESS", label: "Tiredness" },
  { id: "TASTE_SMELL", label: "Loss or change of taste or smell" }, { id: "SHORT_OF_BREATH", label: "Short of breath" },
  { id: "NAUSEA", label: "Feeling sick or being sick" }, { id: "DIARRHOEA", label: "Diarrhoea" },
];

/** How bad: 1 a little, 2 quite bad, 3 very bad. */
export const ILLNESS_LEVELS = ["A little", "Quite bad", "Very bad"];

export type IllnessOnset = "SUDDEN" | "GRADUAL";
export const ILLNESS_ONSETS: { id: IllnessOnset; label: string }[] = [
  { id: "SUDDEN", label: "Suddenly, within a few hours" }, { id: "GRADUAL", label: "Gradually, over a day or two" },
];

export type IllnessTestKind = "COVID_HOME" | "COVID_PCR" | "FLU";
export const ILLNESS_TESTS: { id: IllnessTestKind; label: string }[] = [
  { id: "COVID_HOME", label: "COVID home test" }, { id: "COVID_PCR", label: "COVID PCR test" }, { id: "FLU", label: "Flu test" },
];
export type IllnessTestResult = "POSITIVE" | "NEGATIVE";

export interface IllnessTest {
  at: number;
  kind: IllnessTestKind;
  result: IllnessTestResult;
  id?: string;
}

/** One illness, from when symptoms began to feeling better. Sealed on the server. */
export interface IllnessEpisode {
  onset: number;
  end?: number;
  onsetKind?: IllnessOnset;
  exposure: IllnessLike[];
  tests: IllnessTest[];
  note?: string;
  id?: string;
  date?: string;
}

/** POST /api/illness. */
export interface IllnessStart {
  onset: number;
  onsetKind?: IllnessOnset;
  exposure?: IllnessLike[];
  checkIn?: IllnessCheckIn;
  note?: string;
}

/** How it's going: POST /api/illness/{id}/checkins. */
export interface IllnessCheckIn {
  at: number;
  /** IllnessSymptom name to how bad (1–3). */
  symptoms: Partial<Record<string, number>>;
  other?: string[];
  /** 1 very unwell … 5 well. */
  feeling?: number;
  /** Typed in, in °C. */
  temperatureC?: number;
  helps?: string[];
  note?: string;
  episodeId?: string;
  id?: string;
  date?: string;
}

export const ILLNESS_HELPS = ["rest", "fluids", "a warm drink", "honey", "a steamy shower", "fresh air", "sleep"];
export const ILLNESS_FEELINGS = ["Very unwell", "Unwell", "So-so", "A little better", "Well"];

export interface IllnessReason {
  like: IllnessLike;
  text: string;
  supports: boolean;
}

export interface IllnessPicture {
  mostLike?: IllnessLike;
  alsoPossible: IllnessLike[];
  headline: string;
  reasons: IllnessReason[];
  tested: boolean;
  testAdvice?: string;
  /** Always said: only a test can tell COVID and flu apart. */
  onlyATest: string;
}

export type IllnessTrend = "UNKNOWN" | "EASING" | "STEADY" | "WORSENING" | "WORSE_AGAIN";

export interface IllnessCourse {
  day: number;
  stage: string;
  trend: IllnessTrend;
  trendText: string;
  betterBy?: string;
  next: string[];
  callDoctor?: string;
  feverDays: number;
  lastFeverAt?: number;
  aroundOthers: string;
}

export interface IllnessHelp {
  emergencyTitle: string;
  emergency: string[];
  doctorTitle: string;
  doctor: string[];
  earlyCall?: string;
  earlyReasons: string[];
}

export interface IllnessSignDay {
  date: string;
  temperatureC?: number;
  restingHr?: number;
  hrv?: number;
  breathing?: number;
  skinTemp?: number;
  load?: number;
}

export interface IllnessUsual {
  restingHr?: number;
  hrv?: number;
  breathing?: number;
}

/** GET /api/illness/{id}. */
export interface IllnessView {
  episode: IllnessEpisode;
  checkIns: IllnessCheckIn[];
  picture: IllnessPicture;
  course: IllnessCourse;
  help: IllnessHelp;
  days: IllnessSignDay[];
  usual?: IllnessUsual;
  signs: string[];
  medicines: string[];
  checkedInToday: boolean;
  /** "Feeling ill · day 3 · most like a cold · easing". */
  line: string;
}

export interface IllnessPast {
  id: string;
  onset: number;
  end?: number;
  days: number;
  mostLike?: IllnessLike;
  tested: boolean;
  line: string;
}

/** GET /api/illness. */
export interface IllnessOverview {
  open?: IllnessView;
  past: IllnessPast[];
}
