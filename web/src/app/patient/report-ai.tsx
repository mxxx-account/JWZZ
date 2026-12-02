"use client";

import { createContext, useContext, useEffect, useId, useRef, useState, type ReactNode } from "react";
import { api } from "@/lib/api";
import styles from "./report-ai.module.css";

const preferencePath = "/api/reports/ai-preference";
type Preference = { available: boolean; decided: boolean; enabled: boolean; consentVersion: string };
type Analysis = {
  reportId: number;
  status: "QUEUED" | "RUNNING" | "DONE" | "FAILED" | "CANCELLED" | "NOT_REQUESTED" | "DISABLED";
  content: string | null;
  detail?: { why: string; additionalInfo: string; questions: string[] } | null;
  model: string | null;
  ruleVersion: string;
  finishedAt: string | null;
};
type Modal = { kind: "first" | "settings"; preference: Preference };

export const ReportAiSettings = createContext(0);

export function useReportAiConsent() {
  const title = useId();
  const description = useId();
  const dialog = useRef<HTMLDialogElement>(null);
  const resolver = useRef<((proceed: boolean) => void) | null>(null);
  const [modal, setModal] = useState<Modal | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [settingsError, setSettingsError] = useState("");
  const [revision, setRevision] = useState(0);
  const open = modal !== null;

  useEffect(() => {
    if (open && !dialog.current?.open) dialog.current?.showModal();
    if (!open && dialog.current?.open) dialog.current.close();
  }, [open]);
  useEffect(() => () => { resolver.current?.(false); resolver.current = null; }, []);

  function close(proceed = false) {
    const done = resolver.current;
    resolver.current = null;
    setModal(null);
    done?.(proceed);
  }

  async function beforeGenerate(ageYears: number, signal?: AbortSignal) {
    if (signal?.aborted) return false;
    if (ageYears < 18) return true;
    const preference = await api<Preference>(preferencePath, "GET", undefined, signal).catch(() => null);
    if (signal?.aborted) return false;
    if (!preference?.available || preference.decided) return true;
    if (resolver.current) return false;
    setError("");
    return new Promise<boolean>(resolve => {
      const abort = () => close();
      resolver.current = proceed => {
        signal?.removeEventListener("abort", abort);
        resolve(proceed);
      };
      signal?.addEventListener("abort", abort, { once: true });
      setModal({ kind: "first", preference });
    });
  }

  async function openSettings() {
    setSettingsError("");
    try {
      const preference = await api<Preference>(preferencePath);
      setError("");
      setModal({ kind: "settings", preference });
    } catch { setSettingsError("暂时无法读取 AI 解读设置，请稍后重试。"); }
  }

  async function choose(enabled: boolean) {
    if (!modal || busy) return;
    setBusy(true); setError("");
    try {
      await api<Preference>(preferencePath, "PUT", { enabled, consentVersion: modal.preference.consentVersion });
      setRevision(value => value + 1);
      close(true);
    } catch { setError("未能保存选择。请重试；你也可以取消，本次不生成报告。"); }
    finally { setBusy(false); }
  }

  const consentDialog = <>
    {settingsError && <p role="alert" className="error-notice">{settingsError}</p>}
    <dialog ref={dialog} aria-labelledby={title} aria-describedby={description} className={styles.dialog}
      onCancel={event => { event.preventDefault(); if (!busy) close(); }}>
      {modal && <>
        <h2 id={title}>{modal.kind === "first" ? "为新报告开启 AI 辅助解读？" : "AI 解读设置"}</h2>
        <div id={description}>
          <p>开启后，每次生成新的成人体检报告，平台都会把本次指标的数值、单位、测量条件及规则覆盖信息发送给 DeepSeek，用于生成解读，并在本项目保存结果。不发送账号、姓名、测量日期和聊天内容。</p>
          <p>DeepSeek 会处理 API 的输入和输出，按其说明也可能用于模型改进。<a href="https://cdn.deepseek.com/policies/zh-CN/deepseek-open-platform-privacy-policy.html" target="_blank" rel="noreferrer">查看 DeepSeek 开放平台隐私政策</a>。</p>
          <p>可以不同意，报告仍能正常生成。在「我的报告与咨询」的「AI 解读设置」可随时关闭。关闭会取消尚未开始的任务、移除本项目保存的 AI 解读；已发送的数据无法在此撤回。解读仅用于记录整理，不作为诊断依据。</p>
        </div>
        {modal.kind === "settings" && <p role="status">当前状态：{modal.preference.enabled ? "已启用" : "未启用"}
          {!modal.preference.available && " · 当前服务不可调用模型"}</p>}
        {error && <p role="alert" className="error-notice">{error}</p>}
        <div className={styles.actions}>
          {modal.kind === "first" && <button type="button" className={styles.quiet} disabled={busy} onClick={() => void choose(false)}>仅生成报告</button>}
          {modal.kind === "settings" && modal.preference.enabled &&
            <button type="button" className={styles.quiet} disabled={busy} onClick={() => void choose(false)}>关闭并移除 AI 解读</button>}
          {!modal.preference.enabled && modal.preference.available &&
            <button type="button" disabled={busy} onClick={() => void choose(true)}>同意并开启自动解读</button>}
          <button type="button" className={styles.quiet} disabled={busy} onClick={() => close()}>
            {modal.kind === "first" ? "取消" : "返回"}
          </button>
        </div>
      </>}
    </dialog>
  </>;
  return { beforeGenerate, open: openSettings, revision, consentDialog };
}

