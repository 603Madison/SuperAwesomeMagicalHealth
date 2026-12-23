import { Fragment, useEffect, useMemo, useState } from "react";
import { useNavigate, useSearchParams } from "react-router-dom";
import { ArrowRightLeft, Barcode, Copy, GlassWater, Lightbulb, MoreHorizontal, Pencil, Plus, Salad, Search, ShoppingCart, Trash2, Undo2, Zap } from "lucide-react";
import { api } from "../lib/api";
import { dayLabel, num, shiftDate, useToday } from "../lib/format";
import type { Food as FoodItem, FoodDay, FoodEntry, Meal } from "../lib/types";
import { Meter } from "../components/charts";
import { Button, Card, CardAction, DateNav, ErrorNotice, Field, IconButton, Menu, Modal, PageHeader, Segmented, Spinner, errorToast, toast, useLoad } from "../components/ui";
import { useArrange, useHashScroll, type Section } from "../components/Arrange";
import { MealPlanCard, MealieResults, useMealie } from "./Mealie";
import { layoutKey } from "../lib/types";
import { useFoodNumbers, useMicros, useWater } from "../lib/fields";
import { useModules } from "../App";
import { DrinksCard } from "./Drinks";
import { useReadOnly } from "../lib/viewing";
import { amountText, logSuggestion } from "../components/Insights";
import { FoodPhotoFlow, SnapPhoto } from "./FoodPhoto";
import { PortionPhoto } from "./PortionPhoto";
import { CarriedLine, CarriedList, MicrosCard, MoreNutrients } from "./FoodMicros";
import { scaled, typedNutrients, type NutrientKey } from "../lib/micros";
import { sourceGroups, sourceName } from "../lib/foodSources";
import { GradeBadge, GradeReasons, MyFoods } from "./FoodGrade";
import { ProcessingCard, processingMenu, processingNote, useProcessing } from "./FoodProcessing";

const MEALS: { id: Meal; label: string }[] = [
  { id: "BREAKFAST", label: "Breakfast" },
  { id: "LUNCH", label: "Lunch" },
  { id: "DINNER", label: "Dinner" },
  { id: "SNACK", label: "Snacks" },
];

