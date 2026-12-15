import React, { useState } from "react";
import type { Message } from "../types";

export function day6Badge(message: Message): { label: string; className: string } | null {
  const route = (message.route ?? "").toLowerCase();
  const status = (message.status ?? "").toLowerCase();
  const combined = `${route} ${status}`;
  if (message.cacheHit || route === "cache" || status === "cache" || combined.includes("cache_hit") || combined.includes("cache hit")) {
    return { label: "CACHE HIT", className: "bg-emerald-50 text-emerald-700 ring-emerald-200" };
  }
  if (route === "blocked" || status === "blocked" || combined.includes("block")) {
    return { label: "BLOCKED", className: "bg-red-50 text-red-700 ring-red-200" };
  }
  if (route === "fallback" || status === "fallback" || combined.includes("fallback")) {
    return { label: "FALLBACK", className: "bg-amber-50 text-amber-800 ring-amber-200" };
  }
  return null;
}

export function renderAnswer(text: string) {
  const parts = text.split(/(\[Source \d+\])/g);
  return (
    <span style={{ overflowWrap: "anywhere" }}>
      {parts.map((part, index) =>
        /^\[Source \d+\]$/.test(part) ? (
          <span
            key={index}
            className="mx-0.5 inline-flex items-center rounded-full bg-[var(--primary-soft)] px-1.5 py-0.5 align-middle text-[11px] font-bold text-[var(--primary-strong)]"
          >
            {part}
          </span>
        ) : (
          <React.Fragment key={index}>{part}</React.Fragment>
        )
      )}
    </span>
  );
}

export function SourceItem({ source, index }: { source: string; index: number }) {
  const [expanded, setExpanded] = useState(false);
  const long = source.length > 130;
  const shown = !long || expanded ? source : `${source.slice(0, 130)}…`;
  return (
    <div className="flex items-start gap-2 rounded-lg border border-slate-200 bg-slate-50 px-2.5 py-2 text-[12px] leading-5 text-slate-600">
      <span className="mt-0.5 flex h-5 w-5 shrink-0 items-center justify-center rounded-full bg-white text-[10px] font-bold text-slate-700 ring-1 ring-slate-200">
        {index + 1}
      </span>
      <div className="min-w-0 flex-1" style={{ overflowWrap: "anywhere" }}>
        {shown}{" "}
        {long && (
          <button
            type="button"
            onClick={() => setExpanded((value) => !value)}
            className="font-semibold text-[var(--primary)] underline underline-offset-2"
          >
            {expanded ? "Show less" : "Show more"}
          </button>
        )}
      </div>
    </div>
  );
}

export function routeStyle(route?: string) {
  if (route === "greeting") return "bg-emerald-50 text-emerald-700 ring-emerald-200";
  if (route === "follow_up") return "bg-amber-50 text-amber-800 ring-amber-200";
  if (route === "needs_docs") return "bg-sky-50 text-sky-800 ring-sky-200";
  if (route === "cache") return "bg-emerald-50 text-emerald-700 ring-emerald-200";
  if (route === "blocked") return "bg-red-50 text-red-700 ring-red-200";
  if (route === "fallback") return "bg-amber-50 text-amber-800 ring-amber-200";
  return "bg-slate-100 text-slate-600 ring-slate-200";
}
