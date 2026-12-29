import { localParts } from "./routing";
import { workEndMin } from "./schedule";
import type { SiteTime } from "./merge";
import type { ScheduleDoc } from "./types";

/** Days off start counting at 6 PM; the report goes by 8 PM at the latest (or when work ends, if later). */
export const DAY_OFF_START_MIN = 18 * 60;
export const LATEST_MIN = 20 * 60;
export const IDLE_MIN = 30;

/**
 * Is it time for today's daily report? After work hours end (6 PM on a day off), once you've been inactive for 30
 * minutes — or at 8 PM regardless. [lastActiveMs] is when the Mac last saw you; a closed laptop stops updating it.
 */
export function reportDue(s: ScheduleDoc, now: Date, lastActiveMs: number | undefined): boolean {
  const { hour, minute } = localParts(now, s.tz);
  const cur = hour * 60 + minute;
  const start = workEndMin(s, now) ?? DAY_OFF_START_MIN;
  if (cur < start) return false;
  if (cur >= Math.max(LATEST_MIN, start)) return true;
  const startMs = now.getTime() - (cur - start) * 60_000;
  return now.getTime() - Math.max(lastActiveMs ?? 0, startMs) >= IDLE_MIN * 60_000;
}

export interface ReportDoc {
  totals?: Record<string, number>;
  deepSessions?: { a: number; b: number }[];
  distractionEvents?: number;
  topSites?: SiteTime[];
  /** Every app and site per level, when the Mac sends them (topSites only has the longest rows). */
  sites?: SiteTime[];
  /** Focused % before and after lunch (or noon). */
  halves?: { morning?: number; afternoon?: number };
}
export interface MiddayDoc { done?: string; should?: string; chips?: string }
export interface PlanTask { text: string; done?: boolean }
export interface CheckinDoc { /** Todoist tasks finished that day: how many, and their names (the latest 20). Open ones are never here. */ tasksDone?: number; tasksDoneNames?: string[]; midday?: MiddayDoc; evening?: boolean; plan?: string; planItems?: PlanTask[]; feeling?: string; helped?: string; hurt?: string; change?: string; note?: string }

/** "2026-11-01" → "Nov 1, 2026" (the date style used everywhere). */
export function fmtDate(isoDate: string): string {
  const [y, m, d] = isoDate.split("-").map(Number);
  return new Date(Date.UTC(y, m - 1, d)).toLocaleDateString("en-US", { timeZone: "UTC", month: "short", day: "numeric", year: "numeric" });
}

export function fmtDuration(sec: number): string {
  const m = Math.round(sec / 60);
  return m < 60 ? `${m}m` : `${Math.floor(m / 60)}h${m % 60 ? ` ${m % 60}m` : ""}`;
}

const LEVELS: [string, string, string][] = [["DEEP", "Focused", "#2e9e5b"], ["MIXED", "Neutral", "#e0a526"], ["WASTED", "Wasted", "#d64545"]];
/** "Morning 64% focused · Afternoon 48%", or null when neither half had enough screen time. */
export function halvesLine(r?: ReportDoc): string | null {
  const h = r?.halves;
  if (h?.morning == null && h?.afternoon == null) return null;
  return [h.morning != null ? `Morning ${h.morning}% focused` : null, h.afternoon != null ? `Afternoon ${h.afternoon}% focused` : null].filter(Boolean).join(" · ");
}

/** The midday answers as label/value rows. */
export function middayRows(m?: MiddayDoc): [string, string][] {
  if (!m) return [];
  return ([["Got done by midday", m.done], ["Should have", m.should], ["In the way", m.chips]] as [string, string | undefined][])
    .filter((r): r is [string, string] => !!r[1]);
}

const esc = (s: string) => s.replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;");

/** [title]: "Here is Dennis's day" or "Your day"; [who]: "Dennis" or "You", for "didn't use the computer today". */
/** [autoSends]: messages OnTask sent your partner by itself (only in your own copy). [categories]: what each category counts as. */
export interface ReportParts { title: string; who: string; report?: ReportDoc; checkin?: CheckinDoc; alsoToday?: string[]; link: string; autoSends?: string[]; categories?: ScheduleDoc["categories"] }

const AUTO_REASONS: Record<string, string> = {
  ignored: "you didn't answer the check-in",
  still_on: "still on it 5 minutes after Back to work",
  drifted_again: "back on it after Back to work",
};

