"use client";

import { useEffect, useRef, useState, type FormEvent } from "react";
import Link from "next/link";
import { useRouter } from "next/navigation";
import { api, type Consultation, type Doctor, type Grant, type Report } from "@/lib/api";
import { DoctorChooser } from "./doctor-chooser";
import { ReportAssessmentCard } from "./report-assessment-card";
import { CONSULTATION_QUESTION_LIMIT, ReportAssistant } from "./report-assistant";
import { ReportKnowledge } from "./report-knowledge";
import { ConsultationPreparation } from "./consultation-preparation";
import { ReportToolAgent } from "./report-tool-agent";
import { specialtyLabels } from "@/lib/specialty";
import styles from "./report-archive.module.css";

type Summary = { id: number; title: string | null; category: string | null; createdAt: string };
const assessmentFilters = [
  { value: "", label: "全部" },
  { value: "ATTENTION", label: "需要关注" },
  { value: "NO_FLAG_IN_REVIEWED_ITEMS", label: "未见提示" },
  { value: "INSUFFICIENT", label: "暂不能判断" },
] as const;
type AssessmentFilter = typeof assessmentFilters[number]["value"];
type Page = { items: Summary[]; total: number; page: number; size: number; assessmentStatus?: AssessmentFilter | null };
type Filters = { reportId: string; category: string; from: string; to: string; sort: "NEWEST" | "OLDEST" };
const initialFilters: Filters = { reportId: "", category: "", from: "", to: "", sort: "NEWEST" };
const categoryLabels: Record<string, string> = { BP: "血压", GLUCOSE: "血糖", LIPID: "血脂" };
function starterQuestions(category: string | undefined) {
  const name = categoryLabels[category ?? ""] ?? "指标";
  return [
    `您好，想请您看看这份${name}报告，有哪些信息需要我补充？`,
    `这次${name}记录还需要核对哪些测量条件或单位？`,
    `如果之后要对照${name}记录，我可以提前整理哪些材料？`,
  ];
}

