import type { DayId, Day6Metrics, Day7DetailRow, Day7Eval, Day7SummaryRow, Message } from "./types";
import { DAYS } from "./constants";

export function toNumber(value: unknown): number | null {
  if (typeof value === "number" && Number.isFinite(value)) return value;
  if (typeof value === "string" && value.trim() !== "") {
    const parsed = Number(value.trim());
    return Number.isFinite(parsed) ? parsed : null;
  }
  return null;
}

export function latencyFrom(obj: Record<string, unknown>): number | null {
  const secKeys = ["avg_latency_sec", "avgLatencySec", "latency_sec", "latencySec", "avg_latency_s", "latency_s"];
  for (const key of secKeys) {
    const value = toNumber(obj[key]);
    if (value !== null) return value;
  }
  const msKeys = ["avg_latency_ms", "avgLatencyMs", "latency_ms", "latencyMs"];
  for (const key of msKeys) {
    const value = toNumber(obj[key]);
    if (value !== null) return value / 1000;
  }
  const genericKeys = ["avg_latency", "avgLatency", "latency", "time_sec", "duration_sec"];
  for (const key of genericKeys) {
    const value = toNumber(obj[key]);
    if (value !== null) return value;
  }
  return null;
}

function passedFrom(obj: Record<string, unknown>): boolean {
  if (typeof obj.passed === "boolean") return obj.passed;
  if (typeof obj.pass === "boolean") return obj.pass;
  if (typeof obj.is_pass === "boolean") return obj.is_pass;
  if (typeof obj.success === "boolean") return obj.success;
  const status = String(obj.status ?? obj.result ?? obj.outcome ?? "").toLowerCase();
  if (status.includes("fail")) return false;
  if (status.includes("pass")) return true;
  const numeric = toNumber(obj.passed ?? obj.pass);
  return numeric !== null ? numeric > 0 : false;
}

function normalizeDay7Detail(item: unknown, index: number): Day7DetailRow {
  if (typeof item === "string") return { day: "—", question: item, passed: false, latency: null };
  if (item && typeof item === "object") {
    const obj = item as Record<string, unknown>;
    return {
      day: String(obj.day ?? obj.day_id ?? obj.dayId ?? obj.name ?? obj.label ?? "—"),
      question: String(obj.question ?? obj.q ?? obj.prompt ?? obj.query ?? obj.text ?? obj.title ?? `Question ${index + 1}`),
      passed: passedFrom(obj),
      latency: latencyFrom(obj),
    };
  }
  return { day: "—", question: `Question ${index + 1}`, passed: false, latency: null };
}

function normalizeDay7Summary(item: unknown, index: number): Day7SummaryRow {
  if (item && typeof item === "object") {
    const obj = item as Record<string, unknown>;
    const day = String(obj.day ?? obj.day_id ?? obj.dayId ?? obj.name ?? obj.label ?? `Day ${index + 1}`);
    let passed = toNumber(obj.pass ?? obj.passed ?? obj.pass_count ?? obj.passed_count ?? obj.correct ?? obj.passedCount);
    let total = toNumber(obj.total ?? obj.total_count ?? obj.count ?? obj.questions ?? obj.total_questions ?? obj.totalCount);
    const score = typeof obj.score === "string" ? obj.score : typeof obj.score_text === "string" ? obj.score_text : "";
    if (score.includes("/")) {
      const [p, t] = score.split("/");
      passed = toNumber(p) ?? passed;
      total = toNumber(t) ?? total;
    }
    return { day, passed: passed ?? 0, total: total ?? passed ?? 0, avgLatency: latencyFrom(obj) };
  }
  return { day: `Day ${index + 1}`, passed: 0, total: 0, avgLatency: null };
}

export function deriveSummary(details: Day7DetailRow[]): Day7SummaryRow[] {
  const byDay = new Map<string, { passed: number; total: number; latencySum: number; latencyCount: number }>();
  for (const detail of details) {
    const entry = byDay.get(detail.day) ?? { passed: 0, total: 0, latencySum: 0, latencyCount: 0 };
    entry.total += 1;
    if (detail.passed) entry.passed += 1;
    if (detail.latency !== null) {
      entry.latencySum += detail.latency;
      entry.latencyCount += 1;
    }
    byDay.set(detail.day, entry);
  }
  return Array.from(byDay.entries()).map(([day, value]) => ({
    day,
    passed: value.passed,
    total: value.total,
    avgLatency: value.latencyCount > 0 ? value.latencySum / value.latencyCount : null,
  }));
}