/** "10:42 AM (you didn't answer the check-in, reddit.com)"; [delivered] 0 means it waited for the daily report. */
export function autoSendLine(at: string, reason: string, site: string | undefined, delivered: number): string {
  return `${at} (${[AUTO_REASONS[reason] ?? reason, site].filter(Boolean).join(", ")})${delivered === 0 ? " — held for the daily report" : ""}`;
}

export const partnerParts = (first: string) => ({ title: `Here is ${first}'s day`, who: first });
/** Your own report email's subject. */
export const ownSubject = (isoDate: string) => `OnTask · Your day: ${fmtDate(isoDate)}`;
export const ownParts = { title: "Your day", who: "You" };

/** What the built-in categories count as, for when the account's own list isn't there (or lacks one). */
const BUILT_IN_LEVELS: Record<string, string> = { CORE_WORK: "DEEP", WORK_SUPPORT: "DEEP", ENTERTAINMENT: "WASTED" };

export interface GroupedSite { name: string; category?: string; seconds: number }
export interface LevelGroup { key: string; label: string; color: string; total: number; rows: GroupedSite[]; rest: number }

/** "youtube.com" (a site) and "YouTube" (its pages, or the phone's app) are the same place. */
const siteKey = (name: string) => name.toLowerCase().replace(/^www\./, "").replace(/\.(com|org|net)$/, "");

/**
 * What "Where the time went" lists: the first [SHORT_LIST] apps and sites of a level from 3 minutes up, and past those
 * only ones of 10 minutes or more. So a short list keeps its small items and a long one drops them into "Everything else".
 */
const MIN_LISTED_SEC = 180, LONG_LIST_MIN_SEC = 600, SHORT_LIST = 5;

/**
 * "Where the time went" under Focused, Neutral and Wasted: each level's day total, its apps and sites worth
 * listing (at most [max], longest first), and the [rest] of its total that they don't cover. A site is one row per level
 * however many of its pages were open. A row without its own level counts as its category does; unknown ones are
 * Neutral, as in the apps.
 */
export function sitesByLevel(p: ReportParts, max = Infinity): LevelGroup[] {
  const levels = new Map(Object.entries(BUILT_IN_LEVELS));
  for (const c of p.categories ?? []) levels.set(c.id, c.variable ? "MIXED" : c.level);
  const source = [...(p.report?.sites ?? p.report?.topSites ?? [])].sort((a, b) => b.seconds - a.seconds);
  if (!source.length) return [];
  const byLevel = new Map<string, Map<string, GroupedSite>>();
  for (const s of source) {
    const level = s.level ?? levels.get(s.categoryId ?? "") ?? "MIXED";
    // A page's row is "YouTube: Learning Java".
    const cut = s.itemKey ? s.name.indexOf(": ") : -1;
    const name = cut > 0 ? s.name.slice(0, cut) : s.name;
    const sites = byLevel.get(level) ?? new Map<string, GroupedSite>();
    byLevel.set(level, sites);
    const row = sites.get(siteKey(name)) ?? { name, category: s.category, seconds: 0 };
    sites.set(siteKey(name), row);
    if (row.name.includes(".") && !name.includes(".")) row.name = name;
    row.seconds += s.seconds;
  }
  return LEVELS.map(([key, label, color]) => {
    const rows = [...(byLevel.get(key)?.values() ?? [])].sort((a, b) => b.seconds - a.seconds)
      .filter((r, i) => r.seconds >= (i < SHORT_LIST ? MIN_LISTED_SEC : LONG_LIST_MIN_SEC)).slice(0, max);
    const total = p.report?.totals?.[key] ?? 0;
    return { key, label, color, total, rows, rest: Math.max(0, total - rows.reduce((n, s) => n + s.seconds, 0)) };
  }).filter((g) => g.rows.length || g.total >= 60);
}

/** The three levels side by side: each app or site with its time beside it, wrapping where a phone's columns are narrow. */
function sitesColumns(groups: LevelGroup[]): string {
  const item = (name: string, sec: number, color: string) => `<div style="margin:0 0 5px;color:${color}">${esc(name)} <span style="color:#667;white-space:nowrap">${fmtDuration(sec)}</span></div>`;
  return `<table style="width:100%;table-layout:fixed;border-collapse:collapse"><tr>${groups.map((g) => `<td style="vertical-align:top;padding:0 8px 0 0;font-size:13px;line-height:1.3;word-wrap:break-word;overflow-wrap:break-word">
    <div style="border-top:3px solid ${g.color};padding:6px 0 8px;font-size:14px"><b>${g.label}</b><br>${fmtDuration(g.total)}</div>
    ${g.rows.map((s) => item(s.name, s.seconds, "#123")).join("")}${g.rest >= 60 ? item("Everything else", g.rest, "#889") : ""}</td>`).join("")}</tr></table>`;
}