export function ReportArchive({ refreshKey, focusId, onViewTrends }: {
  refreshKey: number; focusId: number | null; onViewTrends: () => void;
}) {
  const router = useRouter();
  const [draftFilters, setDraftFilters] = useState<Filters>({ ...initialFilters, reportId: focusId ? String(focusId) : "" });
  const [filters, setFilters] = useState<Filters>({ ...initialFilters, reportId: focusId ? String(focusId) : "" });
  const [assessment, setAssessment] = useState<AssessmentFilter>("");
  const [page, setPage] = useState(0);
  const [result, setResult] = useState<Page | null>(null);
  const [selectedId, setSelectedId] = useState<number | null>(null);
  const [loadedReport, setReport] = useState<Report | null>(null);
  const [grants, setGrants] = useState<Grant[]>([]);
  const [doctors, setDoctors] = useState<Doctor[]>([]);
  const [consultations, setConsultations] = useState<Consultation[]>([]);
  const [selectedDoctorId, setSelectedDoctorId] = useState<number | null>(null);
  const [openedToolsFor, setOpenedToolsFor] = useState<number | null>(null);
  const [question, setQuestion] = useState("");
  const [message, setMessage] = useState("");
  const [submissionError, setSubmissionError] = useState("");
  const [loadingList, setLoadingList] = useState(false);
  const [loadingDetail, setLoadingDetail] = useState(false);
  const [busy, setBusy] = useState(false);
  const [reload, setReload] = useState(0);
  const activeDetail = useRef<symbol | null>(null);
  const autoFocusedId = useRef(focusId ? String(focusId) : "");
  const sending = useRef<symbol | null>(null);
  const lastSubmission = useRef<{ body: string; key: string } | null>(null);
  const report = loadedReport?.id === selectedId ? loadedReport : null;
  const chosenDoctor = doctors.find(doctor => doctor.id === selectedDoctorId);

  useEffect(() => {
    const controller = new AbortController();
    const params = new URLSearchParams({ page: String(page), size: "12", sort: filters.sort });
    if (filters.category) params.set("category", filters.category);
    if (filters.from) params.set("from", filters.from);
    if (filters.to) params.set("to", filters.to);
    if (filters.reportId) params.set("reportId", filters.reportId);
    if (assessment) params.set("assessmentStatus", assessment);
    setLoadingList(true); setMessage("");
    api<Page>(`/api/reports/archive?${params}`, "GET", undefined, controller.signal).then(next => {
      if (controller.signal.aborted) return;
      if (assessment && next.assessmentStatus !== assessment)
        throw new Error("当前后端尚不支持报告状态筛选。请更新后端后重试。");
      setResult(next);
      setSelectedId(previous => next.items.some(item => item.id === previous) ? previous : next.items[0]?.id ?? null);
    }).catch(error => { if (!controller.signal.aborted) setMessage(error instanceof Error ? error.message : "无法加载报告列表。"); })
      .finally(() => { if (!controller.signal.aborted) setLoadingList(false); });
    return () => controller.abort();
  }, [filters, page, assessment, refreshKey, reload]);

  useEffect(() => {
    setReport(null); setGrants([]); setQuestion(""); setSelectedDoctorId(null);
    setOpenedToolsFor(null); setBusy(false); setSubmissionError("");
    setLoadingDetail(selectedId !== null);
    if (selectedId === null) return;
    const detail = Symbol();
    activeDetail.current = detail;
    Promise.allSettled([
      api<Report>(`/api/reports/${selectedId}`),
      api<Grant[]>(`/api/reports/${selectedId}/grants`),
      api<Doctor[]>("/api/doctors"),
      api<Consultation[]>("/api/consultations"),
    ]).then(([nextReport, nextGrants, nextDoctors, nextConsultations]) => {
      if (activeDetail.current !== detail) return;
      if (nextReport.status === "rejected") throw nextReport.reason;
      setReport(nextReport.value); setGrants(nextGrants.status === "fulfilled" ? nextGrants.value : []);
      setDoctors(nextDoctors.status === "fulfilled" ? nextDoctors.value : []);
      setConsultations(nextConsultations.status === "fulfilled" ? nextConsultations.value : []);
      if (nextGrants.status === "rejected" || nextConsultations.status === "rejected")
        setMessage("部分共享记录暂时无法加载，请刷新报告后重试。");
    }).catch(error => { if (activeDetail.current === detail) setMessage(error instanceof Error ? error.message : "无法加载报告详情。"); })
      .finally(() => { if (activeDetail.current === detail) setLoadingDetail(false); });
    return () => { activeDetail.current = null; };
  }, [selectedId]);

  useEffect(() => {
    const timer = window.setInterval(() => api<Doctor[]>("/api/doctors").then(setDoctors).catch(() => undefined), 30000);
    return () => window.clearInterval(timer);
  }, []);

  function search(event: FormEvent) {
    event.preventDefault();
    if (draftFilters.from && draftFilters.to && draftFilters.from > draftFilters.to) {
      setMessage("起始日期不能晚于结束日期。"); return;
    }
    autoFocusedId.current = "";
    setPage(0); setFilters({ ...draftFilters, reportId: draftFilters.reportId.trim() });
  }

  function clearFilters() {
    autoFocusedId.current = "";
    if (assessment) { setResult(null); setSelectedId(null); }
    setAssessment(""); setDraftFilters(initialFilters); setFilters(initialFilters); setPage(0);
  }

  function selectAssessment(value: AssessmentFilter) {
    const focus = autoFocusedId.current;
    if (value === assessment && !focus) return;
    if (focus) {
      // An ID auto-filled from “生成报告” is not a user-submitted archive search.
      autoFocusedId.current = "";
      setFilters(previous => previous.reportId === focus ? { ...previous, reportId: "" } : previous);
      setDraftFilters(previous => previous.reportId === focus ? { ...previous, reportId: "" } : previous);
    }
    setResult(null); setSelectedId(null); setPage(0); setAssessment(value);
  }

  async function stopSharing(consultationId: number) {
    const detail = activeDetail.current;
    if (!detail || !report || busy) return;
    setBusy(true); setSubmissionError("");
    try {
      await api<void>(`/api/consultations/${consultationId}/share`, "DELETE");
      if (activeDetail.current !== detail) return;
      setConsultations(items => items.map(item => item.id === consultationId ? { ...item, shareStatus: "REVOKED" } : item));
    } catch (error) {
      if (activeDetail.current === detail) setSubmissionError(error instanceof Error ? error.message : "操作失败。");
    } finally {
      if (activeDetail.current === detail) setBusy(false);
    }
  }

  async function stopLegacySharing(doctorId: number) {
    const detail = activeDetail.current;
    if (!detail || !report || busy) return;
    setBusy(true); setSubmissionError("");
    try {
      await api<void>(`/api/reports/${report.id}/grants/${doctorId}`, "DELETE");
      if (activeDetail.current !== detail) return;
      setGrants(items => items.filter(item => item.doctorId !== doctorId));
    } catch (error) {
      if (activeDetail.current === detail) setSubmissionError(error instanceof Error ? error.message : "操作失败。");
    } finally {
      if (activeDetail.current === detail) setBusy(false);
    }
  }

  async function askDoctor() {
    const detail = activeDetail.current;
    const text = question.trim();
    if (!detail || !report || !chosenDoctor || !text || busy || sending.current === detail) return;
    const payload = { reportId: report.id, doctorId: chosenDoctor.id, question: text };
    const body = JSON.stringify(payload);
    if (lastSubmission.current?.body !== body) lastSubmission.current = { body, key: crypto.randomUUID() };
    const submission = lastSubmission.current;
    sending.current = detail;
    setBusy(true); setSubmissionError("");
    try {
      const created = await api<Consultation>("/api/consultations/share-and-send", "POST", {
        ...payload, submissionKey: submission.key, shareReport: true,
      });
      if (activeDetail.current === detail) router.push(`/patient/messages?conversation=${created.id}`);
    } catch (error) {
      if (activeDetail.current === detail) setSubmissionError(error instanceof Error ? error.message : "咨询提交失败。");
    } finally {
      if (sending.current === detail) sending.current = null;
      if (activeDetail.current === detail) setBusy(false);
    }
  }

  const totalPages = Math.ceil((result?.total ?? 0) / (result?.size ?? 12));
  return <section className={`archive-workspace ${styles.workspace}`} aria-label="我的报告与咨询">
    <div className="archive-heading"><div><h2>我的报告与咨询</h2><p>选择一份报告查看记录，或直接向你选定的医生咨询。</p></div><button type="button" onClick={() => setReload(value => value + 1)}>刷新报告</button></div>
    <form className="archive-filters" onSubmit={search}>
      <label>报告编号<input type="number" min="1" placeholder="精确查找，例如 18" value={draftFilters.reportId} onChange={event => setDraftFilters(previous => ({ ...previous, reportId: event.target.value }))} /></label>
      <label>指标类别<select value={draftFilters.category} onChange={event => setDraftFilters(previous => ({ ...previous, category: event.target.value }))}><option value="">全部</option><option value="BP">血压</option><option value="GLUCOSE">血糖</option><option value="LIPID">血脂</option></select></label>
      <label>开始日期<input type="date" value={draftFilters.from} onChange={event => setDraftFilters(previous => ({ ...previous, from: event.target.value }))} /></label>
      <label>结束日期<input type="date" value={draftFilters.to} onChange={event => setDraftFilters(previous => ({ ...previous, to: event.target.value }))} /></label>
      <label>排序<select value={draftFilters.sort} onChange={event => setDraftFilters(previous => ({ ...previous, sort: event.target.value as Filters["sort"] }))}><option value="NEWEST">最新优先</option><option value="OLDEST">最早优先</option></select></label>
      <div className="archive-filter-actions"><button type="submit">查找报告</button><button type="button" className="archive-clear" onClick={clearFilters}>清空筛选</button></div>
    </form>
    {message && <p role="status" className="notice">{message}</p>}
    <div className="archive-split">
      <div className="archive-list" aria-label="报告列表">
        <div className={styles.assessmentFilters} role="group" aria-label="按报告摘要状态筛选">
          {assessmentFilters.map(option => <button type="button" key={option.value}
            aria-pressed={assessment === option.value} disabled={busy}
            onClick={() => selectAssessment(option.value)}>{option.label}</button>)}
        </div>
        <div className="archive-list-head" aria-live="polite">{loadingList ? "正在查找…" : result ? `找到 ${result.total} 份报告` : "报告列表"}</div>
        {!loadingList && result?.items.length === 0 && <p className="archive-empty">没有符合条件的报告。可清空筛选后重试。</p>}
        {result?.items.map(item => <button type="button" key={item.id} className={`archive-row ${selectedId === item.id ? "selected" : ""}`} aria-current={selectedId === item.id ? "true" : undefined} onClick={() => setSelectedId(item.id)}>
          <strong>{categoryLabels[item.category ?? ""] ?? item.title ?? "指标"}报告 #{item.id}</strong><span>{item.title ?? "指标记录快照"}</span><small>{new Date(item.createdAt).toLocaleString("zh-CN")}</small>
        </button>)}
        {totalPages > 1 && <nav className="archive-pagination" aria-label="报告分页"><button type="button" disabled={page === 0 || loadingList} onClick={() => setPage(value => value - 1)}>上一页</button><span>第 {page + 1} / {totalPages} 页</span><button type="button" disabled={page + 1 >= totalPages || loadingList} onClick={() => setPage(value => value + 1)}>下一页</button></nav>}
      </div>
      <div className="archive-detail" aria-label="报告详情">
        {loadingDetail && <p className="notice">正在加载报告详情…</p>}
        {!loadingDetail && !report && <p className="notice">选择左侧报告查看详情。</p>}
        {report && <>
          <div className="report-heading"><h2>{report.content.title ?? `报告 #${report.id}`}</h2><small>#{report.id} · {new Date(report.createdAt).toLocaleString("zh-CN")}</small></div>
          <section className="report-summary-card" aria-label="报告摘要">
            <h3>报告摘要</h3>
            <ReportAssessmentCard key={`assessment-${report.id}`} report={report} onViewTrends={onViewTrends} busy={busy}
              onUseQuestion={text => {
                setQuestion(text);
                const target = document.getElementById(`consultation-report-${report.id}`);
                target?.scrollIntoView({ block: "start" });
                target?.querySelector("textarea")?.focus({ preventScroll: true });
              }} />
            <details className="report-extra-tools" key={`tools-${report.id}`}
              onToggle={event => { if (event.currentTarget.open) setOpenedToolsFor(report.id); }}>
              <summary>详细解读与准备工具</summary>
              {openedToolsFor === report.id && <>
                {report.content.category === "BP" && <><ReportKnowledge reportId={report.id} />
                  <ConsultationPreparation reportId={report.id} /><ReportToolAgent reportId={report.id} /></>}
                <ReportAssistant reportId={report.id} canFill busy={busy} question={question} onFill={setQuestion} />
              </>}
            </details>
          </section>
          <section className={`consultation-area ${styles.consultationTarget}`} id={`consultation-report-${report.id}`} aria-label="咨询医生">
            <h3>咨询医生</h3><p className="note">仅演示异步咨询，不是实时问诊。离线医生可以之后查看。</p>
            <DoctorChooser key={report.id} report={report} doctors={doctors} selectedId={selectedDoctorId} busy={busy} onSelect={setSelectedDoctorId} />
            <div className="consultation-prompts" role="group" aria-label="建议提问">
              {starterQuestions(report.content.category).map(text => <button type="button" key={text} disabled={busy}
                aria-pressed={question === text} onClick={() => setQuestion(text)}>{text}</button>)}
            </div>
            <label className="consultation-question">咨询问题
              <textarea maxLength={CONSULTATION_QUESTION_LIMIT} value={question} disabled={busy} onChange={event => setQuestion(event.target.value)}
                placeholder="选一条问题，或在这里写自己的问题。发送前可以修改。" />
            </label>
            <div className="consultation-confirm">
              <div><strong>{chosenDoctor ? `发送给：${chosenDoctor.displayName} · ${specialtyLabels[chosenDoctor.specialty]}` : "请选定一位医生"}</strong>
                <p>发送时仅共享报告 #{report.id} 和上方问题，不会共享历史报告。</p></div>
              <button type="button" disabled={busy || !chosenDoctor || !question.trim()} onClick={askDoctor}>共享本报告并发送</button>
            </div>
            {submissionError && <p role="alert" className="error-notice">{submissionError}</p>}
            {consultations.filter(item => item.reportId === report.id).map(item =>
              <div className="consultation-item consultation-share-row" key={item.id}>
                <div><Link href={`/patient/messages?conversation=${item.id}`}>咨询 #{item.id} · {doctors.find(doctor => doctor.id === item.targetDoctorId)?.displayName ?? "咨询记录"}</Link>
                  <p className="note" role="status">{item.shareStatus === "REVOKED" ? "本次共享已停止" : item.status === "OPEN" ? "待医生接受" : item.status === "CLOSED" ? "咨询已结束" : "查看消息"}</p></div>
                {item.shareStatus === "SHARED" && <button type="button" disabled={busy} onClick={() => stopSharing(item.id)}>停止本次共享</button>}
              </div>)}
            {grants.length > 0 && <details className="report-extra-tools"><summary>旧版独立共享</summary>
              <p className="note">仅管理更新前单独共享过的权限，不影响新咨询的单次共享。</p>
              {grants.map(grant => <button className="secondary" key={grant.doctorId} disabled={busy} onClick={() => stopLegacySharing(grant.doctorId)}>停止向 {grant.doctorEmail} 的旧版共享</button>)}
            </details>}
          </section>
        </>}
      </div>
    </div>
  </section>;
}