export function normalizeDay7(data: unknown): Day7Eval {
  if (Array.isArray(data)) {
    const details = data.map(normalizeDay7Detail);
    return { summary: deriveSummary(details), details, day6Metrics: null };
  }
  if (data && typeof data === "object") {
    const obj = data as Record<string, unknown>;
    const summaryRaw = obj.summary ?? obj.summaries ?? obj.days ?? obj.day_summary ?? obj.scores ?? obj.day_scores ?? obj.day_results;
    const detailsRaw = obj.results ?? obj.details ?? obj.detailed_results ?? obj.detailed ?? obj.questions ?? obj.eval_results ?? obj.evaluations ?? obj.items;
    const metricsRaw = obj.day6_metrics ?? obj.day6Metrics ?? obj.day_6_metrics ?? obj.day6;
    const details = Array.isArray(detailsRaw) ? detailsRaw.map(normalizeDay7Detail) : [];
    const summary = Array.isArray(summaryRaw) ? summaryRaw.map(normalizeDay7Summary) : details.length > 0 ? deriveSummary(details) : [];
    let day6Metrics: Day7Eval["day6Metrics"] = null;
    if (metricsRaw && typeof metricsRaw === "object") {
      const metrics = metricsRaw as Record<string, unknown>;
      const cacheHits = toNumber(metrics.cache_hits ?? metrics.cacheHits);
      const cacheHitRate = toNumber(metrics.cache_hit_rate ?? metrics.cacheHitRate ?? metrics.cache_hit_rate_pct);
      const guardrailBlocks = toNumber(metrics.guardrail_blocks ?? metrics.guardrailBlocks);
      if (cacheHits !== null || cacheHitRate !== null || guardrailBlocks !== null) {
        day6Metrics = {
          cache_hits: cacheHits ?? undefined,
          cache_hit_rate: cacheHitRate ?? undefined,
          guardrail_blocks: guardrailBlocks ?? undefined,
        };
      }
    }
    return { summary, details, day6Metrics };
  }
  return { summary: [], details: [], day6Metrics: null };
}

export function formatLatency(value: number | null): string {
  return value === null ? "—" : `${value.toFixed(3)} s`;
}

export function formatRate(value: number | undefined): string {
  if (typeof value !== "number") return "—";
  return value <= 1 ? `${(value * 100).toFixed(1)}%` : `${value}%`;
}

export function formatTime(timestamp: number): string {
  return new Date(timestamp).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" });
}

export function welcomeFor(day: DayId): Message {
  const config = DAYS.find((item) => item.id === day)!;
  if (day === 7) {
    return {
      id: `welcome-${day}`,
      role: "assistant",
      text: "Day 7 is ready — Deployment + Final Eval. Use the panel to start the stack with Docker Compose and run the final eval across Day 1–6.",
      timestamp: Date.now(),
      route: "needs_docs",
      attempts: 0,
      relevantCount: 0,
      sources: [],
    };
  }
  return {
    id: `welcome-${day}`,
    role: "assistant",
    text: `${config.title} is ready — ${config.short}. Ask a question about the documents. Answers will keep their [Source 1] style citations inline.`,
    timestamp: Date.now(),
    route: "needs_docs",
    attempts: 0,
    relevantCount: 0,
    sources: [],
  };
}

export function initialHistories(): Record<DayId, Message[]> {
  return { 1: [welcomeFor(1)], 2: [welcomeFor(2)], 3: [welcomeFor(3)], 4: [welcomeFor(4)], 5: [welcomeFor(5)], 6: [welcomeFor(6)], 7: [welcomeFor(7)] };
}

export function formatDay6Metrics(metrics: Day6Metrics): { label: string; value: string }[] {
  const rate = typeof metrics.cache_hit_rate === "number"
    ? (metrics.cache_hit_rate <= 1 ? `${(metrics.cache_hit_rate * 100).toFixed(1)}%` : `${metrics.cache_hit_rate}%`)
    : "—";
  const latency = typeof metrics.avg_latency_sec === "number" ? `${metrics.avg_latency_sec.toFixed(3)} s` : "—";
  return [
    { label: "Total Requests", value: String(metrics.total_requests ?? 0) },
    { label: "Cache Hits", value: String(metrics.cache_hits ?? 0) },
    { label: "Cache Misses", value: String(metrics.cache_misses ?? 0) },
    { label: "Cache Hit Rate", value: rate },
    { label: "Guardrail Blocks", value: String(metrics.guardrail_blocks ?? 0) },
    { label: "Fallback Count", value: String(metrics.fallback_count ?? 0) },
    { label: "Avg Latency", value: latency },
    { label: "Cache Size", value: String(metrics.cache_size ?? 0) },
    { label: "Errors", value: String(metrics.errors ?? 0) },
    { label: "Total Tokens (est.)", value: String(metrics.total_tokens_est ?? 0) },
  ];
}