/** Focused out of focused + wasted: neutral time is shown but doesn't count. With neither, just the time. */
function focusedLine(t: Record<string, number | undefined>): string {
  const deep = t.DEEP ?? 0, judged = deep + (t.WASTED ?? 0);
  return judged > 0 ? `${Math.round((deep / judged) * 100)}% focused` : `${fmtDuration(deep)} focused`;
}

function facts(p: ReportParts) {
  const t = p.report?.totals ?? {};
  const active = LEVELS.reduce((n, [k]) => n + (t[k] ?? 0), 0);
  const sessions = [...(p.report?.deepSessions ?? [])].sort((a, b) => (b.b - b.a) - (a.b - a.a));
  return { t, active, sessions };
}

/** The daily report as text (push, text message, and the email's plain-text part). */
export function reportText(p: ReportParts): string {
  const { t, active, sessions } = facts(p);
  const lines: string[] = [`${p.title}.`];
  if (!active) lines.push(`${p.who} didn't use the computer today.`);
  else {
    lines.push(`${focusedLine(t)} · ` + LEVELS.map(([k, l]) => `${l} ${fmtDuration(t[k] ?? 0)}`).join(" · "));
    const halves = halvesLine(p.report);
    if (halves) lines.push(halves);
    if (sessions.length) lines.push(`Longest focused session ${fmtDuration(sessions[0].b - sessions[0].a)} (${sessions.length} in all)`);
    // The totals are in the line above, so only levels with something to name.
    const groups = sitesByLevel(p, 3).filter((g) => g.rows.length);
    if (groups.length) lines.push("Where the time went:", ...groups.map((g) => `${g.label}: ` + g.rows.map((s) => `${s.name} ${fmtDuration(s.seconds)}`).join(", ")));
  }
  const c = p.checkin;
  const tasks = planTasks(c);
  // Texts can't strike through: finished tasks get a ✓.
  if (typeof c?.tasksDone === "number") lines.push(tasksDoneLine(c.tasksDone) + (doneNames(c).length ? `: ${doneNames(c).join("; ")}` : ""));
  else if (tasks.length) lines.push(`Plan (${tasks.filter((x) => x.done).length} of ${tasks.length} done): ` + tasks.map((x) => (x.done ? "✓ " : "") + x.text).join("; "));
  middayRows(c?.midday).forEach(([l, v]) => lines.push(`${l}: ${v}`));
  if (c?.evening) {
    lines.push(`Felt: ${c.feeling ?? "—"}`);
    if (c.helped) lines.push(`Helped: ${c.helped}`);
    if (c.hurt) lines.push(`Hurt: ${c.hurt}`);
    if (c.change) lines.push(`Tomorrow: ${c.change}`);
    if (c.note) lines.push(`"${c.note}"`);
  } else lines.push("No reflection today.");
  if (p.alsoToday?.length) lines.push(`Also today: ${p.alsoToday.join(" · ")}`);
  if (p.autoSends?.length) lines.push(`Sent to your partner automatically: ${p.autoSends.join(" · ")}`);
  lines.push(`Full day: ${p.link}`);
  return lines.join("\n");
}

/** The finished tasks' names, with "+3 more" when there are more than were sent. */
export function doneNames(c?: CheckinDoc): string[] {
  const names = (Array.isArray(c?.tasksDoneNames) ? c.tasksDoneNames : []).filter((x) => typeof x === "string" && x.trim()).map((x) => x.trim());
  const more = (c?.tasksDone ?? 0) - names.length;
  return names.length && more > 0 ? [...names, `+${more} more`] : names;
}

/** "5 tasks done" (from Todoist). */
export const tasksDoneLine = (n: number) => `${n} task${n === 1 ? "" : "s"} done`;

