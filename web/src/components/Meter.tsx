/** How far towards a target: a rounded bar, its track a quieter step of the same colour. */
export function Meter({ value, max, color = "var(--c1)", label, over = false }: { value: number; max: number; color?: string; label: string; over?: boolean }) {
  const fraction = max > 0 ? Math.min(1, value / max) : 0;
  return (
    <div className="meter" role="meter" aria-label={label} aria-valuenow={Math.round(value)} aria-valuemin={0} aria-valuemax={Math.round(max)} style={{ ["--meter-color" as string]: color }}>
      <div className={`meter-fill ${over && value > max ? "is-over" : ""}`} style={{ width: `${fraction * 100}%` }} />
    </div>
  );
}
