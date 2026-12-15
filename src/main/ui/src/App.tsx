import React, { useEffect, useMemo, useRef, useState } from "react";
import {
  Activity,
  ArrowUp,
  BookOpen,
  Check,
  ChevronDown,
  ClipboardCheck,
  Download,
  FileSpreadsheet,
  FileText,
  GraduationCap,
  Upload,
  Copy,
  Database,
  FlaskConical,
  Gauge,
  History,
  Layers,
  Play,
  RefreshCw,
  Rocket,
  ShieldCheck,
  Sparkles,
  Terminal,
  Trash2,
  X,
  Zap,
} from "lucide-react";
import { DAYS, DAY5_EXAMPLES, DAY6_EXAMPLES, OTHER_EXAMPLES, DOCKER_STEPS } from "./constants";
import type { AssignmentStatus, Day6Metrics, Day7Eval, DayId, Message, RubricCriterionUI } from "./types";
import {
  formatDay6Metrics,
  formatLatency,
  formatRate,
  formatTime,
  initialHistories,
  normalizeDay7,
  welcomeFor,
} from "./utils";
import { day6Badge, renderAnswer, routeStyle, SourceItem } from "./components/ChatParts";


function downloadBlob(blob: Blob, filename: string) {
  const url = URL.createObjectURL(blob);
  const a = document.createElement("a");
  a.href = url;
  a.download = filename;
  document.body.appendChild(a);
  a.click();
  a.remove();
  window.setTimeout(() => URL.revokeObjectURL(url), 2000);
}

