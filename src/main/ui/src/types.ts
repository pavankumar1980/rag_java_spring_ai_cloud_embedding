import type React from "react";

export type DayId = 1 | 2 | 3 | 4 | 5 | 6 | 7;

export type Message = {
  id: string;
  role: "user" | "assistant";
  text: string;
  timestamp: number;
  isError?: boolean;
  route?: string;
  attempts?: number;
  relevantCount?: number;
  sources?: string[];
  status?: string;
  cacheHit?: boolean;
};

export type DayConfig = {
  id: DayId;
  title: string;
  short: string;
  description: string;
  icon: React.ReactNode;
  detail: string;
};

export type Day6Metrics = {
  total_requests?: number;
  cache_hits?: number;
  cache_misses?: number;
  cache_hit_rate?: number;
  guardrail_blocks?: number;
  fallback_count?: number;
  errors?: number;
  avg_latency_sec?: number;
  total_tokens_est?: number;
  cache_size?: number;
};

export type Day7SummaryRow = {
  day: string;
  passed: number;
  total: number;
  avgLatency: number | null;
};

export type Day7DetailRow = {
  day: string;
  question: string;
  passed: boolean;
  latency: number | null;
};

export type Day7Metrics = {
  cache_hits?: number;
  cache_hit_rate?: number;
  guardrail_blocks?: number;
};

export type Day7Eval = {
  summary: Day7SummaryRow[];
  details: Day7DetailRow[];
  day6Metrics: Day7Metrics | null;
};

export type RubricCriterionUI = {
  criterionName: string;
  maxPoints: number;
  exceedsCriteria: string;
  meetsCriteria: string;
  belowCriteria: string;
};

export type AssignmentStatus = {
  jobId: string;
  status: string;
  initialScore: number;
  finalScore: number;
  maxScore: number;
  iterations: number;
  error: string;
  effectiveFormat: string;
  hasDraft: boolean;
  hasAudit: boolean;
};
