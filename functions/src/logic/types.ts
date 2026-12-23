export type Channel = "push" | "text" | "email" | "off";

/** Message types a partner can configure (docs/DESIGN.md: "Partner settings"). */
/** "checkin" is the daily report (with the evening check-in when there was one). */
export const MESSAGE_TYPES = ["binge_alert", "unblock_alert", "checkin", "work_hours_change", "work_unblock"] as const;
export type MessageType = (typeof MESSAGE_TYPES)[number];

export interface PartnerPrefs {
  channels: Record<MessageType, Channel>;
  /** Local quiet hours in the partner's timezone, "HH:mm". Messages in this window are held until it ends. */
  quietHours?: { start: string; end: string; tz: string } | null;
}

export const DEFAULT_PARTNER_PREFS: PartnerPrefs = {
  channels: { binge_alert: "push", unblock_alert: "push", checkin: "push", work_hours_change: "push", work_unblock: "push" },
  quietHours: null,
};

export interface HabitDef { id: string; name: string; time: string; days: number[]; enabled: boolean }

export interface ScheduleDoc {
  tz: string;
  /** ISO weekday (1=Mon..7=Sun) -> [{startMin,endMin}] */
  workWeek: Record<string, { startMin: number; endMin: number }[]>;
  /** yyyy-MM-dd -> ranges (empty = day off) */
  exceptions?: Record<string, { startMin: number; endMin: number }[]>;
  habits: HabitDef[];
  /** Bedtime, minutes after midnight; absent = no bedtime reminder. */
  bedtimeMin?: number;
  /** Your categories and what each counts as (Varies ones as MIXED), written by the Mac. */
  categories?: { id: string; label: string; level: string; variable?: boolean }[];
  /** Email the daily report to yourself too (default true). */
  reportEmail?: boolean;
}
