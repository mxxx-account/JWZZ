"use client";

import { useEffect, useId, useRef, useState, type FormEvent } from "react";
import { api, ApiError } from "@/lib/api";
import styles from "./report-assistant.module.css";

const toolLabels = {
  CURRENT_REPORT: "读取本次报告",
  COMPARABLE_HISTORY: "查找符合条件的历史记录",
  APPROVED_KNOWLEDGE: "检索已核对的资料",
  SPECIALTY_DIRECTORY: "查看科室目录",
  PREPARATION_CHECKLIST: "整理待确认清单",
};
const plannerLabels = {
  LOCAL: "本地计划 · 未调用模型",
  MODEL: "模型选了工具 · 本地执行",
  DISABLED: "模型未启用 · 已用本地计划",
  RATE_LIMITED: "已达模型调用上限 · 已用本地计划",
  UNAVAILABLE: "模型结果不可用 · 已用本地计划",
};
const departmentLabels: Record<string, string> = {
  GENERAL: "全科医学科", CARDIOLOGY: "心血管内科", ENDOCRINOLOGY: "内分泌科",
};
const historyLabels = {
  FOUND: "找到一次更早的同场景记录。",
  NOT_COMPARABLE: "本次报告未记录测量场景，不做同条件比较。",
  NO_MATCH: "没有找到满足条件的更早记录。",
};
type Focus = "REVIEW" | "RECORDS" | "DIRECTORY";
type Reading = { measuredAt: string; context: string; systolic: number; diastolic: number };
type Result = {
  reportId: number;
  planner: keyof typeof plannerLabels;
  steps: { tool: keyof typeof toolLabels; returnedEvidence: boolean }[];
  current: Reading;
  history?: { status: keyof typeof historyLabels; previous?: Reading } | null;
  knowledge?: { corpusVersion: string; passages: { text: string; publisher: string; title: string; section: string; url: string }[] } | null;
  specialties?: string[] | null;
  checklist: string[];
};

function readingLabel(reading: Reading) {
  return `${reading.measuredAt.replace("T", " ")} · ${reading.systolic}/${reading.diastolic} mmHg`;
}

export function ReportToolAgent({ reportId }: { reportId: number }) {
  const titleId = useId();
  const [focus, setFocus] = useState<Focus>("REVIEW");
  const [useModel, setUseModel] = useState(false);
  const [busy, setBusy] = useState(false);
  const [result, setResult] = useState<Result | null>(null);
  const [reviewed, setReviewed] = useState(false);
  const [feedback, setFeedback] = useState("");
  const request = useRef<AbortController | null>(null);
  useEffect(() => () => request.current?.abort(), []);

  function resetResult() {
    setResult(null);
    setReviewed(false);
    setFeedback("");
  }

  async function run(event: FormEvent) {
    event.preventDefault();
    if (request.current) return;
    const controller = new AbortController();
    request.current = controller;
    resetResult();
    setBusy(true);
    try {
      const next = await api<Result>(`/api/reports/${reportId}/assistant/tools`, "POST",
        { focus, useModel }, controller.signal);
      if (!controller.signal.aborted && next.reportId === reportId) setResult(next);
    } catch (error) {
      if (!controller.signal.aborted) setFeedback(error instanceof ApiError && error.status === 409
        ? "这份报告不支持整理清单。" : "暂时无法整理清单，请刷新后重试。不会影响手动咨询。");
    } finally {
      if (request.current === controller) request.current = null;
      if (!controller.signal.aborted) setBusy(false);
    }
  }

  async function copyChecklist() {
    if (!result || !reviewed) return;
    try {
      await navigator.clipboard.writeText(result.checklist.map((item, index) => `${index + 1}. ${item}`).join("\n"));
      setFeedback("已复制清单，未发送给医生。");
    } catch {
      setFeedback("浏览器未允许访问剪贴板，请手动选中并复制清单。");
    }
  }

  return <section className={styles.panel} aria-labelledby={titleId}>
    <div className={styles.heading}>
      <h3 id={titleId}>咨询工具助手</h3><span className={styles.badge}>只读 · 需本人确认</span>
    </div>
    <p className="note">整理这份血压报告的咨询准备清单，不做诊断，不会替你授权或发送消息。这个清单不会保存为上方的可恢复任务。</p>
    <form className={styles.knowledgeForm} onSubmit={run}>
      <label>整理重点
        <select value={focus} disabled={busy} onChange={event => { setFocus(event.target.value as Focus); resetResult(); }}>
          <option value="REVIEW">看有哪些材料要准备</option>
          <option value="RECORDS">查找可一起查看的记录</option>
          <option value="DIRECTORY">查看可选科室</option>
        </select>
      </label>
      <label className={styles.check}>
        <input type="checkbox" checked={useModel} disabled={busy}
          onChange={event => { setUseModel(event.target.checked); resetResult(); }} />
        允许模型选择工具（只发送所选重点，不发送报告、读数或聊天）
      </label>
      <button type="submit" disabled={busy}>{busy ? "正在整理…" : "生成咨询准备清单"}</button>
    </form>
    {feedback && <p role="status" className={styles.feedback}>{feedback}</p>}
    {result && <div className={styles.knowledgeAnswer} aria-live="polite">
      <p className={styles.badge}>{plannerLabels[result.planner]}</p>
      <details>
        <summary>查看执行步骤和资料来源</summary>
        <ol>{result.steps.map(step =>
          <li key={step.tool}>{toolLabels[step.tool]}{step.returnedEvidence ? "" : "（暂无结果）"}</li>)}</ol>
        <p>本次记录：{readingLabel(result.current)}</p>
        {result.history && <p>{historyLabels[result.history.status]}{result.history.previous && <> {readingLabel(result.history.previous)}</>}</p>}
        {result.specialties && <p>目录中的科室（非分诊建议）：{result.specialties.map(code => departmentLabels[code]).join("、") || "暂无"}</p>}
        {result.knowledge && <>
          <p>资料库版本：{result.knowledge.corpusVersion}</p>
          {result.knowledge.passages.map((source, index) => <article key={index}>
            <p>{source.text}</p>
            <a href={source.url} target="_blank" rel="noopener noreferrer">{source.publisher} · {source.title}</a>
            <small>原文章节：{source.section}；以上为中文转述</small>
          </article>)}
        </>}
      </details>
      <h4>待确认的咨询准备清单</h4>
      <ol>{result.checklist.map(item => <li key={item}>{item}</li>)}</ol>
      <label className={styles.check}><input type="checkbox" checked={reviewed}
        onChange={event => { setReviewed(event.target.checked); setFeedback(""); }} />我已核对这份清单</label>
      <button type="button" className="secondary" disabled={!reviewed} onClick={copyChecklist}>复制已核对清单</button>
    </div>}
  </section>;
}