export function ReportAiReadout({ reportId, fallback, ruleStatus, onUseQuestion, busy }: {
  reportId: number; fallback: ReactNode;
  ruleStatus: "ATTENTION" | "NO_FLAG_IN_REVIEWED_ITEMS" | "INSUFFICIENT";
  onUseQuestion: (value: string) => void; busy: boolean;
}) {
  const revision = useContext(ReportAiSettings);
  const [analysis, setAnalysis] = useState<Analysis | null>(null);
  const [attempt, setAttempt] = useState(0);
  const [checkLater, setCheckLater] = useState(false);
  const [unavailable, setUnavailable] = useState(false);

  useEffect(() => {
    const controller = new AbortController();
    let timer: number | undefined;
    let polls = 0;
    setAnalysis(null); setUnavailable(false); setCheckLater(false);
    async function load() {
      try {
        const result = await api<Analysis>(`/api/reports/${reportId}/ai-analysis`, "GET", undefined, controller.signal);
        if (controller.signal.aborted || result.reportId !== reportId) return;
        setAnalysis(result);
        if (result.status === "QUEUED" || result.status === "RUNNING") {
          if (++polls <= 40) timer = window.setTimeout(load, 2000);
          else setCheckLater(true);
        }
      } catch { if (!controller.signal.aborted) setUnavailable(true); }
    }
    void load();
    return () => { controller.abort(); window.clearTimeout(timer); };
  }, [reportId, attempt, revision]);

  const pending = analysis?.status === "QUEUED" || analysis?.status === "RUNNING";
  const done = analysis?.status === "DONE" && (analysis.detail || analysis.content);
  const title = ruleStatus === "ATTENTION" ? "为什么值得关注"
    : ruleStatus === "NO_FLAG_IN_REVIEWED_ITEMS" ? "这次未见提示意味着什么" : "为什么暂不能判断";
  return <div className={styles.readout} aria-label="AI 辅助解读">
    {done ? <>
      <strong>AI 辅助解读</strong>
      {analysis.detail ? <div className={styles.sections}>
        <section><h4>{title}</h4><p>{analysis.detail.why}</p></section>
        <section><h4>还需要结合什么信息</h4><p>{analysis.detail.additionalInfo}</p></section>
        <section><h4>可以问医生什么</h4>
          <ul>{analysis.detail.questions.map(question => <li key={question}>
            <span>{question}</span>
            <button type="button" className={styles.quiet} disabled={busy}
              onClick={() => onUseQuestion(question)}>填入咨询</button>
          </li>)}</ul>
        </section>
      </div> : <><p>{analysis.content}</p><small>这份报告保存的是旧版简要解读。</small></>}
      <small className={styles.sourceNote}>DeepSeek 生成 · 对照规则版本 {analysis.ruleVersion} · 不作为诊断依据</small>
    </> : <>
      {pending && !unavailable && <p role="status">{checkLater ? "AI 解读仍在等待，可稍后查看。" : "正在生成 AI 解读…"}</p>}
      {(analysis?.status === "FAILED" || (analysis && unavailable)) && <p className="note">AI 解读暂不可用，以下为规则说明。</p>}
      {fallback}
    </>}
    <div className={styles.links}>
      {pending && (checkLater || unavailable) && <button type="button" className={styles.link}
        onClick={() => setAttempt(value => value + 1)}>刷新解读状态</button>}
    </div>
  </div>;
}
