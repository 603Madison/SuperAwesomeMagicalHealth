import {
  Activity, Baby, BatteryLow, Brain, CalendarClock, CalendarHeart, CloudSun, Coffee, Droplet, Droplets, Dumbbell, Egg, Flame, FlaskConical, Footprints,
  Gauge, Heart, HeartPulse, ListChecks, Moon, Pill, Salad, Scale, Sparkles, Stethoscope, Syringe, Thermometer, ThermometerSun, Wind, Wine, Zap, type LucideIcon,
} from "lucide-react";

/** The insights' icons, by the names the server gives them. */
export const INSIGHT_ICONS: Record<string, LucideIcon> = {
  zap: Zap, "battery-low": BatteryLow, heart: Heart, activity: Activity, thermometer: Thermometer, moon: Moon,
  footprints: Footprints, dumbbell: Dumbbell, egg: Egg, flame: Flame, droplet: Droplet, scale: Scale, sparkles: Sparkles, salad: Salad,
  pill: Pill, calendar: CalendarHeart,
  gauge: Gauge, "heart-pulse": HeartPulse, coffee: Coffee, wine: Wine, stethoscope: Stethoscope, "list-checks": ListChecks, syringe: Syringe,
  baby: Baby, "thermometer-sun": ThermometerSun, "calendar-clock": CalendarClock, flask: FlaskConical, "flask-conical": FlaskConical,
  brain: Brain, cloud: CloudSun, "cloud-sun": CloudSun, droplets: Droplets, wind: Wind,
};