/** Days before Todoist: the plan written in OnTask. The day's tasks: plans/{date} when there is one, else the check-in's text, one task per line. */
export function planTasks(c?: CheckinDoc): PlanTask[] {
  const items = (c?.planItems ?? []).filter((x) => x && typeof x.text === "string" && x.text.trim());
  if (items.length) return items.map((x) => ({ text: x.text.trim(), done: x.done === true }));
  return (c?.plan ?? "").split("\n").map((t) => t.trim()).filter(Boolean).map((text) => ({ text }));
}

/** The same report as a simple formatted email. */
export function reportHtml(p: ReportParts): string {
  const { t, active, sessions } = facts(p);
  const groups = active ? sitesByLevel(p) : [];
  const c = p.checkin;
  const bar = active ? LEVELS.map(([k, , color]) => `<td style="background:${color};height:10px;width:${((t[k] ?? 0) / active) * 100}%"></td>`).join("") : "";
  const row = (label: string, value: string) => `<tr><td style="color:#667;padding:2px 12px 2px 0;vertical-align:top">${label}</td><td style="padding:2px 0">${value}</td></tr>`;
  const parts = [
    `<h2 style="margin:0 0 4px">${esc(p.title)}</h2>`,
    active ? `<p style="margin:0 0 8px;font-size:18px">${focusedLine(t)}</p><table style="width:100%;border-collapse:collapse;border-radius:4px;overflow:hidden"><tr>${bar}</tr></table>
      <p style="color:#556">${LEVELS.map(([k, l]) => `${l} ${fmtDuration(t[k] ?? 0)}`).join(" · ")}${p.report?.distractionEvents ? ` · ${p.report.distractionEvents} distractions` : ""}</p>`
      : `<p>${esc(p.who)} didn't use the computer today.</p>`,
    active && halvesLine(p.report) ? `<p style="margin:0;color:#556">${esc(halvesLine(p.report)!)}</p>` : "",
    sessions.length ? `<h3 style="margin:16px 0 4px">Longest focused sessions</h3><p style="margin:0">${sessions.slice(0, 3).map((s) => fmtDuration(s.b - s.a)).join(" · ")}</p>` : "",
    groups.length ? `<h3 style="margin:16px 0 6px">Where the time went</h3>${sitesColumns(groups)}` : "",
    typeof c?.tasksDone === "number" ? `<h3 style="margin:16px 0 4px">${tasksDoneLine(c.tasksDone)}</h3>${doneNames(c).length ? `<ul style="margin:0;padding-left:20px">${doneNames(c).map((x) => `<li>${esc(x)}</li>`).join("")}</ul>` : ""}` : planTasks(c).length ? `<h3 style="margin:16px 0 4px">Plan · ${planTasks(c).filter((x) => x.done).length} of ${planTasks(c).length} done</h3><ul style="margin:0;padding-left:20px">${planTasks(c).map((x) => `<li${x.done ? ' style="color:#889"' : ""}>${x.done ? `<s>${esc(x.text)}</s>` : esc(x.text)}</li>`).join("")}</ul>` : "",
    middayRows(c?.midday).length ? `<h3 style="margin:16px 0 4px">Midday check-in</h3><table>${middayRows(c?.midday).map(([l, v]) => row(l, esc(v))).join("")}</table>` : "",
    `<h3 style="margin:16px 0 4px">End of work day check-in</h3>` + (c?.evening
      ? `<table>${row("Felt", esc(c.feeling ?? "—"))}${c.helped ? row("Helped", esc(c.helped)) : ""}${c.hurt ? row("Hurt", esc(c.hurt)) : ""}${c.change ? row("Tomorrow", esc(c.change)) : ""}</table>${c.note ? `<p style="margin:8px 0 0">“${esc(c.note)}”</p>` : ""}`
      : `<p style="margin:0;color:#667">No reflection today.</p>`),
    p.alsoToday?.length ? `<h3 style="margin:16px 0 4px">Also today</h3><p style="margin:0">${p.alsoToday.map(esc).join("<br>")}</p>` : "",
    p.autoSends?.length ? `<h3 style="margin:16px 0 4px">Sent to your partner automatically</h3><p style="margin:0">${p.autoSends.map(esc).join("<br>")}</p>` : "",
    `<p style="margin:20px 0"><a href="${p.link}" style="background:#2563eb;color:#fff;padding:10px 16px;border-radius:8px;text-decoration:none">Open today in OnTask</a></p>`,
  ];
  return `<div style="font-family:-apple-system,Segoe UI,Roboto,sans-serif;max-width:560px;color:#123">${parts.join("")}</div>`;
}
