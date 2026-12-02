"use client";

import { useEffect, useRef, useState, type FormEvent } from "react";
import { api, type IndicatorCatalog, type IndicatorEntryResponse, type Report } from "@/lib/api";
import styles from "./indicator-panel.module.css";

type Category = "BP" | "GLUCOSE" | "LIPID";
type TimeMode = "now" | "past";
type PersonalDetails = { age: string; pregnancy: "" | "NO" | "YES" };
export type SavedDetails = { age: string; pregnancy: "NO" | "YES" };
const emptyDetails: PersonalDetails = { age: "", pregnancy: "" };
const categories: { id: Category; label: string }[] = [
  { id: "BP", label: "血压" }, { id: "GLUCOSE", label: "血糖" }, { id: "LIPID", label: "血脂" },
];
type Field = { code: string; label: string; unit: "mmHg" | "%" | "mmol/L"; optional?: boolean };
const fields: Record<Category, Field[]> = {
  BP: [{ code: "systolic_bp", label: "收缩压", unit: "mmHg" }, { code: "diastolic_bp", label: "舒张压", unit: "mmHg" }],
  GLUCOSE: [{ code: "blood_glucose", label: "血糖", unit: "mmol/L" }, { code: "hba1c", label: "糖化血红蛋白", unit: "%", optional: true }],
  LIPID: [{ code: "total_cholesterol", label: "总胆固醇", unit: "mmol/L", optional: true }, { code: "ldl_cholesterol", label: "LDL 胆固醇", unit: "mmol/L", optional: true }, { code: "hdl_cholesterol", label: "HDL 胆固醇", unit: "mmol/L", optional: true }, { code: "triglycerides", label: "甘油三酯", unit: "mmol/L", optional: true }],
};
const contexts: Record<Category, { value: string; label: string }[]> = {
  BP: [],
  GLUCOSE: [{ value: "FASTING_PLASMA", label: "空腹实验室血浆" }, { value: "RANDOM", label: "随机实验室血糖" }, { value: "POST_MEAL", label: "餐后血糖" }, { value: "CAPILLARY", label: "指尖血糖" }],
  LIPID: [{ value: "FASTING", label: "空腹实验室血脂" }, { value: "NON_FASTING", label: "非空腹实验室血脂" }],
};
function localDateTime() {
  const date = new Date();
  const two = (value: number) => String(value).padStart(2, "0");
  return `${date.getFullYear()}-${two(date.getMonth() + 1)}-${two(date.getDate())}T${two(date.getHours())}:${two(date.getMinutes())}`;
}