export function Food() {
  const [params, setParams] = useSearchParams();
  // Today unless the address names a day; left open overnight, today moves on.
  const now = useToday();
  const date = params.get("date") ?? now;
  const setDate = (d: string) => setParams(d === now ? {} : { date: d }, { replace: true });
  const { data, error, loading, reload, setData } = useLoad(() => api.foodDay(date), [date]);
  const drinks = useLoad(() => api.drinksDay(date).catch(() => undefined), [date]);
  const readOnly = useReadOnly();
  const modules = useModules();
  const water = useWater(modules);
  // In eating disorder recovery: foods and meals, and no amounts (calories, macros, targets) anywhere.
  const numbers = useFoodNumbers();
  // Vitamins and minerals: while their field shows, and never in recovery.
  const micros = useMicros(modules);
  // How processed foods are, and the ultra-processed share: while its field shows, and never in recovery.
  const processing = useProcessing();
  // "?add=LUNCH" (from the +) opens adding to that meal straight away.
  const asked = params.get("add");
  const [adding, setAdding] = useState<Meal | null>(() => (!readOnly && MEALS.some((m) => m.id === asked) ? (asked as Meal) : null));
  const stopAdding = () => {
    setAdding(null);
    if (params.has("add")) {
      const next = new URLSearchParams(params);
      next.delete("add");
      setParams(next, { replace: true });
    }
  };
  const [editing, setEditing] = useState<FoodEntry | null>(null);
  const mealie = useMealie();
  const navigate = useNavigate();
  useHashScroll(!!data);

  const sections: Section[] = [
    // Ideas from what's been eaten before, for the meal it is now: today only.
    { id: "ideas", label: "Ideas", when: date === now, node: data && <Ideas date={date} readOnly={readOnly} numbers={numbers} onChanged={reload} /> },
    // What's planned in Mealie for the day, when it's connected: a card of its own for each day.
    { id: "mealplan", label: "Meal plan", when: !!mealie?.connected, node: <MealPlanCard key={date} date={date} numbers={numbers} readOnly={readOnly} onChanged={reload} /> },
    { id: "totals", label: "Totals", when: numbers, node: data && <Totals day={data} /> },
    { id: "processed", label: "How processed", when: processing, node: data && <ProcessingCard day={data} /> },
    { id: "micros", label: "Vitamins & minerals", when: micros, node: data && <MicrosCard day={data} /> },
    { id: "water", label: "Water", when: water, node: data && <WaterCard day={data} readOnly={readOnly} onChanged={reload} /> },
    { id: "drinks", label: "Drinks", node: data && <DrinksCard day={drinks.data} date={date} readOnly={readOnly} onChanged={() => { drinks.reload(); reload(); }} /> },
    ...MEALS.map((m) => ({
      id: m.id.toLowerCase(), label: m.label, node: data && (
        <MealCard
          meal={m} day={data} readOnly={readOnly} numbers={numbers} processing={processing}
          onAdd={() => setAdding(m.id)} onEdit={setEditing} onChanged={reload}
          onRemoved={(id) => setData({ ...data, entries: data.entries.filter((e) => e.id !== id) })}
        />
      ),
    })),
  ];
  const arranged = useArrange(layoutKey("food"), "Food", sections);

  return (
    <div className="page">
      <PageHeader title="Food" subtitle={numbers ? "What you eat, against what you burn" : "What you eat, meal by meal"} actions={<>
        <DateNav date={date} label={dayLabel(date)} onChange={setDate} max={shiftDate(now, 1)} />
        {!readOnly && <IconButton label="Shopping" title="Shopping" onClick={() => navigate("/food/shopping")}><ShoppingCart size={20} /></IconButton>}
        {arranged.button}
      </>} />
      {error && <ErrorNotice message={error} onRetry={reload} />}
      {!data && loading && <div className="center-pad"><Spinner size={28} /></div>}
      <div style={{ opacity: loading ? 0.6 : 1 }}>{arranged.render()}</div>
      {adding && <AddFood date={date} meal={adding} numbers={numbers} micros={micros} onClose={stopAdding} onAdded={reload} />}
      {editing && <EditEntry entry={editing} onClose={() => setEditing(null)} onSaved={reload} />}
    </div>
  );
}

/**
 * "Ideas for dinner": foods and meals eaten before, best first, each added with one tap (not while
 * viewing a share). Another meal from the menu. Without numbers (eating disorder recovery), no amounts.
 */
