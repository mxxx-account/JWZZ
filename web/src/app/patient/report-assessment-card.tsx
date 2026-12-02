"use client";

import { useEffect, useState } from "react";
import { api, type Report } from "@/lib/api";
import { ReportContent } from "../report-content";
import { ReportAiReadout } from "./report-ai";
import styles from "./report-assessment-card.module.css";

const reasons = {
  UNSUPPORTED_SNAPSHOT: "这份报告的版本或记录格式暂不支持摘要。",
  NO_ACTIVE_RULES: "当前没有可用于这份报告的有效规则。",
  UNSUPPORTED_RULE_VERSION: "当前不能识别这份快照的规则版本。",
  MISSING_PERSONAL_CONTEXT: "报告缺少适用范围所需的信息。",
  OUTSIDE_DEMO_SCOPE: "本次记录不适用现有的非妊娠成年人研发规则。",
  MISSING_MEASUREMENT_CONTEXT: "这次没有记录可用于判读的测量条件。",
  UNSUPPORTED_MEASUREMENT_CONTEXT: "现有规则不覆盖这次测量条件。",
  NO_RULE_FOR_ITEM: "现有规则没有覆盖相应的已记录指标。",
  NO_RECOGNIZED_FINDING: "快照没有可用于摘要的规则结论。",
} as const;
const outcomes = {
  ATTENTION: {
    title: "有指标需要关注",
    context: "本次记录触发了研发参考提示。单次测量不能作为诊断。",
    next: "可以核对原记录上的数值、单位和测量条件，再决定是否向医生咨询。",
  },
  NO_FLAG_IN_REVIEWED_ITEMS: {
    title: "已检查项目中未见提示",
    context: "仅表示本次已检查项目未触发提示，不代表整体健康，也不能排除疾病。",
    next: "可继续按原有安排记录，查看同条件的历史趋势。",
  },
  INSUFFICIENT: {
    title: "暂不能判断",
    context: "没有评估或未覆盖，不等于没有风险。",
    next: "可核对原始记录；如果知道测量背景，可以在咨询问题中补充。不知道也可以直接咨询。",
  },
} as const;
const labels: Record<string, string> = {
  systolic_bp: "收缩压", diastolic_bp: "舒张压", blood_glucose: "血糖", hba1c: "糖化血红蛋白",
  total_cholesterol: "总胆固醇", ldl_cholesterol: "LDL 胆固醇",
  hdl_cholesterol: "HDL 胆固醇", triglycerides: "甘油三酯",
};
type Reason = keyof typeof reasons;
type Summary = {
  reportId: number;
  status: keyof typeof outcomes;
  draftPreview: boolean;
  ruleVersion: string;
  reason?: Reason | null;
  coverage: { code: string; assessed: boolean; reason?: Reason | null }[];
  evidence: { ruleCode: string; label: string; itemCodes: string[]; applicability: string; sourceTitle: string; sourceUrl: string }[];
};
const nameList = (codes: string[]) => codes.map(code => labels[code] ?? code).join("、");

export function ReportAssessmentCard({ report, onViewTrends, onUseQuestion, busy }: {
  report: Report; onViewTrends: () => void; onUseQuestion: (question: string) => void; busy: boolean;
}) {
  const [summary, setSummary] = useState<Summary | null>(null);
  const [unavailable, setUnavailable] = useState(false);
  const [attempt, setAttempt] = useState(0);
  useEffect(() => {
    const controller = new AbortController();
    api<Summary>(`/api/reports/${report.id}/summary`, "GET", undefined, controller.signal).then(result => {
      if (controller.signal.aborted) return;
      if (result.reportId !== report.id || !outcomes[result.status]) setUnavailable(true);
      else setSummary(result);
    }).catch(() => { if (!controller.signal.aborted) setUnavailable(true); });
    return () => controller.abort();
  }, [report.id, attempt]);

  const outcome = summary && outcomes[summary.status];
  const assessed = summary?.coverage.filter(item => item.assessed).map(item => item.code) ?? [];
  const unassessed = summary?.coverage.filter(item => !item.assessed).map(item => item.code) ?? [];
  return <div className={styles.assessment}>
    <div className={styles.readout} aria-live="polite">
      {summary && outcome ? <>
        <div className={styles.headline}>
          <strong className={styles.badge} data-status={summary.status}>{outcome.title}</strong>
          {summary.draftPreview && <span className="note">研发演示 · 规则待临床审核</span>}
        </div>
        {summary.reason && <p>{reasons[summary.reason]}</p>}
        <ReportAiReadout reportId={report.id} ruleStatus={summary.status} fallback={<p className="note">{outcome.context}</p>}
          onUseQuestion={onUseQuestion} busy={busy} />
        {summary.coverage.length > 0 && <dl className={styles.coverage}>
          <div><dt>已检查的记录</dt><dd>{assessed.length ? nameList(assessed) : "无"}</dd></div>
          <div><dt>未评估的记录</dt><dd>{unassessed.length ? nameList(unassessed) : "无（仅限本报告已填项目）"}</dd></div>
        </dl>}
      </> : unavailable ? <div>
        <p>报告摘要暂时无法加载。仍可查看原始记录或咨询医生。</p>
        <button className={styles.quiet} type="button" onClick={() => { setUnavailable(false); setAttempt(value => value + 1); }}>重试摘要</button>
      </div> : <p className="note">正在加载报告摘要…</p>}
    </div>
    {summary && outcome && <>
      <details className={styles.details}>
        <summary>查看依据与覆盖范围</summary>
        <p className="note">快照规则版本：{summary.ruleVersion} · 本摘要不重新计算历史报告。</p>
        {summary.evidence.map(item => <article key={item.ruleCode} className={styles.evidence}>
          <strong>{nameList(item.itemCodes)}：{item.label}</strong>
          <p className="note">适用范围：{item.applicability}</p>
          <a href={item.sourceUrl} target="_blank" rel="noreferrer">规则来源：{item.sourceTitle}</a>
        </article>)}
        {!summary.evidence.length && <p className="note">没有可用于结论的规则依据。</p>}
        {summary.coverage.filter(item => !item.assessed && item.reason).map(item =>
          <p key={item.code}>{labels[item.code] ?? item.code}：{item.reason && reasons[item.reason]}</p>)}
      </details>
      <div className={styles.next}>
        <h4>下一步</h4><p>{outcome.next}</p>
        {summary.status === "NO_FLAG_IN_REVIEWED_ITEMS"
          ? <button className={styles.quiet} type="button" onClick={onViewTrends}>查看同类指标趋势</button>
          : <a href={`#consultation-report-${report.id}`}>就这份报告咨询</a>}
      </div>
    </>}
    <details className={styles.details}>
      <summary>查看原始记录</summary>
      <ReportContent report={report} showRules={false} />
    </details>
  </div>;
}