export function IndicatorPanel({ rememberedDetails, onSaved, onGenerated, beforeGenerate }: {
  rememberedDetails: SavedDetails | null;
  onSaved: (details: SavedDetails | null) => void;
  onGenerated: (reportId: number) => void;
  beforeGenerate: (ageYears: number, signal?: AbortSignal) => Promise<boolean>;
}) {
  const [category, setCategory] = useState<Category>("BP");
  const [context, setContext] = useState("");
  const [timeMode, setTimeMode] = useState<TimeMode>("now");
  const [pastTime, setPastTime] = useState("");
  const [todayDetails, setTodayDetails] = useState<PersonalDetails>(rememberedDetails ?? emptyDetails);
  const [pastDetails, setPastDetails] = useState<PersonalDetails>(emptyDetails);
  const [detailsOpen, setDetailsOpen] = useState(!rememberedDetails);
  const [showHba1c, setShowHba1c] = useState(false);
  const [input, setInput] = useState<Record<string, string>>({});
  const [units, setUnits] = useState<Record<string, string>>({});
  const [result, setResult] = useState<IndicatorEntryResponse | null>(null);
  const [error, setError] = useState("");
  const [fieldErrors, setFieldErrors] = useState<Record<string, string>>({});
  const [busy, setBusy] = useState<"save" | "report" | null>(null);
  const [catalog, setCatalog] = useState<IndicatorCatalog | null>(null);
  const pending = useRef<AbortController | null>(null);
  const savedHeading = useRef<HTMLHeadingElement>(null);
  const activeFields = fields[category].filter(field => field.code !== "hba1c" || showHba1c);
  const activeContexts = contexts[category];
  const details = timeMode === "now" ? todayDetails : pastDetails;

  useEffect(() => {
    const controller = new AbortController();
    api<IndicatorCatalog>("/api/public/indicators", "GET", undefined, controller.signal).then(setCatalog).catch(() => {});
    return () => controller.abort();
  }, []);
  useEffect(() => () => pending.current?.abort(), []);
  useEffect(() => { if (result) savedHeading.current?.focus(); }, [result]);

  function clearError(...keys: string[]) {
    setError("");
    setFieldErrors(previous => Object.fromEntries(Object.entries(previous).filter(([key]) => !keys.includes(key))));
  }

  function changeTimeMode(next: TimeMode) {
    if (next === timeMode) return;
    setTimeMode(next);
    setDetailsOpen(next === "past" || !todayDetails.age || !todayDetails.pregnancy);
    clearError("measuredAt", "ageYears", "pregnancy");
  }

  function updateDetails(next: PersonalDetails) {
    if (timeMode === "now") setTodayDetails(next);
    else setPastDetails(next);
  }

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (pending.current || result) return;
    setError("");
    const measuredAt = timeMode === "now" ? localDateTime() : pastTime;
    const ageYears = details.age.trim();
    const errors: Record<string, string> = {};
    if (!measuredAt || Number.isNaN(new Date(measuredAt).getTime())) errors.measuredAt = "请选择有效的测量时间。";
    else if (new Date(measuredAt).getTime() > Date.now()) errors.measuredAt = "测量时间不能晚于当前时间。";
    if (!/^\d{1,3}$/.test(ageYears) || Number(ageYears) > 120)
      errors.ageYears = "年龄应为 0–120 岁的整数。";
    if (!details.pregnancy) errors.pregnancy = "请选择测量时的妊娠状态。";
    if (activeContexts.length && !activeContexts.some(item => item.value === context))
      errors.context = "请按实际情况选择测量条件。";
    for (const field of activeFields) {
      const raw = input[field.code]?.trim() ?? "";
      if (!raw) { if (!field.optional) errors[field.code] = `请填写${field.label}。`; continue; }
      if (!/^\d+(?:\.\d{1,4})?$/.test(raw) || Number(raw) <= 0)
        errors[field.code] = `${field.label}须为正数，最多保留 4 位小数。`;
      else if (field.code === "systolic_bp" && (Number(raw) < 40 || Number(raw) > 350))
        errors[field.code] = "收缩压仅接受 40–350 mmHg；这是录入校验范围，不是医学正常范围。";
      else if (field.code === "diastolic_bp" && (Number(raw) < 20 || Number(raw) > 350))
        errors[field.code] = "舒张压仅接受 20–350 mmHg；这是录入校验范围，不是医学正常范围。";
    }
    if (category === "BP" && input.systolic_bp && input.diastolic_bp
      && Number(input.systolic_bp) <= Number(input.diastolic_bp))
      errors.systolic_bp = `${errors.systolic_bp ? `${errors.systolic_bp} ` : ""}收缩压应高于舒张压。`;
    if (category === "LIPID" && fields.LIPID.every(field => !input[field.code]?.trim()))
      errors.values = "请至少填写一项血脂指标。";
    setFieldErrors(errors);
    if (Object.keys(errors).length) {
      if (errors.ageYears || errors.pregnancy) setDetailsOpen(true);
      setError("请检查标红的字段，指标尚未保存。");
      return;
    }
    if (!details.pregnancy) return;
    const controller = new AbortController();
    pending.current = controller;
    setBusy("save");
    try {
      const values = Object.fromEntries(activeFields.filter(field => input[field.code]?.trim()).map(field => [field.code, {
        value: Number(input[field.code]), unit: units[field.code] ?? field.unit,
      }]));
      const created = await api<IndicatorEntryResponse>("/api/indicators", "POST", {
        category, measuredAt, ...(category === "BP" ? {} : { context }), ageYears: Number(ageYears),
        pregnant: details.pregnancy === "YES", values,
      }, controller.signal);
      if (controller.signal.aborted) return;
      setResult(created);
      onSaved(timeMode === "now" ? { age: ageYears, pregnancy: details.pregnancy } : null);
    } catch (error) {
      if (!controller.signal.aborted) setError(error instanceof Error ? error.message : "保存失败，请核对输入。");
    } finally {
      if (pending.current === controller) pending.current = null;
      if (!controller.signal.aborted) setBusy(null);
    }
  }

  async function generateReport() {
    if (!result || pending.current) return;
    const controller = new AbortController();
    pending.current = controller;
    setBusy("report"); setError("");
    try {
      if (!await beforeGenerate(Number(details.age), controller.signal)) return;
      const report = await api<Report>("/api/reports", "POST", { entryId: result.entryId }, controller.signal);
      if (!controller.signal.aborted) onGenerated(report.id);
    } catch (error) {
      if (!controller.signal.aborted) setError(`指标已保存，报告未能打开。可重试生成，或在「最近录入」查看。${error instanceof Error ? ` ${error.message}` : ""}`);
    } finally {
      if (pending.current === controller) pending.current = null;
      if (!controller.signal.aborted) setBusy(null);
    }
  }

  function continueEntry() {
    setResult(null); setError(""); setFieldErrors({});
    setInput({}); setContext(""); setShowHba1c(false);
    setTimeMode("now"); setPastTime(""); setPastDetails(emptyDetails);
    setTodayDetails(rememberedDetails ?? emptyDetails);
    setDetailsOpen(!rememberedDetails);
  }

  return <section className={`workspace-panel indicator-panel ${styles.panel}`}>
    <div className={styles.header}>
      <h1>录入体检指标</h1>
      <p className="note">仅展示研发参考规则，不提供诊断或患病概率。</p>
    </div>
    {!result && <form onSubmit={submit} noValidate>
      <fieldset className={styles.form} disabled={busy !== null} aria-label="体检指标录入">
        <div className={styles.categories} role="group" aria-label="指标分类">{categories.map(item =>
          <button type="button" aria-pressed={category === item.id} key={item.id} onClick={() => {
            if (category !== item.id) { setCategory(item.id); setContext(""); setFieldErrors({}); setError(""); }
          }}>{item.label}</button>)}</div>
        <div className={styles.columns}>
        <div className={styles.readings}>
          <div className={styles.readingHeading}><h3>测量数值</h3><p className="note">按设备或体检单上的数值和单位填写。{category === "LIPID" && "至少填写一项。"}</p></div>
          <div className={styles.grid}>{activeFields.map(field => <div className={`value-field ${styles.value}`} key={field.code}>
            <label htmlFor={`entry-${field.code}`}>{field.label}{field.optional && category !== "LIPID" ? "（可选）" : ""}</label>
            <div className={styles.valueControl}>
              <input id={`entry-${field.code}`} type="number" inputMode="decimal" step="any" min="0.0001" required={!field.optional}
                placeholder="—" aria-invalid={Boolean(fieldErrors[field.code])}
                aria-describedby={fieldErrors[field.code] ? `error-${field.code}` : field.unit === "mmol/L" ? undefined : `unit-${field.code}`}
                value={input[field.code] ?? ""} onChange={event => {
                  setInput(previous => ({ ...previous, [field.code]: event.target.value }));
                  clearError(field.code, "values", ...(category === "BP" ? ["systolic_bp"] : []));
                }} />
              {field.unit === "mmol/L"
                ? <select aria-label={`${field.label}单位`} value={units[field.code] ?? field.unit} onChange={event => setUnits(previous => ({ ...previous, [field.code]: event.target.value }))}>
                  <option value="mmol/L">mmol/L</option><option value="mg/dL">mg/dL</option>
                </select>
                : <span id={`unit-${field.code}`}>{field.unit}</span>}
            </div>
            {fieldErrors[field.code] && <span className="field-error" id={`error-${field.code}`}>{fieldErrors[field.code]}</span>}
          </div>)}</div>
          {fieldErrors.values && <p className="field-error">{fieldErrors.values}</p>}
          {category === "GLUCOSE" && !showHba1c && <button type="button" className={styles.lightButton}
            onClick={() => setShowHba1c(true)}>＋ 添加糖化血红蛋白（可选）</button>}
        </div>
        <div className={styles.metadata}>
        {activeContexts.length > 0 ? <label className={styles.control}>测量条件
          <select required value={context} aria-invalid={Boolean(fieldErrors.context)} aria-describedby={fieldErrors.context ? "entry-context-error" : undefined}
            onChange={event => { setContext(event.target.value); clearError("context"); }}>
            <option value="" disabled>请选择实际测量条件</option>
            {activeContexts.map(item => <option key={item.value} value={item.value}>{item.label}</option>)}
          </select>
          {fieldErrors.context && <span className="field-error" id="entry-context-error">{fieldErrors.context}</span>}
        </label> : <div><h3>测量条件</h3><p className="note">血压录入无需选择测量条件。</p></div>}
          <div className={styles.metadataTitle}><h3>测量时间</h3><div className={styles.timeModes} role="group" aria-label="测量时间方式">
            <button type="button" aria-pressed={timeMode === "now"} onClick={() => changeTimeMode("now")}>刚刚测量</button>
            <button type="button" aria-pressed={timeMode === "past"} onClick={() => changeTimeMode("past")}>补录旧记录</button>
          </div></div>
          {timeMode === "past" && <label className={styles.control}>选择测量时间
            <input type="datetime-local" required aria-invalid={Boolean(fieldErrors.measuredAt)} aria-describedby={fieldErrors.measuredAt ? "entry-time-error" : undefined}
              value={pastTime} onChange={event => { setPastTime(event.target.value); clearError("measuredAt"); }} />
            {fieldErrors.measuredAt && <span id="entry-time-error" className="field-error">{fieldErrors.measuredAt}</span>}
          </label>}
          <div className={styles.metadataTitle}><div><h3>测量时的个人信息</h3>
            <p className="note">{details.age && details.pregnancy
              ? `${details.age} 岁 · ${details.pregnancy === "YES" ? "处于妊娠期" : "未处于妊娠期"}`
              : "请填写本次测量时的年龄和妊娠状态。"}</p></div>
            <button type="button" className={styles.lightButton} aria-expanded={detailsOpen} aria-controls="entry-personal-fields"
              onClick={() => setDetailsOpen(open => !open)}>{detailsOpen ? "收起" : "修改"}</button>
          </div>
          <div hidden={!detailsOpen} id="entry-personal-fields">
            <div className={styles.grid}>
              <label className={styles.control}>测量时年龄
                <input type="number" inputMode="numeric" min="0" max="120" required value={details.age} aria-invalid={Boolean(fieldErrors.ageYears)}
                  aria-describedby={fieldErrors.ageYears ? "entry-age-error" : undefined}
                  onChange={event => { updateDetails({ ...details, age: event.target.value }); clearError("ageYears"); }} />
                {fieldErrors.ageYears && <span id="entry-age-error" className="field-error">{fieldErrors.ageYears}</span>}
              </label>
              <label className={styles.control}>测量时是否处于妊娠期
                <select required aria-invalid={Boolean(fieldErrors.pregnancy)} aria-describedby={fieldErrors.pregnancy ? "entry-pregnancy-error" : undefined}
                  value={details.pregnancy} onChange={event => { updateDetails({ ...details, pregnancy: event.target.value as PersonalDetails["pregnancy"] }); clearError("pregnancy"); }}>
                  <option value="" disabled>请选择</option><option value="NO">否</option><option value="YES">是</option>
                </select>
                {fieldErrors.pregnancy && <span id="entry-pregnancy-error" className="field-error">{fieldErrors.pregnancy}</span>}
              </label>
            </div>
            <p className="note">{timeMode === "now" ? "已保存的本次信息可在本页面继续录入时沿用。" : "补录按当时情况填写，不会覆盖当前录入的信息。"}</p>
          </div>
        </div>
        </div>
        {error && <p role="alert" className="error-notice">{error}</p>}
        <button type="submit" className={styles.save}>{busy === "save" ? "保存中…" : "保存记录"}</button>
      </fieldset>
    </form>}
    {result && <div className="preview-result">
      <h3 ref={savedHeading} tabIndex={-1}>指标已保存</h3>
      <div className={styles.resultActions}>
        <button type="button" disabled={busy !== null} onClick={generateReport}>{busy === "report" ? "生成中…" : "生成报告"}</button>
        <button type="button" disabled={busy !== null} className={styles.lightButton} onClick={continueEntry}>继续录入</button>
      </div>
      {error && <p role="alert" className="error-notice">{error}</p>}
      <p>规则状态：待临床审核；以下仅为本地开发预览。</p>
      <ul>{result.values.map(value => <li key={value.code}>{activeFields.find(field => field.code === value.code)?.label ?? value.code}：{value.rawValue} {value.rawUnit} → {value.value} {value.unit}</li>)}</ul>
      {result.draftInterpretations.length === 0 && <p>这组指标目前没有适用的研发参考规则；记录仍已保存。“没有规则”不代表数值安全，若读数异常或身体不适，请联系医疗人员。</p>}
      {result.draftInterpretations.length > 0 && <details><summary>展开研发参考规则</summary>
      {result.draftInterpretations.map(item => <article key={item.ruleCode}>
        <h4>{item.label}</h4><p>{item.explanation}</p><p className="note">适用范围：{item.applicability} · 规则版本：{item.ruleVersion} · 状态：待临床审核</p>
        <a href={item.sourceUrl} target="_blank" rel="noreferrer">查看来源：{item.sourceTitle}</a>
      </article>)}
      </details>}
    </div>}
    {catalog && <details className={`catalog-help ${styles.help}`}><summary>指标填写说明</summary>
      <ul>{catalog.items.map(item => <li key={item.code}><strong>{item.name}</strong>（{item.unit}）：{item.description}</li>)}</ul>
      <small>说明版本：{catalog.version}</small>
    </details>}
  </section>;
}