function Ideas({ date, readOnly, numbers, onChanged }: { date: string; readOnly: boolean; numbers: boolean; onChanged: () => void }) {
  const [meal, setMeal] = useState<Meal | undefined>(undefined);
  const { data, error, reload } = useLoad(() => api.foodSuggestions(date, meal), [date, meal]);
  const [busy, setBusy] = useState<string | null>(null);
  const shown = data?.meal ?? meal;
  const label = MEALS.find((m) => m.id === shown)?.label.toLowerCase() ?? "now";
  const changed = () => { onChanged(); reload(); };
  return (
    <Card
      id="ideas" title={`Ideas for ${label}`} icon={<Lightbulb size={18} />} className="span-2 ideas-card"
      action={<Menu label="Ideas for another meal" trigger={<MoreHorizontal size={20} />} items={MEALS.map((m) => ({ label: `Ideas for ${m.label.toLowerCase()}`, onSelect: () => setMeal(m.id) }))} />}
    >
      {error && <p className="muted small">Ideas aren't available just now.</p>}
      {data && data.items.length === 0 && <p className="muted small">Ideas show up here once you've logged a few meals.</p>}
      {data && data.items.length > 0 && (
        <ul className="rows">
          {data.items.map((s) => (
            <li key={s.name} className="row">
              <div className="row-main">
                <div className="row-title">{s.name}</div>
                <div className="row-sub">{s.why}{data.showNumbers && numbers && <> · <span className="nowrap">{amountText(s, true)}</span></>}</div>
              </div>
              {!readOnly && (
                <Button
                  variant="tonal" className="btn-small" busy={busy === s.name} aria-label={`Add ${s.name} to ${label}`}
                  onClick={async () => { setBusy(s.name); await logSuggestion(s, date, changed, data.meal); setBusy(null); }}
                >
                  <Plus size={16} aria-hidden="true" /> Add
                </Button>
              )}
            </li>
          ))}
        </ul>
      )}
    </Card>
  );
}

function Totals({ day }: { day: FoodDay }) {
  const t = day.target;
  const left = t.calories - day.totals.calories;
  return (
    <Card title="Totals" icon={<Salad size={18} />} className="span-2">
      <div className="grid grid-2">
        <div className="form-stack" style={{ gap: 12 }}>
          <div className="big-number">{num(day.totals.calories)}<small>of {num(t.calories)} kcal</small></div>
          <Meter value={day.totals.calories} max={t.calories} color="var(--c1)" label="Calories against your target" over />
          <p className="muted small">
            {left >= 0 ? `${num(left)} kcal left` : `${num(-left)} kcal over`}
            {day.burned != null ? ` · ${num(day.burned)} kcal burned so far today, resting included` : ""}
          </p>
          <p className="muted small">{t.basis}</p>
        </div>
        <Macros eaten={day.totals} target={t} />
      </div>
      {day.totals.fiber != null && (
        <p className="muted small">Fibre {num(day.totals.fiber)} g{day.totals.sugar != null ? ` · sugar ${num(day.totals.sugar)} g` : ""}{day.totals.sodiumMg != null ? ` · sodium ${num(day.totals.sodiumMg)} mg` : ""}</p>
      )}
    </Card>
  );
}

function Macros({ eaten, target }: { eaten: { protein: number; carbs: number; fat: number }; target: { protein: number; carbs: number; fat: number } }) {
  const rows = [
    { name: "Protein", value: eaten.protein, max: target.protein, color: "var(--c1)" },
    { name: "Carbs", value: eaten.carbs, max: target.carbs, color: "var(--c2)" },
    { name: "Fat", value: eaten.fat, max: target.fat, color: "var(--c3)" },
  ];
  return (
    <div className="macros">
      {rows.map((r) => (
        <div key={r.name} className="macro">
          <span className="macro-name"><span className="legend-key" style={{ background: r.color }} />{r.name}</span>
          <Meter value={r.value} max={r.max} color={r.color} label={`${r.name} against target`} over />
          <span className="macro-amount"><strong>{num(r.value)}</strong> / {num(r.max)} g</span>
        </div>
      ))}
    </div>
  );
}

/** Water against its goal, a glass at a time. Only while water shows (You › What you track › Features › Food). */
function WaterCard({ day, readOnly, onChanged }: { day: FoodDay; readOnly: boolean; onChanged: () => void }) {
  const t = day.target;
  const glasses = Math.max(8, Math.ceil(t.waterMl / 250));
  const full = Math.floor(day.waterMl / 250);
  const water = async (ml: number) => {
    try { await api.addWater(day.date, ml); onChanged(); } catch (e) { errorToast(e); }
  };
  const undoWater = async () => {
    const last = day.water[day.water.length - 1];
    if (!last?.id) return;
    try { await api.deleteWater(last.id); onChanged(); } catch (e) { errorToast(e); }
  };
  return (
    <Card title="Water" icon={<GlassWater size={18} />} action={<span className="muted small"><strong>{num(day.waterMl)}</strong> / {num(t.waterMl)} ml</span>}>
      <div className="water-glasses" aria-hidden>
        {Array.from({ length: glasses }, (_, i) => <span key={i} className={`glass ${i < full ? "is-full" : ""}`} />)}
      </div>
      {!readOnly && (
        <div className="button-row">
          <Button onClick={() => water(250)}><GlassWater size={16} /> +250 ml</Button>
          <Button onClick={() => water(500)}>+500 ml</Button>
          {day.water.length > 0 && <Button variant="ghost" onClick={undoWater}><Undo2 size={16} /> Undo</Button>}
        </div>
      )}
    </Card>
  );
}

function MealCard({ meal, day, readOnly, numbers, processing, onAdd, onEdit, onChanged, onRemoved }: {
  meal: { id: Meal; label: string }; day: FoodDay; readOnly: boolean; numbers: boolean; processing: boolean; onAdd: () => void; onEdit: (e: FoodEntry) => void; onChanged: () => void; onRemoved: (id: string) => void;
}) {
  const entries = day.entries.filter((e) => e.meal === meal.id);
  const kcal = entries.reduce((s, e) => s + e.nutrients.calories, 0);
  const copyYesterday = async () => {
    try {
      const { copied } = await api.copyMeal(shiftDate(day.date, -1), day.date, meal.id);
      toast(copied ? `Copied ${copied} from yesterday's ${meal.label.toLowerCase()}` : `Nothing in yesterday's ${meal.label.toLowerCase()}`);
      onChanged();
    } catch (e) { errorToast(e); }
  };
  return (
    <Card
      title={<>{meal.label}<span className="muted" style={{ fontWeight: 400, marginLeft: 8 }}>{entries.length && numbers ? `${num(kcal)} kcal` : ""}</span></>}
      action={!readOnly && <>
        <Menu label={`More for ${meal.label}`} trigger={<MoreHorizontal size={20} />} items={[{ label: `Copy yesterday's ${meal.label.toLowerCase()}`, icon: <Copy size={18} />, onSelect: copyYesterday }]} />
        <CardAction label={`Add to ${meal.label.toLowerCase()}`} onClick={onAdd}><Plus size={18} /></CardAction>
      </>}
    >
      {entries.length > 0 && (
        <ul className="rows">
          {entries.map((e) => (
            <li key={e.id} className="row">
              <div className="row-main">
                <div className="row-title">{e.name}</div>
                <div className="row-sub">{e.brand ? `${e.brand} · ` : ""}{num(e.servings, e.servings % 1 ? 2 : 0)} × {e.serving}{numbers ? ` · P ${num(e.nutrients.protein)} · C ${num(e.nutrients.carbs)} · F ${num(e.nutrients.fat)}` : ""}</div>
                {processing && processingNote(e) && <div className="row-sub muted">{processingNote(e)}</div>}
              </div>
              {numbers && <div className="row-end">{num(e.nutrients.calories)}<div className="muted">kcal</div></div>}
              <div className="row-actions">
                <Menu label={`More for ${e.name}`} trigger={<MoreHorizontal size={18} />} items={[
                  { label: "Change amount", icon: <Pencil size={18} />, onSelect: () => onEdit(e) },
                  ...(processing ? [processingMenu(e, onChanged)] : []),
                  { label: "Move to", icon: <ArrowRightLeft size={18} />, items: MEALS.filter((m) => m.id !== e.meal).map((m) => ({
                    label: m.label, onSelect: async () => { try { await api.changeEntry(e.id!, { meal: m.id }); onChanged(); } catch (err) { errorToast(err); } },
                  })) },
                  { label: "Delete", icon: <Trash2 size={18} />, danger: true, onSelect: async () => {
                    try { await api.deleteEntry(e.id!); onRemoved(e.id!); onChanged(); } catch (err) { errorToast(err); }
                  } },
                ]} />
              </div>
            </li>
          ))}
        </ul>
      )}
    </Card>
  );
}

/** Adding something eaten: search (your foods, Mealie, then USDA and Open Food Facts), a barcode, recent foods, a quick add, or a new food. */
function AddFood({ date, meal, numbers, micros, onClose, onAdded }: { date: string; meal: Meal; numbers: boolean; micros: boolean; onClose: () => void; onAdded: () => void }) {
  const [tab, setTab] = useState<"search" | "recent" | "quick" | "new">("search");
  const [chosen, setChosen] = useState<FoodItem | null>(null);
  const [photo, setPhoto] = useState(false);
  const label = MEALS.find((m) => m.id === meal)!.label;
  if (chosen) return <Servings food={chosen} date={date} meal={meal} numbers={numbers} micros={micros} onBack={() => setChosen(null)} onClose={onClose} onAdded={onAdded} />;
  if (photo) return <FoodPhotoFlow date={date} meal={meal} mealLabel={label} onBack={() => setPhoto(false)} onClose={onClose} onAdded={onAdded} />;
  return (
    <Modal title={`Add to ${label.toLowerCase()}`} onClose={onClose} wide>
      <SnapPhoto onSnap={() => setPhoto(true)} />
      <Segmented label="How to add" value={tab} onChange={setTab} options={[
        { value: "search", label: "Search" }, { value: "recent", label: "Recent" }, { value: "quick", label: "Quick add" }, { value: "new", label: "New food" },
      ]} />
      {tab === "search" && <SearchFoods numbers={numbers} micros={micros} onChoose={setChosen} />}
      {tab === "recent" && <MyFoods row={(f) => <FoodRow food={f} numbers={numbers} micros={micros} onChoose={setChosen} />} />}
      {tab === "quick" && <QuickAdd date={date} meal={meal} numbers={numbers} micros={micros} onDone={() => { onAdded(); onClose(); }} />}
      {tab === "new" && <NewFood numbers={numbers} micros={micros} onSaved={setChosen} />}
    </Modal>
  );
}

function SearchFoods({ numbers, micros, onChoose }: { numbers: boolean; micros: boolean; onChoose: (f: FoodItem) => void }) {
  const [query, setQuery] = useState("");
  const [results, setResults] = useState<{ mine: FoodItem[]; online: FoodItem[]; onlineError?: string } | null>(null);
  const [fromMealie, setFromMealie] = useState(false);
  const [busy, setBusy] = useState(false);
  const isBarcode = /^\d{8,14}$/.test(query.trim());
  useEffect(() => {
    const q = query.trim();
    // Too short (or a barcode): no search, so nothing is busy (an earlier one's answer is dropped below).
    if (q.length < 2 || isBarcode) { setResults(null); setBusy(false); return; }
    let cancelled = false;
    setBusy(true);
    const timer = setTimeout(() => {
      api.searchFoods(q).then((r) => { if (!cancelled) setResults(r); }, (e) => { if (!cancelled) errorToast(e); }).finally(() => { if (!cancelled) setBusy(false); });
    }, 350);
    return () => { cancelled = true; clearTimeout(timer); };
  }, [query, isBarcode]);
  const lookUp = async () => {
    setBusy(true);
    try { onChoose(await api.barcode(query.trim())); } catch (e) { errorToast(e); }
    setBusy(false);
  };
  return (
    <>
      <form className="search-box" onSubmit={(e) => { e.preventDefault(); if (isBarcode) void lookUp(); }}>
        {isBarcode ? <Barcode size={20} /> : <Search size={20} />}
        <input autoFocus value={query} onChange={(e) => setQuery(e.target.value)} placeholder="Search foods, or type a barcode" aria-label="Search foods" />
        {busy && <Spinner size={18} />}
      </form>
      {isBarcode && <Button variant="primary" onClick={lookUp} busy={busy}><Barcode size={18} /> Look up barcode {query.trim()}</Button>}
      {(results || (query.trim().length >= 2 && !isBarcode)) && (
        <div className="search-results">
          {results && results.mine.length > 0 && <div className="result-group-title">Your foods</div>}
          {results?.mine.map((f) => <FoodRow key={f.id} food={f} numbers={numbers} micros={micros} onChoose={onChoose} />)}
          {/* Mealie answers on its own, alongside the food database. */}
          <MealieResults query={isBarcode ? "" : query} numbers={numbers} onChoose={onChoose} onFound={setFromMealie} />
          {results && sourceGroups(results.online).map((g, k) => (
            <Fragment key={`${g.title}-${k}`}>
              <div className="result-group-title">{g.title}</div>
              {g.foods.map((f, i) => <FoodRow key={`${f.barcode}-${i}`} food={f} numbers={numbers} micros={micros} onChoose={onChoose} />)}
            </Fragment>
          ))}
          {results?.onlineError && <p className="muted small">{results.onlineError}</p>}
          {results && results.mine.length === 0 && results.online.length === 0 && !results.onlineError && !fromMealie && <p className="muted">Nothing found. Try other words, or add it as a new food.</p>}
        </div>
      )}
    </>
  );
}

function FoodRow({ food, numbers, micros, onChoose }: { food: FoodItem; numbers: boolean; micros: boolean; onChoose: (f: FoodItem) => void }) {
  // Said only where it's ultra-processed: the rest would be noise in a list.
  const processing = useProcessing();
  const ultra = processing && food.processing === "ULTRA_PROCESSED" ? processingNote(food) : null;
  return (
    <button className="row" onClick={() => onChoose(food)}>
      <div className="row-main">
        <div className="row-title">{food.name}</div>
        <div className="row-sub">{food.source === "MEALIE" ? "Mealie · " : ""}{food.brand ? `${food.brand} · ` : ""}{food.serving}{numbers ? ` · P ${num(food.nutrients.protein)} · C ${num(food.nutrients.carbs)} · F ${num(food.nutrients.fat)}` : ""}</div>
        {micros && <CarriedLine nutrients={food.nutrients} />}
        {ultra && <div className="row-sub muted">{ultra}</div>}
      </div>
      {numbers && <div className="row-end">{num(food.nutrients.calories)}<div className="muted">kcal</div></div>}
      <GradeBadge grade={food.grade} />
    </button>
  );
}

function Servings({ food, date, meal, numbers, micros, onBack, onClose, onAdded }: { food: FoodItem; date: string; meal: Meal; numbers: boolean; micros: boolean; onBack: () => void; onClose: () => void; onAdded: () => void }) {
  const [servings, setServings] = useState("1");
  const [grams, setGrams] = useState(food.servingGrams ? String(Math.round(food.servingGrams)) : "");
  const [busy, setBusy] = useState(false);
  const count = Number(servings.replace(",", ".")) || 0;
  const n = useMemo(() => scaled(food.nutrients, count), [food, count]);
  // Where a food found online came from ("from USDA"); a Mealie recipe says so in its own way.
  const from = food.source === "USDA" || food.source === "OPEN_FOOD_FACTS" ? `from ${sourceName(food.source)}` : null;
  const save = async () => {
    if (count <= 0) return;
    setBusy(true);
    try {
      await api.logFood({ date, meal, servings: count, food });
      toast(`Added ${food.name}`);
      onAdded();
      onClose();
    } catch (e) { errorToast(e); setBusy(false); }
  };
  return (
    <Modal title={food.name} onClose={onClose} footer={<><Button variant="ghost" onClick={onBack}>Back</Button><Button variant="primary" busy={busy} onClick={save}>Add</Button></>}>
      {(food.brand || from) && <p className="muted">{[food.brand, from].filter(Boolean).join(" · ")}</p>}
      <GradeReasons grade={food.grade} />
      <form className="two-col" onSubmit={(e) => { e.preventDefault(); void save(); }}>
        <Field label={`Servings of ${food.serving}`}>
          <input autoFocus inputMode="decimal" value={servings} onChange={(e) => {
            setServings(e.target.value);
            const c = Number(e.target.value.replace(",", "."));
            if (food.servingGrams && c) setGrams(String(Math.round(c * food.servingGrams)));
          }} />
        </Field>
        {food.servingGrams ? (
          <Field label="Or grams">
            <input inputMode="decimal" value={grams} onChange={(e) => {
              setGrams(e.target.value);
              const g = Number(e.target.value.replace(",", "."));
              if (g && food.servingGrams) setServings(String(Math.round((g / food.servingGrams) * 100) / 100));
            }} />
          </Field>
        ) : <div />}
        <button type="submit" hidden />
      </form>
      <PortionPhoto food={food} onServings={(c) => { setServings(String(c)); if (food.servingGrams) setGrams(String(Math.round(c * food.servingGrams))); }} />
      {numbers && <div className="amounts">
        <div className="stat"><div className="stat-label">Calories</div><div className="stat-value">{num(n.calories)}</div></div>
        <div className="stat"><div className="stat-label">Protein</div><div className="stat-value">{num(n.protein, 1)}<span className="stat-unit">g</span></div></div>
        <div className="stat"><div className="stat-label">Carbs</div><div className="stat-value">{num(n.carbs, 1)}<span className="stat-unit">g</span></div></div>
        <div className="stat"><div className="stat-label">Fat</div><div className="stat-value">{num(n.fat, 1)}<span className="stat-unit">g</span></div></div>
      </div>}
      {micros && <CarriedList nutrients={n} />}
    </Modal>
  );
}

/** A quick add: what it was and its amounts; without numbers (eating disorder recovery), just what it was. */
function QuickAdd({ date, meal, numbers, micros, onDone }: { date: string; meal: Meal; numbers: boolean; micros: boolean; onDone: () => void }) {
  const [name, setName] = useState("");
  const [values, setValues] = useState({ calories: "", protein: "", carbs: "", fat: "" });
  const [more, setMore] = useState<Partial<Record<NutrientKey, string>>>({});
  const [busy, setBusy] = useState(false);
  const set = (k: keyof typeof values) => (e: React.ChangeEvent<HTMLInputElement>) => setValues({ ...values, [k]: e.target.value });
  const save = async () => {
    const n = (v: string) => Number(v.replace(",", ".")) || 0;
    if (numbers ? !n(values.calories) : !name.trim()) return;
    const extra = typedNutrients(micros ? more : {});
    if (extra.error) { errorToast(new Error(extra.error)); return; }
    setBusy(true);
    try {
      await api.logFood({ date, meal, servings: 1, name: name.trim() || "Quick add", nutrients: { calories: n(values.calories), protein: n(values.protein), carbs: n(values.carbs), fat: n(values.fat), ...extra.extras, micros: extra.micros } });
      toast("Added");
      onDone();
    } catch (e) { errorToast(e); setBusy(false); }
  };
  return (
    <form className="form-stack" onSubmit={(e) => { e.preventDefault(); void save(); }}>
      <Field label="What it was" help={numbers ? "Optional" : undefined}><input autoFocus value={name} onChange={(e) => setName(e.target.value)} placeholder="e.g. Lunch out" required={!numbers} /></Field>
      {numbers && <div className="amounts">
        <Field label="Calories"><input inputMode="decimal" value={values.calories} onChange={set("calories")} required /></Field>
        <Field label="Protein (g)"><input inputMode="decimal" value={values.protein} onChange={set("protein")} /></Field>
        <Field label="Carbs (g)"><input inputMode="decimal" value={values.carbs} onChange={set("carbs")} /></Field>
        <Field label="Fat (g)"><input inputMode="decimal" value={values.fat} onChange={set("fat")} /></Field>
      </div>}
      {numbers && micros && <MoreNutrients values={more} onChange={setMore} />}
      <Button variant="primary" busy={busy} type="submit"><Zap size={16} /> Add</Button>
    </form>
  );
}

/** A food of the person's own; without numbers (eating disorder recovery), its name and serving only. */
function NewFood({ numbers, micros, onSaved }: { numbers: boolean; micros: boolean; onSaved: (f: FoodItem) => void }) {
  const [food, setFood] = useState({ name: "", brand: "", serving: "1 serving", grams: "", calories: "", protein: "", carbs: "", fat: "" });
  const [more, setMore] = useState<Partial<Record<NutrientKey, string>>>({});
  const [busy, setBusy] = useState(false);
  const set = (k: keyof typeof food) => (e: React.ChangeEvent<HTMLInputElement>) => setFood({ ...food, [k]: e.target.value });
  const n = (v: string) => Number(v.replace(",", ".")) || 0;
  const save = async () => {
    // Fibre and the rest: only what's filled in (a blank stays unknown).
    const extra = typedNutrients(micros ? more : {});
    if (extra.error) { errorToast(new Error(extra.error)); return; }
    setBusy(true);
    try {
      const saved = await api.saveFood({
        name: food.name.trim(), brand: food.brand.trim() || undefined, serving: food.serving.trim() || "1 serving",
        servingGrams: n(food.grams) || undefined, source: "CUSTOM", uses: 0,
        nutrients: { calories: n(food.calories), protein: n(food.protein), carbs: n(food.carbs), fat: n(food.fat), ...extra.extras, micros: extra.micros },
      });
      toast("Saved to your foods");
      onSaved(saved);
    } catch (e) { errorToast(e); setBusy(false); }
  };
  return (
    <form className="form-stack" onSubmit={(e) => { e.preventDefault(); void save(); }}>
      <div className="two-col">
        <Field label="Name"><input autoFocus value={food.name} onChange={set("name")} required /></Field>
        <Field label="Brand" help="Optional"><input value={food.brand} onChange={set("brand")} /></Field>
      </div>
      <div className="two-col">
        <Field label="Serving" help="e.g. 1 cup, 1 slice, 100 g"><input value={food.serving} onChange={set("serving")} /></Field>
        <Field label="Serving weight (g)" help="Optional: lets you log by grams"><input inputMode="decimal" value={food.grams} onChange={set("grams")} /></Field>
      </div>
      {numbers && <>
        <p className="muted small">Per serving:</p>
        <div className="amounts">
          <Field label="Calories"><input inputMode="decimal" value={food.calories} onChange={set("calories")} required /></Field>
          <Field label="Protein (g)"><input inputMode="decimal" value={food.protein} onChange={set("protein")} /></Field>
          <Field label="Carbs (g)"><input inputMode="decimal" value={food.carbs} onChange={set("carbs")} /></Field>
          <Field label="Fat (g)"><input inputMode="decimal" value={food.fat} onChange={set("fat")} /></Field>
        </div>
        {micros && <MoreNutrients values={more} onChange={setMore} />}
      </>}
      <Button variant="primary" busy={busy} type="submit">Save and choose amount</Button>
    </form>
  );
}

function EditEntry({ entry, onClose, onSaved }: { entry: FoodEntry; onClose: () => void; onSaved: () => void }) {
  const [servings, setServings] = useState(String(entry.servings));
  const [busy, setBusy] = useState(false);
  const save = async () => {
    const count = Number(servings.replace(",", "."));
    if (!count) return;
    setBusy(true);
    try { await api.changeEntry(entry.id!, { servings: count }); onSaved(); onClose(); } catch (e) { errorToast(e); setBusy(false); }
  };
  return (
    <Modal title={entry.name} onClose={onClose} footer={<><Button variant="ghost" onClick={onClose}>Cancel</Button><Button variant="primary" busy={busy} onClick={save}>Save</Button></>}>
      <form onSubmit={(e) => { e.preventDefault(); void save(); }}>
        <Field label={`Servings of ${entry.serving}`}><input autoFocus inputMode="decimal" value={servings} onChange={(e) => setServings(e.target.value)} /></Field>
      </form>
    </Modal>
  );
}
