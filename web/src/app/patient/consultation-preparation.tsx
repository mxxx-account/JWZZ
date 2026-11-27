"use client";

import { useEffect, useId, useRef, useState } from "react";
import { api, ApiError } from "@/lib/api";
import styles from "./report-assistant.module.css";

type Task = {
  id: number; reportId: number; reportVersion: string; comparable: boolean; focus: string | null;
  state: string; paused: boolean; revision: number; attempts: number; maxAttempts: number; deadlineSeconds: number;
  result: { draft: string; corpusVersion: string; sources: { text: string; publisher: string; section: string; url: string }[] } | null;
};
const labels: Record<string, string> = { AWAITING_INPUT: "待确认重点", READY: "待生成", RUNNING: "生成中",
  REVIEW: "待审核", APPROVED: "已审核", FAILED: "生成未完成", CANCELLED: "已取消" };

export function ConsultationPreparation({ reportId }: { reportId: number }) {
  const titleId = useId();
  const endpoint = `/api/reports/${reportId}/assistant/preparation`;
  const [task, setTask] = useState<Task | null>(null), [focus, setFocus] = useState("GENERAL");
  const [error, setError] = useState(""), [busy, setBusy] = useState(false), [loaded, setLoaded] = useState(false);
  const pending = useRef<AbortController | null>(null);
  useEffect(() => () => pending.current?.abort(), []);
  useEffect(() => {
    const controller = new AbortController();
    pending.current = controller;
    setBusy(true);
    api<{ task: Task | null }>(endpoint, "GET", undefined, controller.signal)
      .then(({ task: next }) => {
        if (!controller.signal.aborted) { setTask(next); setFocus(next?.focus ?? "GENERAL"); setLoaded(true); }
      })
      .catch(() => { if (!controller.signal.aborted) setError("未能读取准备进度，可手动重试。"); })
      .finally(() => {
        if (pending.current === controller) pending.current = null;
        if (!controller.signal.aborted) setBusy(false);
      });
    return () => controller.abort();
  }, [endpoint]);

  async function run(action: string) {
    if (pending.current) return;
    const controller = new AbortController();
    pending.current = controller;
    setBusy(true); setError("");
    try {
      const next = action === "load"
        ? (await api<{ task: Task | null }>(endpoint, "GET", undefined, controller.signal)).task
        : action === "start"
          ? await api<Task>(endpoint, "POST", undefined, controller.signal)
          : await api<Task>(`${endpoint}/${task!.id}`, "POST", { action, revision: task!.revision, focus }, controller.signal);
      if (!controller.signal.aborted) { setTask(next); setFocus(next?.focus ?? "GENERAL"); setLoaded(true); }
    } catch (e) {
      if (!controller.signal.aborted) setError(e instanceof ApiError && e.status === 409
        ? "任务状态已变化，或当前不支持此操作。可读取最新进度。"
        : "未能完成操作，可读取最新进度后重试。不影响手动咨询。");
    } finally {
      if (pending.current === controller) pending.current = null;
      if (!controller.signal.aborted) setBusy(false);
    }
  }

  const dirty = !!task && focus !== task.focus, retired = task?.state === "CANCELLED";
  const result = !dirty && task?.result;
  return <section className={styles.panel} aria-labelledby={titleId}>
    <div className={styles.heading}><h3 id={titleId}>可恢复的咨询准备</h3><span className={styles.badge}>不调用外部模型</span></div>
    <p className="note">可以先保存一个咨询重点，不必补填测量细节。再次打开同一报告，会加载已保存的进度。</p>
    <div className={styles.actions}>
      <button type="button" className="secondary" disabled={busy} onClick={() => void run("load")}>读取最新准备进度</button>
      {loaded && (!task || retired) && <button type="button" disabled={busy} onClick={() => void run("start")}>
        {retired ? "重新开始准备" : "开始或继续准备"}
      </button>}
    </div>
    {error && <p role="alert" className={styles.feedback}>{error}</p>}
    {task && <>
      <p><strong>任务 #{task.id} · {task.paused ? "已暂停" : labels[task.state]}</strong></p>
      <p className="note">报告 #{task.reportId} · 规则版本 {task.reportVersion} · 修订 {task.revision}</p>
      <ol aria-label="咨询准备步骤">
        <li>已选报告、已检查历史：{task.comparable ? "找到同场景的较早记录" : "没有用于同条件对照的历史记录"}</li>
        <li>咨询重点：{task.focus ? "已保存" : "待确认，也可直接选择通用准备"}</li>
        <li>检索与生成：{task.result ? "已完成" : "未完成"}</li>
        <li>用户审核：{task.state === "APPROVED" ? "已确认，尚未发送" : "待确认"}</li>
      </ol>
      <p className="note">本次已使用 {task.attempts}/{task.maxAttempts} 次生成额度，单次时限 {task.deadlineSeconds} 秒。</p>
      {task.state === "RUNNING" && <p className="note">正在生成；可稍后读取最新进度。</p>}
      {task.state === "FAILED" && <p className="note">上次生成未完成或已超时，有剩余额度时可重试。</p>}
      {!retired && <div className={styles.actions}>
        <button type="button" className="secondary" disabled={busy} onClick={() => void run(task.paused ? "resume" : "pause")}>{task.paused ? "恢复准备任务" : "暂停准备任务"}</button>
        <button type="button" className="secondary" disabled={busy} onClick={() => {
          if (window.confirm("确定取消本次准备？未发送的准备草稿会失效。")) void run("cancel");
        }}>取消准备任务</button>
      </div>}
      {!retired && !task.paused && task.state !== "RUNNING" && <form className={styles.knowledgeForm} onSubmit={e => { e.preventDefault(); void run("save"); }}>
        <label>这次最想向医生确认什么？<select value={focus} disabled={busy} onChange={e => setFocus(e.target.value)}>
          <option value="GENERAL">先用通用准备</option><option value="REVIEW">了解这份报告</option><option value="RECORDS">整理后续记录</option>
        </select></label>
        {dirty && task.result && <p className="note">保存新重点将使旧草稿和审核结果失效。</p>}
        <div className={styles.actions}>
          <button type="submit" disabled={busy || !dirty}>保存咨询重点</button>
          {["READY","FAILED"].includes(task.state) && <button type="button" disabled={busy || dirty || task.attempts >= task.maxAttempts}
            onClick={() => void run("generate")}>{task.state === "FAILED" ? "重试生成准备草稿" : "检索资料并生成准备草稿"}</button>}
        </div>
        {task.attempts >= task.maxAttempts && !task.result && <p className="note">本次额度用完，可手动咨询或取消后重新开始。</p>}
      </form>}
      {result && <div className={styles.knowledgeAnswer}>
        <h4>准备草稿</h4><p>{result.draft}</p>
        <h4>检索到的咨询准备资料</h4>
        {result.sources.map((source, index) => <article key={index}><p>{source.text}</p>
          <a href={source.url} target="_blank" rel="noopener noreferrer">{source.publisher} · {source.section}</a></article>)}
        <p className="note">资料版本 {result.corpusVersion}。草稿仅整理提问，不判断病情。</p>
        {task.state === "REVIEW" && <button type="button" disabled={busy || task.paused} onClick={() => void run("approve")}>确认已审核准备草稿</button>}
        {task.state === "APPROVED" && <p role="status">已审核，尚未发送。可手动复制并编辑，再决定是否向医生提交。</p>}
      </div>}
    </>}
  </section>;
}