function AssignmentPanel({ cleanBase }: { cleanBase: string }) {
  const [title, setTitle] = useState("");
  const [assignmentPrompt, setAssignmentPrompt] = useState("");
  const [questions, setQuestions] = useState("");
  const [wordLimit, setWordLimit] = useState("0");
  const [pageLimit, setPageLimit] = useState("0");
  const [targetScore, setTargetScore] = useState("0");
  const [targetTier, setTargetTier] = useState("Exceeds Expectation");
  const [collectionName, setCollectionName] = useState("day-6");
  const [maxIterations, setMaxIterations] = useState("3");
  const [outputFormat, setOutputFormat] = useState("docx");
  const [rubricJson, setRubricJson] = useState("");
  const [rubricImage, setRubricImage] = useState<File | null>(null);
  const [templateFile, setTemplateFile] = useState<File | null>(null);
  const [criteria, setCriteria] = useState<RubricCriterionUI[]>([]);
  const [templatePreview, setTemplatePreview] = useState<any>(null);
  const [jobId, setJobId] = useState("");
  const [effectiveFormat, setEffectiveFormat] = useState("docx");
  const [status, setStatus] = useState<AssignmentStatus | null>(null);
  const [draft, setDraft] = useState("");
  const [audit, setAudit] = useState("");
  const [busy, setBusy] = useState("");
  const [error, setError] = useState("");
  const [downloadFormat, setDownloadFormat] = useState("docx");
  const [copied, setCopied] = useState(false);

  const isExcelTemplate = !!templatePreview?.isExcel;
  const effectiveDownloadFormat = isExcelTemplate ? "xlsx" : downloadFormat;

  async function parseRubricImage() {
    if (!rubricImage) { setError("Choose a rubric screenshot (.png / .jpg) first."); return; }
    setBusy("rubric-image"); setError("");
    try {
      const fd = new FormData(); fd.append("file", rubricImage);
      const res = await fetch(`${cleanBase}/api/assignment/rubric-image`, { method: "POST", body: fd });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      setCriteria(Array.isArray(data?.criteria) ? data.criteria : []);
      if ((data?.criteria ?? []).length === 0) setError("Vision returned nothing. Paste the rubric JSON below instead.");
    } catch (e) { setError(e instanceof Error ? e.message : "Rubric image parse failed"); } finally { setBusy(""); }
  }

  async function parseRubricJson() {
    if (!rubricJson.trim()) { setError("Paste rubric JSON first."); return; }
    setBusy("rubric-json"); setError("");
    try {
      const res = await fetch(`${cleanBase}/api/assignment/rubric-json`, { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ rubricJson }) });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      setCriteria(Array.isArray(data?.criteria) ? data.criteria : []);
      if ((data?.criteria ?? []).length === 0) setError("No criteria parsed. Check the JSON shape: [{criterion_name, max_points, exceeds_criteria, meets_criteria, below_criteria}]");
    } catch (e) { setError(e instanceof Error ? e.message : "Rubric JSON parse failed"); } finally { setBusy(""); }
  }

  async function previewTemplate() {
    if (!templateFile) { setError("Choose a template file first (.docx / .md / .xlsx / .xls)."); return; }
    setBusy("template"); setError("");
    try {
      const fd = new FormData(); fd.append("file", templateFile);
      const res = await fetch(`${cleanBase}/api/assignment/template-preview`, { method: "POST", body: fd });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      setTemplatePreview(data);
      if (data?.isExcel) { setDownloadFormat("xlsx"); setEffectiveFormat("xlsx"); }
    } catch (e) { setError(e instanceof Error ? e.message : "Template preview failed"); } finally { setBusy(""); }
  }

  async function fetchStatus(id: string) {
    try {
      const res = await fetch(`${cleanBase}/api/assignment/status/${id}`);
      const data = await res.json().catch(() => ({}));
      if (res.ok) { setStatus(data as AssignmentStatus); if (data?.effectiveFormat) { setEffectiveFormat(data.effectiveFormat); setDownloadFormat(data.effectiveFormat); } return data as AssignmentStatus; }
    } catch { /* polling keeps going */ }
    return null;
  }

  useEffect(() => {
    if (!jobId) return;
    const active = status && !["DONE", "FAILED"].includes(status.status);
    if (!active && status) return;
    const t = window.setInterval(async () => {
      const s = await fetchStatus(jobId);
      if (s && ["DONE", "FAILED"].includes(s.status)) window.clearInterval(t);
    }, 3000);
    return () => window.clearInterval(t);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [jobId, status?.status]);

  async function startJob() {
    if (!assignmentPrompt.trim() && !questions.trim()) { setError("Paste the assignment prompt or add at least one question."); return; }
    setBusy("start"); setError(""); setDraft(""); setAudit(""); setStatus(null);
    try {
      const fd = new FormData();
      fd.append("assignmentPrompt", assignmentPrompt);
      fd.append("questions", questions);
      fd.append("wordLimit", wordLimit || "0");
      fd.append("pageLimit", pageLimit || "0");
      fd.append("targetScore", targetScore || "0");
      fd.append("targetTier", targetTier);
      fd.append("collectionName", collectionName || "day-6");
      fd.append("maxIterations", maxIterations || "3");
      fd.append("title", title);
      fd.append("outputFormat", outputFormat);
      fd.append("rubricJson", rubricJson);
      if (rubricImage) fd.append("rubricImage", rubricImage);
      if (templateFile) fd.append("templateFile", templateFile);
      const res = await fetch(`${cleanBase}/api/assignment/start`, { method: "POST", body: fd });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) throw new Error(data?.error ?? `HTTP ${res.status}`);
      setJobId(String(data.jobId ?? ""));
      setEffectiveFormat(String(data.effectiveFormat ?? outputFormat));
      setDownloadFormat(String(data.effectiveFormat ?? outputFormat));
      setStatus({ jobId: String(data.jobId ?? ""), status: "QUEUED", initialScore: 0, finalScore: 0, maxScore: 0, iterations: 0, error: "", effectiveFormat: String(data.effectiveFormat ?? outputFormat), hasDraft: false, hasAudit: false });
    } catch (e) { setError(e instanceof Error ? e.message : "Start failed"); } finally { setBusy(""); }
  }

  async function loadDraft() {
    if (!jobId) return;
    setBusy("draft"); setError("");
    try {
      const res = await fetch(`${cleanBase}/api/assignment/draft/${jobId}`);
      const data = await res.json().catch(() => ({}));
      if (!res.ok) throw new Error(data?.error ?? `HTTP ${res.status}`);
      setDraft(String(data.draft ?? ""));
    } catch (e) { setError(e instanceof Error ? e.message : "Draft load failed"); } finally { setBusy(""); }
  }

  async function loadAudit() {
    if (!jobId) return;
    setBusy("audit"); setError("");
    try {
      const res = await fetch(`${cleanBase}/api/assignment/audit/${jobId}`);
      const data = await res.json().catch(() => ({}));
      if (!res.ok) throw new Error(data?.error ?? `HTTP ${res.status}`);
      setAudit(String(data.auditReport ?? ""));
    } catch (e) { setError(e instanceof Error ? e.message : "Audit load failed"); } finally { setBusy(""); }
  }

  async function downloadFile(fmt: string) {
    if (!jobId) return;
    setBusy("download"); setError("");
    try {
      const useFmt = isExcelTemplate ? "xlsx" : fmt;
      const res = await fetch(`${cleanBase}/api/assignment/download/${jobId}?format=${useFmt}`);
      if (!res.ok) { const t = await res.text().catch(() => ""); throw new Error(t || `HTTP ${res.status}`); }
      const blob = await res.blob();
      const cd = res.headers.get("Content-Disposition") ?? "";
      const m = cd.match(/filename[^;=\n]*=((['"]).*?\2|[^;\n]*)/);
      const name = m ? m[1].replace(/['"]/g, "") : `assignment.${useFmt}`;
      downloadBlob(blob, name);
    } catch (e) { setError(e instanceof Error ? e.message : "Download failed"); } finally { setBusy(""); }
  }

  async function downloadAudit() {
    if (!jobId) return;
    setBusy("audit-dl"); setError("");
    try {
      const res = await fetch(`${cleanBase}/api/assignment/audit/${jobId}/download`);
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      downloadBlob(await res.blob(), `rubric_audit_${jobId}.md`);
    } catch (e) { setError(e instanceof Error ? e.message : "Audit download failed"); } finally { setBusy(""); }
  }

  function copyDraft() {
    const area = document.createElement("textarea"); area.value = draft; area.style.position = "fixed"; area.style.opacity = "0";
    document.body.appendChild(area); area.select();
    try { document.execCommand("copy"); setCopied(true); window.setTimeout(() => setCopied(false), 1800); } catch { setCopied(false); }
    document.body.removeChild(area);
  }

  const inputCls = "w-full rounded-lg border border-slate-300 bg-white px-3 py-2.5 text-sm text-slate-900 outline-none focus:border-[var(--primary)] focus:ring-2 focus:ring-teal-100";
  const labelCls = "block text-xs font-bold uppercase tracking-wider text-slate-500";

  return (
    <div className="min-h-0 flex-1 overflow-y-auto bg-[#f8fafc] px-3 py-5 thin-scroll sm:px-5 lg:px-8">
      <div className="mx-auto flex max-w-[1200px] flex-col gap-5">
        <section className="rounded-2xl border border-slate-200 bg-white p-5 shadow-sm">
          <h2 className="flex items-center gap-2 text-lg font-bold text-slate-900"><GraduationCap size={20} className="text-[var(--primary)]" /> Assignment — Rubric → Draft → Judge → Refine</h2>
          <p className="mt-1 text-sm leading-6 text-slate-600">Retrieves from your Chroma collection, drafts to the rubric + template, judges strictly against <strong>Exceeds Expectation</strong>, refines until it hits your target, then exports. <strong>Excel template → always Excel output.</strong></p>
          {error && <div className="mt-3 rounded-xl bg-red-50 px-4 py-3 text-sm leading-6 text-red-800" role="alert">{error}</div>}
        </section>

        <div className="grid items-start gap-5 lg:grid-cols-[430px_1fr]">
          {/* LEFT: form */}
          <div className="flex flex-col gap-5">
            <section className="rounded-2xl border border-slate-200 bg-white p-5 shadow-sm">
              <h3 className="flex items-center gap-2 text-base font-bold text-slate-900"><FileText size={18} className="text-[var(--primary)]" /> 1. Assignment</h3>
              <div className="mt-4 flex flex-col gap-3">
                <label><span className={labelCls}>Title (for file name)</span><input value={title} onChange={(e) => setTitle(e.target.value)} placeholder="e.g. ISB Leadership Assignment" className={`${inputCls} mt-1.5`} /></label>
                <label><span className={labelCls}>Assignment prompt</span><textarea value={assignmentPrompt} onChange={(e) => setAssignmentPrompt(e.target.value)} rows={6} placeholder="Paste the full assignment prompt here…" className={`${inputCls} mt-1.5 resize-y`} /></label>
                <label><span className={labelCls}>Questions — one per line (optional)</span><textarea value={questions} onChange={(e) => setQuestions(e.target.value)} rows={3} placeholder={"Q1 …\nQ2 …"} className={`${inputCls} mt-1.5 resize-y`} /></label>
                <div className="grid grid-cols-2 gap-3">
                  <label><span className={labelCls}>Word limit (0 = none)</span><input type="number" value={wordLimit} onChange={(e) => setWordLimit(e.target.value)} className={`${inputCls} mt-1.5`} /></label>
                  <label><span className={labelCls}>Page limit (0 = none)</span><input type="number" value={pageLimit} onChange={(e) => setPageLimit(e.target.value)} className={`${inputCls} mt-1.5`} /></label>
                  <label><span className={labelCls}>Target score (0 = max)</span><input type="number" step="0.5" value={targetScore} onChange={(e) => setTargetScore(e.target.value)} className={`${inputCls} mt-1.5`} /></label>
                  <label><span className={labelCls}>Target tier</span><select value={targetTier} onChange={(e) => setTargetTier(e.target.value)} className={`${inputCls} mt-1.5`}><option>Exceeds Expectation</option><option>Meets Expectation</option></select></label>
                  <label><span className={labelCls}>Collection</span><input value={collectionName} onChange={(e) => setCollectionName(e.target.value)} className={`${inputCls} mt-1.5`} /></label>
                  <label><span className={labelCls}>Max refine iterations</span><input type="number" min={1} max={5} value={maxIterations} onChange={(e) => setMaxIterations(e.target.value)} className={`${inputCls} mt-1.5`} /></label>
                </div>
                <label><span className={labelCls}>Output format</span>
                  <select value={outputFormat} onChange={(e) => { setOutputFormat(e.target.value); setDownloadFormat(e.target.value); }} className={`${inputCls} mt-1.5`} disabled={isExcelTemplate}>
                    <option value="docx">DOCX — Word</option><option value="pdf">PDF</option><option value="md">Markdown (.md)</option><option value="xlsx">Excel (.xlsx)</option>
                  </select>
                  {isExcelTemplate && <span className="mt-1 block text-xs font-semibold text-amber-700">Excel template detected — output is forced to .xlsx.</span>}
                </label>
              </div>
            </section>

            <section className="rounded-2xl border border-slate-200 bg-white p-5 shadow-sm">
              <h3 className="flex items-center gap-2 text-base font-bold text-slate-900"><ClipboardCheck size={18} className="text-[var(--primary)]" /> 2. Rubric</h3>
              <div className="mt-4 flex flex-col gap-3">
                <label><span className={labelCls}>Rubric screenshot (.png / .jpg)</span><input type="file" accept="image/png,image/jpeg,image/jpg" onChange={(e) => setRubricImage(e.target.files?.[0] ?? null)} className="mt-1.5 w-full text-sm text-slate-700" /></label>
                <button type="button" onClick={parseRubricImage} disabled={busy === "rubric-image" || !rubricImage} className="flex items-center justify-center gap-2 rounded-xl bg-slate-900 px-4 py-2.5 text-sm font-semibold text-white hover:bg-slate-700 disabled:opacity-60"><Upload size={16} /> {busy === "rubric-image" ? "Reading rubric…" : "Parse Rubric Image"}</button>
                <div className="flex items-center gap-2 text-xs font-bold uppercase tracking-wider text-slate-400"><span className="h-px flex-1 bg-slate-200" /> or paste JSON <span className="h-px flex-1 bg-slate-200" /></div>
                <textarea value={rubricJson} onChange={(e) => setRubricJson(e.target.value)} rows={4} placeholder='[{"criterion_name":"…","max_points":5,"exceeds_criteria":"…","meets_criteria":"…","below_criteria":"…"}]' className={`${inputCls} resize-y font-mono text-xs`} />
                <button type="button" onClick={parseRubricJson} disabled={busy === "rubric-json" || !rubricJson.trim()} className="rounded-xl border border-slate-300 px-4 py-2.5 text-sm font-semibold text-slate-700 hover:bg-slate-50 disabled:opacity-60">{busy === "rubric-json" ? "Parsing…" : "Parse Rubric JSON"}</button>
                {criteria.length > 0 && (
                  <div className="overflow-x-auto rounded-xl border border-slate-200">
                    <table className="w-full min-w-[360px] border-collapse text-left text-xs"><thead><tr className="bg-slate-50 text-slate-500"><th className="px-2 py-2">Criterion</th><th className="px-2 py-2">Max</th><th className="px-2 py-2">Exceeds</th></tr></thead>
                      <tbody>{criteria.map((c, i) => (<tr key={i} className="border-t border-slate-100"><td className="px-2 py-2 font-semibold text-slate-800">{c.criterionName}</td><td className="px-2 py-2">{c.maxPoints}</td><td className="px-2 py-2 text-slate-600">{c.exceedsCriteria}</td></tr>))}</tbody></table>
                  </div>
                )}
              </div>
            </section>

            <section className="rounded-2xl border border-slate-200 bg-white p-5 shadow-sm">
              <h3 className="flex items-center gap-2 text-base font-bold text-slate-900"><FileSpreadsheet size={18} className="text-[var(--primary)]" /> 3. Template (optional)</h3>
              <div className="mt-4 flex flex-col gap-3">
                <label><span className={labelCls}>Template file — .docx / .md / .xlsx / .xls</span><input type="file" accept=".docx,.md,.markdown,.txt,.xlsx,.xls" onChange={(e) => setTemplateFile(e.target.files?.[0] ?? null)} className="mt-1.5 w-full text-sm text-slate-700" /></label>
                <button type="button" onClick={previewTemplate} disabled={busy === "template" || !templateFile} className="rounded-xl border border-slate-300 px-4 py-2.5 text-sm font-semibold text-slate-700 hover:bg-slate-50 disabled:opacity-60">{busy === "template" ? "Reading template…" : "Preview Template"}</button>
                {templatePreview && (
                  <div className="rounded-xl bg-slate-50 px-3 py-3 text-xs leading-5 text-slate-700">
                    <p><strong>Type:</strong> {String(templatePreview.fileType ?? "")} {templatePreview.isExcel ? "— output will be .xlsx" : ""}</p>
                    {(templatePreview.headings ?? []).length > 0 && <p className="mt-1"><strong>Headings / Sheets:</strong> {(templatePreview.headings as string[]).join(" · ")}</p>}
                    {(templatePreview.placeholders ?? []).length > 0 && <p className="mt-1"><strong>Placeholders:</strong> {(templatePreview.placeholders as string[]).join(", ")}</p>}
                    {(templatePreview.tableHeaders ?? []).length > 0 && <p className="mt-1"><strong>Tables:</strong> {(templatePreview.tableHeaders as string[]).join(" | ")}</p>}
                  </div>
                )}
                <p className="text-xs leading-5 text-slate-500">Word/MD template → you choose DOCX / PDF / MD / XLSX. Excel template → output is always Excel, placeholders like {"{{Executive Summary}}"} are filled from the draft.</p>
              </div>
            </section>

            <button type="button" onClick={startJob} disabled={busy === "start"} className="flex w-full items-center justify-center gap-2 rounded-xl bg-[var(--primary)] px-5 py-4 text-base font-bold text-white shadow-sm hover:bg-[var(--primary-strong)] disabled:opacity-60">
              <GraduationCap size={19} /> {busy === "start" ? "Starting…" : "Generate Assignment"}
            </button>
            <p className="text-center text-xs text-slate-500">Calls POST {cleanBase}/api/assignment/start — then polls status every 3s.</p>
          </div>

          {/* RIGHT: status + outputs */}
          <div className="flex flex-col gap-5">
            <section className="rounded-2xl border border-slate-200 bg-white p-5 shadow-sm">
              <h3 className="text-base font-bold text-slate-900">Status</h3>
              {!jobId && <p className="mt-2 text-sm text-slate-600">No job yet. Fill the form on the left and press Generate Assignment.</p>}
              {jobId && (
                <div className="mt-3 flex flex-col gap-3">
                  <p className="text-xs text-slate-500">Job ID: <span className="font-mono font-bold text-slate-800">{jobId}</span> · Effective format: <strong>{effectiveFormat.toUpperCase()}</strong></p>
                  {status && (
                    <div className="flex flex-wrap items-center gap-2">
                      <span className={`rounded-full px-3 py-1 text-xs font-bold ${status.status === "DONE" ? "bg-emerald-50 text-emerald-700 ring-1 ring-emerald-200" : status.status === "FAILED" ? "bg-red-50 text-red-700 ring-1 ring-red-200" : "bg-amber-50 text-amber-800 ring-1 ring-amber-200"}`}>{status.status}</span>
                      <span className="text-sm text-slate-700">Score: <strong>{status.finalScore} / {status.maxScore}</strong> {status.initialScore > 0 && <span className="text-slate-500">(started {status.initialScore})</span>}</span>
                      <span className="text-sm text-slate-700">Refines: <strong>{status.iterations}</strong></span>
                    </div>
                  )}
                  {status?.error && <div className="rounded-xl bg-red-50 px-4 py-3 text-sm leading-6 text-red-800">{status.error}</div>}
                  {status && !["DONE", "FAILED"].includes(status.status) && <p className="flex items-center gap-2 text-sm text-slate-600"><span className="thinking-dot" /><span className="thinking-dot" /><span className="thinking-dot" /> Working — polling status…</p>}
                  <div className="flex flex-wrap gap-2">
                    <button type="button" onClick={() => fetchStatus(jobId)} className="rounded-lg border border-slate-300 px-3 py-2 text-sm font-semibold text-slate-700 hover:bg-slate-50">Refresh status</button>
                    <button type="button" onClick={loadDraft} disabled={!status?.hasDraft && status?.status !== "DONE" || busy === "draft"} className="rounded-lg border border-slate-300 px-3 py-2 text-sm font-semibold text-slate-700 hover:bg-slate-50 disabled:opacity-60">{busy === "draft" ? "Loading…" : "Load Draft"}</button>
                    <button type="button" onClick={loadAudit} disabled={!status?.hasAudit && status?.status !== "DONE" || busy === "audit"} className="rounded-lg border border-slate-300 px-3 py-2 text-sm font-semibold text-slate-700 hover:bg-slate-50 disabled:opacity-60">{busy === "audit" ? "Loading…" : "Load Audit"}</button>
                  </div>
                  {status?.status === "DONE" && (
                    <div className="flex flex-wrap items-center gap-2 rounded-xl bg-emerald-50 p-3">
                      <label className="text-xs font-bold uppercase tracking-wider text-emerald-800">Download as</label>
                      <select value={effectiveDownloadFormat} onChange={(e) => setDownloadFormat(e.target.value)} disabled={isExcelTemplate} className="rounded-lg border border-emerald-200 bg-white px-2 py-2 text-sm font-semibold text-slate-800">
                        <option value="docx">DOCX</option><option value="pdf">PDF</option><option value="md">Markdown</option><option value="xlsx">Excel</option>
                      </select>
                      <button type="button" onClick={() => downloadFile(effectiveDownloadFormat)} disabled={busy === "download"} className="flex items-center gap-1.5 rounded-lg bg-[var(--primary)] px-4 py-2 text-sm font-semibold text-white hover:bg-[var(--primary-strong)] disabled:opacity-60"><Download size={16} /> {busy === "download" ? "Downloading…" : `Download .${effectiveDownloadFormat}`}</button>
                      <button type="button" onClick={downloadAudit} disabled={busy === "audit-dl"} className="rounded-lg border border-emerald-200 bg-white px-3 py-2 text-sm font-semibold text-slate-700 hover:bg-slate-50 disabled:opacity-60">Audit .md</button>
                      {isExcelTemplate && <span className="text-xs font-semibold text-amber-700">Excel template — download is .xlsx only.</span>}
                    </div>
                  )}
                </div>
              )}
            </section>

            {draft && (
              <section className="rounded-2xl border border-slate-200 bg-white p-5 shadow-sm">
                <div className="flex items-center justify-between gap-2"><h3 className="text-base font-bold text-slate-900">Draft preview</h3><button type="button" onClick={copyDraft} className="rounded-lg border border-slate-300 px-3 py-1.5 text-xs font-semibold text-slate-700 hover:bg-slate-50">{copied ? "Copied!" : "Copy"}</button></div>
                <pre className="mt-3 max-h-[520px] overflow-auto whitespace-pre-wrap rounded-xl bg-slate-950 p-4 font-mono text-xs leading-5 text-slate-100 thin-scroll">{draft}</pre>
              </section>
            )}
            {audit && (
              <section className="rounded-2xl border border-slate-200 bg-white p-5 shadow-sm">
                <h3 className="text-base font-bold text-slate-900">Rubric audit report</h3>
                <pre className="mt-3 max-h-[420px] overflow-auto whitespace-pre-wrap rounded-xl bg-slate-50 p-4 font-mono text-xs leading-5 text-slate-800 thin-scroll">{audit}</pre>
              </section>
            )}
          </div>
        </div>
      </div>
    </div>
  );
}

export default function App() {
  const [baseUrl, setBaseUrl] = useState("http://localhost:8080");
  const [health, setHealth] = useState<"unknown" | "checking" | "up" | "down">("unknown");
  const [healthService, setHealthService] = useState("");
  const [selectedDay, setSelectedDay] = useState<DayId>(5);
  const [view, setView] = useState<"chat" | "assignment">("chat");
  const [histories, setHistories] = useState<Record<DayId, Message[]>>(initialHistories);
  const [input, setInput] = useState("");
  const [loading, setLoading] = useState(false);
  const [copiedId, setCopiedId] = useState<string | null>(null);
  const [copiedCode, setCopiedCode] = useState<string | null>(null);
  const [evalOpen, setEvalOpen] = useState(false);
  const [evalLoading, setEvalLoading] = useState(false);
  const [evalError, setEvalError] = useState("");
  const [evalResult, setEvalResult] = useState<unknown>(null);
  const [metricsOpen, setMetricsOpen] = useState(false);
  const [metricsLoading, setMetricsLoading] = useState(false);
  const [metricsError, setMetricsError] = useState("");
  const [metricsResult, setMetricsResult] = useState<Day6Metrics | null>(null);
  const [day7Loading, setDay7Loading] = useState(false);
  const [day7Error, setDay7Error] = useState("");
  const [day7Result, setDay7Result] = useState<Day7Eval | null>(null);
  const [notice, setNotice] = useState("");
  const listRef = useRef<HTMLDivElement | null>(null);
  const textareaRef = useRef<HTMLTextAreaElement | null>(null);

  const activeDay = useMemo(() => DAYS.find((d) => d.id === selectedDay)!, [selectedDay]);
  const messages = histories[selectedDay] ?? [];
  const examples = selectedDay === 5 ? DAY5_EXAMPLES : selectedDay === 6 ? DAY6_EXAMPLES : selectedDay === 7 ? [] : OTHER_EXAMPLES;
  const cleanBase = baseUrl.trim().replace(/\/+$/, "");
  const canSend = input.trim().length > 0 && !loading;

  useEffect(() => {
    if (listRef.current) listRef.current.scrollTop = listRef.current.scrollHeight;
  }, [messages, loading, selectedDay]);

  useEffect(() => {
    let alive = true;
    const run = async () => {
      setHealth("checking");
      try {
        const res = await fetch(`${cleanBase}/health`);
        const data = await res.json().catch(() => ({}));
        if (!alive) return;
        if (res.ok && data?.status === "UP") {
          setHealth("up");
          setHealthService(String(data.service ?? ""));
        } else {
          setHealth("down");
          setHealthService("");
        }
      } catch {
        if (alive) {
          setHealth("down");
          setHealthService("");
        }
      }
    };
    run();
    return () => {
      alive = false;
    };
    // Only check once on first load; manual Check handles later changes.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  async function checkHealth() {
    if (!cleanBase) {
      setHealth("down");
      setNotice("Enter a backend URL first.");
      return;
    }
    setHealth("checking");
    setNotice("");
    try {
      const res = await fetch(`${cleanBase}/health`);
      const data = await res.json().catch(() => ({}));
      if (res.ok && data?.status === "UP") {
        setHealth("up");
        setHealthService(String(data.service ?? ""));
        setNotice("Backend is UP.");
      } else {
        setHealth("down");
        setHealthService("");
        setNotice("Health did not return UP. Check the URL and whether Spring is running.");
      }
    } catch {
      setHealth("down");
      setHealthService("");
      setNotice("Could not reach the backend.");
    }
  }

  function copyMessage(message: Message) {
    const area = document.createElement("textarea");
    area.value = message.text;
    area.style.position = "fixed";
    area.style.opacity = "0";
    document.body.appendChild(area);
    area.select();
    try {
      document.execCommand("copy");
      setCopiedId(message.id);
      window.setTimeout(() => setCopiedId((current) => (current === message.id ? null : current)), 1800);
    } catch {
      setCopiedId(null);
    }
    document.body.removeChild(area);
  }

  function copyCode(text: string) {
    const area = document.createElement("textarea");
    area.value = text;
    area.style.position = "fixed";
    area.style.opacity = "0";
    document.body.appendChild(area);
    area.select();
    try {
      document.execCommand("copy");
      setCopiedCode(text);
      window.setTimeout(() => setCopiedCode((current) => (current === text ? null : current)), 1800);
    } catch {
      setCopiedCode(null);
    }
    document.body.removeChild(area);
  }

  async function sendQuestion(raw?: string) {
    const question = (raw ?? input).trim();
    if (!question || loading) return;
    const userMessage: Message = { id: `u-${Date.now()}`, role: "user", text: question, timestamp: Date.now() };
    setHistories((prev) => ({ ...prev, [selectedDay]: [...(prev[selectedDay] ?? []), userMessage] }));
    setInput("");
    setLoading(true);
    setNotice("");
    try {
      const res = await fetch(`${cleanBase}/day${selectedDay}/ask`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ question }),
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      const assistant: Message = {
        id: `a-${Date.now()}`,
        role: "assistant",
        text: String(data?.answer ?? "No answer returned."),
        timestamp: Date.now(),
        route: typeof data?.route === "string" ? data.route : "needs_docs",
        attempts: typeof data?.attempts === "number" ? data.attempts : 1,
        relevantCount: typeof data?.relevantCount === "number" ? data.relevantCount : 0,
        sources: Array.isArray(data?.sources) ? data.sources.map(String) : [],
        status: typeof data?.status === "string" ? data.status : undefined,
        cacheHit:
          data?.cacheHit === true ||
          data?.cache_hit === true ||
          data?.cached === true ||
          data?.cache?.hit === true ||
          data?.cacheHit === "HIT" ||
          data?.cache_hit === "HIT" ||
          data?.cache === "HIT",
      };
      setHistories((prev) => ({ ...prev, [selectedDay]: [...(prev[selectedDay] ?? []), assistant] }));
    } catch (e) {
      const detail = e instanceof Error ? e.message : "Request failed";
      const errorMessage: Message = {
        id: `e-${Date.now()}`,
        role: "assistant",
        text: `Could not reach the ${activeDay.title} service (${detail}).\n\n1) Is Spring running? Run: mvn spring-boot:run\n2) Is Chroma 1.x running on 8000?\n3) CORS blocked? Add CorsConfig.java (allowedOriginPatterns "*") and restart Spring.`,
        timestamp: Date.now(),
        isError: true,
        route: "needs_docs",
        attempts: 0,
        relevantCount: 0,
        sources: [],
      };
      setHistories((prev) => ({ ...prev, [selectedDay]: [...(prev[selectedDay] ?? []), errorMessage] }));
    } finally {
      setLoading(false);
      textareaRef.current?.focus();
    }
  }

  async function runEval() {
    setEvalOpen(true);
    setEvalLoading(true);
    setEvalError("");
    setEvalResult(null);
    try {
      const res = await fetch(`${cleanBase}/eval`, { method: "POST", headers: { "Content-Type": "application/json" }, body: "{}" });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      setEvalResult(data);
    } catch (e) {
      setEvalError(e instanceof Error ? e.message : "Eval request failed");
    } finally {
      setEvalLoading(false);
    }
  }

  async function runDay7Eval() {
    setDay7Loading(true);
    setDay7Error("");
    setDay7Result(null);
    try {
      const res = await fetch(`${cleanBase}/day7/eval`);
      const data = await res.json().catch(() => ({}));
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      setDay7Result(normalizeDay7(data));
    } catch (e) {
      setDay7Error(e instanceof Error ? e.message : "Final eval request failed");
    } finally {
      setDay7Loading(false);
    }
  }

  async function fetchMetrics() {
    setMetricsOpen(true);
    setMetricsLoading(true);
    setMetricsError("");
    setMetricsResult(null);
    try {
      const res = await fetch(`${cleanBase}/day6/metrics`);
      const data = await res.json().catch(() => ({}));
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      const normalized: Day6Metrics = {
        total_requests: typeof data?.total_requests === "number" ? data.total_requests : typeof data?.totalRequests === "number" ? data.totalRequests : 0,
        cache_hits: typeof data?.cache_hits === "number" ? data.cache_hits : typeof data?.cacheHits === "number" ? data.cacheHits : 0,
        cache_misses: typeof data?.cache_misses === "number" ? data.cache_misses : typeof data?.cacheMisses === "number" ? data.cacheMisses : 0,
        cache_hit_rate: typeof data?.cache_hit_rate === "number" ? data.cache_hit_rate : typeof data?.cacheHitRate === "number" ? data.cacheHitRate : 0,
        guardrail_blocks: typeof data?.guardrail_blocks === "number" ? data.guardrail_blocks : typeof data?.guardrailBlocks === "number" ? data.guardrailBlocks : 0,
        fallback_count: typeof data?.fallback_count === "number" ? data.fallback_count : typeof data?.fallbackCount === "number" ? data.fallbackCount : 0,
        errors: typeof data?.errors === "number" ? data.errors : 0,
        avg_latency_sec: typeof data?.avg_latency_sec === "number" ? data.avg_latency_sec : typeof data?.avgLatencySec === "number" ? data.avgLatencySec : 0,
        total_tokens_est: typeof data?.total_tokens_est === "number" ? data.total_tokens_est : typeof data?.totalTokensEst === "number" ? data.totalTokensEst : 0,
        cache_size: typeof data?.cache_size === "number" ? data.cache_size : typeof data?.cacheSize === "number" ? data.cacheSize : 0,
      };
      setMetricsResult(normalized);
    } catch (e) {
      setMetricsError(e instanceof Error ? e.message : "Metrics request failed");
    } finally {
      setMetricsLoading(false);
    }
  }

  function clearChat() {
    setHistories((prev) => ({ ...prev, [selectedDay]: [welcomeFor(selectedDay)] }));
    setNotice(`Cleared ${activeDay.title} chat.`);
  }

  function selectDay(day: DayId) {
    setSelectedDay(day);
    setView("chat");
    setNotice("");
  }

  return (
    <div
      data-safe-area-inset-root
      style={{ boxSizing: "border-box", paddingTop: "var(--safe-area-inset-top)" }}
      className="flex h-[100dvh] flex-col overflow-x-clip bg-[var(--surface)] text-[var(--text)]"
    >
      <header
        data-safe-area-sticky-top
        style={{ top: "var(--safe-area-inset-top)" }}
        className="sticky z-20 shrink-0 border-b border-slate-200 bg-white"
      >
        <div className="mx-auto flex w-full max-w-[1500px] flex-col gap-3 px-3 py-3 sm:px-5 lg:flex-row lg:items-center lg:justify-between">
          <div className="min-w-0">
            <p className="text-[11px] font-bold uppercase tracking-[0.18em] text-[var(--primary)]">ISB RAG Chat</p>
            <h1 className="mt-0.5 truncate text-xl font-bold leading-tight text-slate-900 sm:text-2xl">
              {view === "assignment" ? "Assignment · Rubric → Draft → Judge → Refine" : `${activeDay.title} · ${activeDay.short}`}
            </h1>
            <p className="mt-0.5 text-xs text-slate-500 sm:text-[13px]">{view === "assignment" ? "Assignment pipeline • Same Chroma collection • DOCX / PDF / MD / XLSX" : "Java Spring AI • Nemotron Embed + Chroma • Day 1–7"}</p>
          </div>

          <div className="flex flex-col gap-2 lg:items-end">
            <div className="flex flex-col gap-2 sm:flex-row sm:items-center">
              <label className="flex min-w-0 flex-1 items-center gap-2 sm:w-[300px]">
                <span className="sr-only">Backend URL</span>
                <input
                  value={baseUrl}
                  onChange={(e) => {
                    setBaseUrl(e.target.value);
                    setHealth("unknown");
                    setNotice("");
                  }}
                  className="h-10 min-w-0 flex-1 rounded-lg border border-slate-300 bg-white px-3 text-sm text-slate-800 outline-none focus:border-[var(--primary)] focus:ring-2 focus:ring-teal-100"
                />
              </label>
              <div className="flex items-center gap-2">
                <button
                  type="button"
                  onClick={checkHealth}
                  disabled={health === "checking"}
                  className="flex h-10 items-center gap-2 rounded-lg border border-slate-300 bg-white px-3 text-sm font-semibold text-slate-700 hover:bg-slate-50 disabled:opacity-60"
                >
                  <span
                    aria-label={health === "up" ? "Backend up" : health === "down" ? "Backend unreachable" : "Backend status unknown"}
                    className={`h-2.5 w-2.5 rounded-full ${health === "up" ? "bg-emerald-500" : health === "down" ? "bg-red-500" : health === "checking" ? "bg-amber-400" : "bg-slate-300"}`}
                  />
                  {health === "checking" ? "Checking…" : "Check"}
                </button>
                {view === "chat" && (
                <button
                  type="button"
                  onClick={clearChat}
                  className="flex h-10 items-center gap-1.5 rounded-lg border border-slate-300 bg-white px-3 text-sm font-semibold text-slate-700 hover:bg-slate-50"
                >
                  <Trash2 size={16} /> Clear Chat
                </button>
                )}
                {view === "chat" && selectedDay === 6 && (
                  <button
                    type="button"
                    onClick={fetchMetrics}
                    disabled={metricsLoading}
                    className="flex h-10 items-center gap-1.5 rounded-lg bg-slate-900 px-3 text-sm font-semibold text-white hover:bg-slate-700 disabled:opacity-60"
                  >
                    <Gauge size={16} /> {metricsLoading ? "Loading…" : "Metrics"}
                  </button>
                )}
                <button
                  type="button"
                  onClick={runEval}
                  className="flex h-10 items-center gap-1.5 rounded-lg bg-[var(--primary)] px-3 text-sm font-semibold text-white hover:bg-[var(--primary-strong)]"
                >
                  <FlaskConical size={16} /> Run Eval
                </button>
              </div>
            </div>
            <div className="flex min-h-[18px] flex-wrap items-center gap-x-2 gap-y-1 text-xs text-slate-500" aria-live="polite">
              <span className="font-medium text-slate-700">
                {health === "up" ? "Backend UP" : health === "down" ? "Backend unreachable" : health === "checking" ? "Checking backend…" : "Backend status unknown"}
              </span>
              {healthService && <span>• {healthService}</span>}
              {notice && <span className="text-slate-600">• {notice}</span>}
            </div>
          </div>
        </div>
      </header>

      <div className="mx-auto flex min-h-0 w-full max-w-[1500px] flex-1 flex-col lg:flex-row">
        <aside className="hidden w-[330px] shrink-0 overflow-y-auto border-r border-slate-800 bg-[var(--sidebar)] p-4 text-white thin-scroll lg:block xl:w-[360px]">
          <div className="flex items-center justify-between px-1 pb-3">
            <p className="text-xs font-bold uppercase tracking-[0.16em] text-slate-400">Choose a day</p>
            <Activity size={16} className="text-slate-400" />
          </div>
          <button
            type="button"
            onClick={() => setView("assignment")}
            aria-pressed={view === "assignment"}
            className={`mb-3 w-full rounded-2xl border p-4 text-left transition ${view === "assignment" ? "border-teal-300 bg-white text-slate-900 shadow-lg" : "border-slate-700 bg-[var(--sidebar-2)] text-white hover:border-slate-500"}`}
          >
            <div className="flex items-center gap-2 text-sm font-bold">
              <span className={`flex h-8 w-8 items-center justify-center rounded-lg ${view === "assignment" ? "bg-[var(--primary-soft)]" : "bg-slate-700"}`}><GraduationCap size={18} /></span>
              Assignment · Generate
            </div>
            <p className={`mt-3 text-[13px] leading-5 ${view === "assignment" ? "text-slate-600" : "text-slate-300"}`}>
              Rubric screenshot + template → draft, judge, refine. DOCX / PDF / MD, Excel template → Excel output.
            </p>
          </button>
          <div className="space-y-3">
            {DAYS.map((day) => {
              const active = day.id === selectedDay;
              const count = histories[day.id]?.length ?? 0;
              return (
                <button
                  key={day.id}
                  type="button"
                  onClick={() => selectDay(day.id)}
                  aria-pressed={active}
                  className={`w-full rounded-2xl border p-4 text-left transition ${active ? "border-teal-300 bg-white text-slate-900 shadow-lg" : "border-slate-700 bg-[var(--sidebar-2)] text-white hover:border-slate-500"}`}
                >
                  <div className="flex items-center justify-between gap-2">
                    <span className={`flex items-center gap-2 text-sm font-bold ${active ? "text-[var(--primary-strong)]" : "text-white"}`}>
                      <span className={`flex h-8 w-8 items-center justify-center rounded-lg ${active ? "bg-[var(--primary-soft)]" : "bg-slate-700"}`}>{day.icon}</span>
                      {day.title} · {day.short}
                    </span>
                    <span className={`text-[11px] font-medium ${active ? "text-slate-500" : "text-slate-400"}`}>{count} messages</span>
                  </div>
                  <p className={`mt-3 text-[13px] leading-5 ${active ? "text-slate-600" : "text-slate-300"}`} style={{ overflowWrap: "anywhere" }}>
                    {day.description}
                  </p>
                </button>
              );
            })}
          </div>
          <div className="mt-5 rounded-2xl border border-slate-700 bg-slate-900 p-4">
            <p className="flex items-center gap-2 text-sm font-bold"><Database size={16} className="text-teal-300" /> Current pipeline</p>
            <p className="mt-2 text-[13px] leading-5 text-slate-300" style={{ overflowWrap: "anywhere" }}>{activeDay.detail}</p>
            <p className="mt-3 text-xs leading-5 text-slate-400">Each day keeps its own conversation. Switching days does not erase another day.</p>
          </div>
        </aside>

        <main className="flex min-h-0 min-w-0 flex-1 flex-col bg-white">
          <div className="flex gap-2 border-b border-slate-200 bg-white px-3 py-3 sm:px-5 lg:hidden">
            <button type="button" onClick={() => setView("chat")} className={`flex-1 rounded-lg px-3 py-2.5 text-sm font-bold ${view === "chat" ? "bg-slate-900 text-white" : "border border-slate-300 text-slate-700"}`}>Chat · Day {selectedDay}</button>
            <button type="button" onClick={() => setView("assignment")} className={`flex-1 rounded-lg px-3 py-2.5 text-sm font-bold ${view === "assignment" ? "bg-[var(--primary)] text-white" : "border border-slate-300 text-slate-700"}`}>Assignment</button>
          </div>
          <div className="shrink-0 border-b border-slate-200 bg-white px-3 py-3 sm:px-5 lg:hidden">
            <label className="block text-xs font-bold uppercase tracking-wider text-slate-500" htmlFor="day-select">Day</label>
            <div className="relative mt-1.5">
              <select
                id="day-select"
                value={selectedDay}
                onChange={(e) => selectDay(Number(e.target.value) as DayId)}
                className="h-11 w-full appearance-none rounded-lg border border-slate-300 bg-white px-3 pr-9 text-sm font-semibold text-slate-800 outline-none focus:border-[var(--primary)]"
              >
                {DAYS.map((day) => (
                  <option key={day.id} value={day.id}>{day.title} · {day.short}</option>
                ))}
              </select>
              <ChevronDown size={18} className="pointer-events-none absolute right-3 top-1/2 -translate-y-1/2 text-slate-500" />
            </div>
            <p className="mt-2 text-xs leading-5 text-slate-500" style={{ overflowWrap: "anywhere" }}>{activeDay.description}</p>
          </div>

          {view === "assignment" ? (
            <AssignmentPanel cleanBase={cleanBase} />
          ) : selectedDay === 7 ? (
            <div className="min-h-0 flex-1 overflow-y-auto bg-[#f8fafc] px-3 py-5 thin-scroll sm:px-5 lg:px-8">
              <div className="mx-auto flex max-w-[860px] flex-col gap-5">
                <section className="rounded-2xl border border-slate-200 bg-white p-5 shadow-sm">
                  <h2 className="flex items-center gap-2 text-lg font-bold text-slate-900"><Rocket size={20} className="text-[var(--primary)]" /> Deployment + Final Eval</h2>
                  <p className="mt-2 text-[15px] leading-7 text-slate-700" style={{ overflowWrap: "anywhere" }}>
                    Day 7 is <strong>docker compose up</strong> — no new ask logic. One command runs the whole stack for Day 1–6, with the production config. Start the stack, check health, then run the final eval below to check Day 1–6 together.
                  </p>
                  <button
                    type="button"
                    onClick={runDay7Eval}
                    disabled={day7Loading}
                    className="mt-4 flex w-full items-center justify-center gap-2 rounded-xl bg-[var(--primary)] px-5 py-4 text-base font-bold text-white shadow-sm hover:bg-[var(--primary-strong)] disabled:opacity-60 sm:w-auto sm:min-w-[320px]"
                  >
                    <Play size={19} /> {day7Loading ? "Running final eval…" : "Run Final Eval (Day 1-6)"}
                  </button>
                  <p className="mt-2 text-xs text-slate-500">Calls GET {cleanBase}/day7/eval</p>
                  {day7Error && (
                    <div className="mt-4 rounded-xl bg-red-50 px-4 py-3 text-sm leading-6 text-red-800" role="alert">
                      Final eval failed: {day7Error}. Check that the backend is running and the backend URL is correct.
                    </div>
                  )}
                  {day7Loading && <p className="mt-4 text-sm text-slate-600">Running final eval…</p>}
                </section>

                {day7Result && (
                  <>
                    <section className="rounded-2xl border border-slate-200 bg-white p-5 shadow-sm" aria-label="Final eval summary">
                      <h2 className="text-base font-bold text-slate-900">Summary</h2>
                      {day7Result.summary.length === 0 ? (
                        <p className="mt-3 text-sm text-slate-600">No summary returned.</p>
                      ) : (
                        <div className="mt-3 overflow-x-auto">
                          <table className="w-full min-w-[420px] border-collapse text-left text-sm">
                            <thead>
                              <tr className="border-b border-slate-200 text-xs font-bold uppercase tracking-wider text-slate-500">
                                <th className="px-2 py-2">Day</th>
                                <th className="px-2 py-2">Score (pass/total)</th>
                                <th className="px-2 py-2">Avg Latency</th>
                              </tr>
                            </thead>
                            <tbody>
                              {day7Result.summary.map((row) => (
                                <tr key={row.day} className="border-b border-slate-100 last:border-0">
                                  <td className="px-2 py-2.5 font-semibold text-slate-900" style={{ overflowWrap: "anywhere" }}>{row.day}</td>
                                  <td className="px-2 py-2.5 text-slate-700">{row.passed}/{row.total}</td>
                                  <td className="px-2 py-2.5 text-slate-700">{formatLatency(row.avgLatency)}</td>
                                </tr>
                              ))}
                            </tbody>
                          </table>
                        </div>
                      )}
                    </section>

                    <section className="rounded-2xl border border-slate-200 bg-white p-5 shadow-sm" aria-label="Detailed final eval results">
                      <h2 className="text-base font-bold text-slate-900">Detailed results</h2>
                      {day7Result.details.length === 0 ? (
                        <p className="mt-3 text-sm text-slate-600">No detailed results returned.</p>
                      ) : (
                        <ul className="mt-3 space-y-2">
                          {day7Result.details.map((detail, idx) => (
                            <li key={`${detail.day}-${idx}`} className="flex flex-wrap items-center gap-2 rounded-xl border border-slate-200 bg-slate-50 px-3 py-2.5 text-sm">
                              <span className="font-bold text-slate-900">{detail.day}</span>
                              <span className="min-w-0 flex-1 text-slate-700" style={{ overflowWrap: "anywhere" }}>{detail.question}</span>
                              <span className={`shrink-0 rounded-full px-2.5 py-1 text-xs font-bold ring-1 ${detail.passed ? "bg-emerald-50 text-emerald-700 ring-emerald-200" : "bg-red-50 text-red-700 ring-red-200"}`}>
                                {detail.passed ? "PASS" : "FAIL"}
                              </span>
                              <span className="shrink-0 text-xs font-medium text-slate-500">{formatLatency(detail.latency)}</span>
                            </li>
                          ))}
                        </ul>
                      )}
                    </section>

                    {day7Result.day6Metrics && (
                      <section className="rounded-2xl border border-slate-200 bg-white p-5 shadow-sm" aria-label="Day 6 metrics from final eval">
                        <h2 className="text-base font-bold text-slate-900">Day 6 metrics</h2>
                        <div className="mt-3 grid grid-cols-1 gap-3 sm:grid-cols-3">
                          <div className="rounded-xl border border-slate-200 bg-slate-50 px-3 py-3">
                            <p className="text-[11px] font-bold uppercase tracking-wider text-slate-500">Cache Hits</p>
                            <p className="mt-1 text-xl font-bold text-slate-900">{day7Result.day6Metrics.cache_hits ?? "—"}</p>
                          </div>
                          <div className="rounded-xl border border-slate-200 bg-slate-50 px-3 py-3">
                            <p className="text-[11px] font-bold uppercase tracking-wider text-slate-500">Cache Hit Rate</p>
                            <p className="mt-1 text-xl font-bold text-slate-900">{formatRate(day7Result.day6Metrics.cache_hit_rate)}</p>
                          </div>
                          <div className="rounded-xl border border-slate-200 bg-slate-50 px-3 py-3">
                            <p className="text-[11px] font-bold uppercase tracking-wider text-slate-500">Guardrail Blocks</p>
                            <p className="mt-1 text-xl font-bold text-slate-900">{day7Result.day6Metrics.guardrail_blocks ?? "—"}</p>
                          </div>
                        </div>
                      </section>
                    )}
                  </>
                )}

                <section className="rounded-2xl border border-slate-200 bg-white p-5 shadow-sm" aria-label="Docker instructions">
                  <h2 className="flex items-center gap-2 text-base font-bold text-slate-900"><Terminal size={18} className="text-[var(--primary)]" /> Docker instructions</h2>
                  <ol className="mt-4 space-y-4">
                    {DOCKER_STEPS.map((step, i) => (
                      <li key={step.code} className="flex flex-col gap-2">
                        <p className="text-sm font-bold text-slate-900"><span className="mr-2 inline-flex h-6 w-6 items-center justify-center rounded-full bg-[var(--primary-soft)] text-xs text-[var(--primary-strong)]">{i + 1}</span>{step.label}</p>
                        <p className="pl-8 text-[13px] leading-5 text-slate-600">{step.description}</p>
                        <div className="ml-8 flex items-center gap-2 rounded-xl bg-slate-950 px-3 py-2.5">
                          <code className="min-w-0 flex-1 text-[13px] text-slate-100" style={{ overflowWrap: "anywhere" }}>{step.code}</code>
                          <button
                            type="button"
                            onClick={() => copyCode(step.code)}
                            className="flex shrink-0 items-center gap-1 rounded-lg bg-slate-800 px-2.5 py-1.5 text-xs font-semibold text-white hover:bg-slate-700"
                            aria-label={`Copy ${step.label}`}
                          >
                            {copiedCode === step.code ? <Check size={14} className="text-emerald-400" /> : <Copy size={14} />}
                            {copiedCode === step.code ? "Copied" : "Copy"}
                          </button>
                        </div>
                      </li>
                    ))}
                  </ol>
                </section>
              </div>
            </div>
          ) : (
            <>
              <div ref={listRef} className="min-h-0 flex-1 overflow-y-auto bg-[#f8fafc] px-3 py-5 thin-scroll sm:px-5 lg:px-8">
                <div className="mx-auto flex max-w-[860px] flex-col gap-4">
                  {messages.map((message) => {
                    const isUser = message.role === "user";
                    if (isUser) {
                      return (
                        <div key={message.id} className="flex justify-end">
                          <div className="max-w-[88%] rounded-2xl rounded-br-md bg-[var(--primary)] px-4 py-3 text-white shadow-sm sm:max-w-[75%]">
                            <p className="whitespace-pre-wrap text-[15px] leading-6" style={{ overflowWrap: "anywhere" }}>{message.text}</p>
                            <p className="mt-2 text-right text-[11px] text-teal-100">{formatTime(message.timestamp)}</p>
                          </div>
                        </div>
                      );
                    }
                    return (
                      <div key={message.id} className="flex justify-start">
                        <div className={`max-w-[94%] rounded-2xl rounded-bl-md border px-4 py-3 shadow-sm sm:max-w-[88%] ${message.isError ? "border-red-200 bg-red-50" : "border-slate-200 bg-white"}`}>
                          <p className="mb-2 flex items-center gap-2 text-xs font-bold text-slate-500">
                            <span className="flex h-6 w-6 items-center justify-center rounded-full bg-[var(--primary-soft)] text-[var(--primary-strong)]">AI</span>
                            {activeDay.title} Assistant
                            <span className="font-normal text-slate-400">{formatTime(message.timestamp)}</span>
                          </p>
                          <div className="whitespace-pre-wrap text-[15px] leading-7 text-slate-800">
                            {renderAnswer(message.text)}
                          </div>

                          {!message.isError && (
                            <div className="mt-4 flex flex-wrap items-center gap-2 border-t border-slate-100 pt-3 text-xs">
                              <span className={`rounded-full px-2.5 py-1 font-bold ring-1 ${routeStyle(message.route)}`}>{message.route ?? "needs_docs"}</span>
                              {selectedDay === 6 && day6Badge(message) && (
                                <span className={`rounded-full px-2.5 py-1 font-bold ring-1 ${day6Badge(message)?.className}`}>{day6Badge(message)?.label}</span>
                              )}
                              <span className="rounded-full bg-slate-100 px-2.5 py-1 font-medium text-slate-600">Attempts: {message.attempts ?? 1}</span>
                              <span className="rounded-full bg-slate-100 px-2.5 py-1 font-medium text-slate-600">Relevant: {message.relevantCount ?? 0}</span>
                              <span className="rounded-full bg-slate-100 px-2.5 py-1 font-medium text-slate-600">Sources: {(message.sources ?? []).length}</span>
                              <button
                                type="button"
                                onClick={() => copyMessage(message)}
                                className="ml-auto flex items-center gap-1.5 rounded-lg border border-slate-200 px-2.5 py-1.5 font-semibold text-slate-600 hover:bg-slate-50"
                              >
                                {copiedId === message.id ? <Check size={14} className="text-emerald-600" /> : <Copy size={14} />}
                                {copiedId === message.id ? "Copied" : "Copy"}
                              </button>
                            </div>
                          )}

                          {(message.sources ?? []).length > 0 && (
                            <div className="mt-3 space-y-2">
                              <p className="flex items-center gap-1.5 text-xs font-bold text-slate-500"><BookOpen size={14} /> Sources</p>
                              {message.sources!.map((source, idx) => (
                                <SourceItem key={`${message.id}-${idx}`} source={source} index={idx} />
                              ))}
                            </div>
                          )}
                        </div>
                      </div>
                    );
                  })}

                  {loading && (
                    <div className="flex justify-start" aria-live="polite">
                      <div className="flex items-center gap-2 rounded-2xl rounded-bl-md border border-slate-200 bg-white px-4 py-3 shadow-sm">
                        <span className="flex items-center gap-1" aria-hidden="true"><span className="thinking-dot" /><span className="thinking-dot" /><span className="thinking-dot" /></span>
                        <span className="text-sm font-medium text-slate-600">Thinking…</span>
                      </div>
                    </div>
                  )}
                </div>
              </div>

              <div className="shrink-0 border-t border-slate-200 bg-white px-3 pb-3 pt-3 sm:px-5 lg:px-8">
                <div className="mx-auto max-w-[860px]">
                  <div className="flex flex-wrap gap-2 pb-3">
                    {examples.map((example) => (
                      <button
                        key={example}
                        type="button"
                        disabled={loading}
                        onClick={() => sendQuestion(example)}
                        className="max-w-full rounded-full border border-slate-200 bg-slate-50 px-3 py-1.5 text-left text-xs font-medium text-slate-700 hover:border-teal-200 hover:bg-[var(--primary-soft)] disabled:opacity-50"
                        style={{ overflowWrap: "anywhere" }}
                      >
                        {example}
                      </button>
                    ))}
                  </div>
                  <div className="flex items-end gap-2">
                    <label className="min-w-0 flex-1">
                      <span className="sr-only">Ask {activeDay.title}</span>
                      <textarea
                        ref={textareaRef}
                        value={input}
                        disabled={loading}
                        onChange={(e) => setInput(e.target.value)}
                        onKeyDown={(e) => {
                          if (e.key === "Enter" && !e.shiftKey) {
                            e.preventDefault();
                            sendQuestion();
                          }
                        }}
                        rows={2}
                        placeholder={`Ask ${activeDay.title}…`}
                        className="block max-h-[140px] min-h-[52px] w-full resize-y rounded-xl border border-slate-300 bg-white px-3.5 py-3 text-[15px] text-slate-900 outline-none placeholder:text-slate-400 focus:border-[var(--primary)] focus:ring-2 focus:ring-teal-100 disabled:bg-slate-50"
                      />
                    </label>
                    <button
                      type="button"
                      onClick={() => sendQuestion()}
                      disabled={!canSend}
                      className="flex h-12 w-12 shrink-0 items-center justify-center rounded-xl bg-[var(--primary)] text-white shadow-sm hover:bg-[var(--primary-strong)] disabled:bg-slate-300 disabled:shadow-none"
                      aria-label="Send message"
                    >
                      <ArrowUp size={20} />
                    </button>
                  </div>
                  <div className="flex flex-wrap items-center justify-between gap-2 pt-2 text-xs text-slate-500">
                    <span>Enter to send · Shift + Enter for newline</span>
                    <span>{input.length} characters</span>
                  </div>
                </div>
              </div>
            </>
          )}
        </main>
      </div>

      {evalOpen && (
        <div className="fixed inset-0 z-50 overflow-y-auto bg-slate-950/50 pt-[max(1rem,var(--safe-area-inset-top))]">
          <div className="flex min-h-full items-center justify-center p-3 sm:justify-end sm:p-5">
            <section className="flex w-full max-w-2xl flex-col rounded-2xl bg-white shadow-2xl" aria-label="Evaluation results">
              <div className="flex items-start justify-between gap-3 border-b border-slate-200 px-5 py-4">
                <div>
                  <h2 className="text-lg font-bold text-slate-900">Eval results</h2>
                  <p className="mt-0.5 text-sm text-slate-500">Raw JSON from POST {cleanBase}/eval</p>
                </div>
                <button type="button" onClick={() => setEvalOpen(false)} className="rounded-lg border border-slate-200 p-2 text-slate-600 hover:bg-slate-50" aria-label="Close eval results">
                  <X size={18} />
                </button>
              </div>
              <div className="min-h-[240px] p-5">
                {evalLoading ? (
                  <p className="text-sm text-slate-600">Running eval…</p>
                ) : evalError ? (
                  <div className="rounded-xl bg-red-50 px-4 py-3 text-sm leading-6 text-red-800">
                    Eval failed: {evalError}. Check that Spring is running and the backend URL is correct.
                  </div>
                ) : (
                  <pre className="max-h-[65vh] overflow-auto rounded-xl bg-slate-950 p-4 font-[family-name:var(--font-mono)] text-xs leading-5 text-slate-100 thin-scroll" style={{ overflowWrap: "anywhere", whiteSpace: "pre-wrap" }}>
                    {JSON.stringify(evalResult, null, 2)}
                  </pre>
                )}
              </div>
              <div className="flex justify-end border-t border-slate-200 px-5 py-4">
                <button type="button" onClick={() => setEvalOpen(false)} className="rounded-lg bg-slate-900 px-4 py-2.5 text-sm font-semibold text-white hover:bg-slate-700">Close</button>
              </div>
            </section>
          </div>
        </div>
      )}

      {metricsOpen && (
        <div className="fixed inset-0 z-50 overflow-y-auto bg-slate-950/50 pt-[max(1rem,var(--safe-area-inset-top))]">
          <div className="flex min-h-full items-center justify-center p-3 sm:p-5">
            <section className="flex w-full max-w-3xl flex-col rounded-2xl bg-white shadow-2xl" aria-label="Day 6 metrics">
              <div className="flex items-start justify-between gap-3 border-b border-slate-200 px-5 py-4">
                <div>
                  <h2 className="text-lg font-bold text-slate-900">Day 6 metrics</h2>
                  <p className="mt-0.5 text-sm text-slate-500">GET {cleanBase}/day6/metrics</p>
                </div>
                <button type="button" onClick={() => setMetricsOpen(false)} className="rounded-lg border border-slate-200 p-2 text-slate-600 hover:bg-slate-50" aria-label="Close metrics">
                  <X size={18} />
                </button>
              </div>
              <div className="p-5">
                {metricsLoading ? (
                  <p className="text-sm text-slate-600">Loading metrics…</p>
                ) : metricsError ? (
                  <div className="rounded-xl bg-red-50 px-4 py-3 text-sm leading-6 text-red-800">
                    Metrics failed: {metricsError}. Check that Spring is running and the backend URL is correct.
                  </div>
                ) : metricsResult ? (
                  <div className="grid grid-cols-2 gap-3 sm:grid-cols-3">
                    {formatDay6Metrics(metricsResult).map((item) => (
                      <div key={item.label} className="rounded-xl border border-slate-200 bg-slate-50 px-3 py-3">
                        <p className="text-[11px] font-bold uppercase tracking-wider text-slate-500">{item.label}</p>
                        <p className="mt-1 text-xl font-bold text-slate-900" style={{ overflowWrap: "anywhere" }}>{item.value}</p>
                      </div>
                    ))}
                  </div>
                ) : (
                  <p className="text-sm text-slate-600">No metrics yet.</p>
                )}
              </div>
              <div className="flex flex-wrap items-center justify-between gap-2 border-t border-slate-200 px-5 py-4">
                <button type="button" onClick={fetchMetrics} disabled={metricsLoading} className="rounded-lg border border-slate-300 px-4 py-2.5 text-sm font-semibold text-slate-700 hover:bg-slate-50 disabled:opacity-60">
                  {metricsLoading ? "Loading…" : "Refresh"}
                </button>
                <button type="button" onClick={() => setMetricsOpen(false)} className="rounded-lg bg-slate-900 px-4 py-2.5 text-sm font-semibold text-white hover:bg-slate-700">Close</button>
              </div>
            </section>
          </div>
        </div>
      )}
    </div>
  );
}
