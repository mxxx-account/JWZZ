"use client";

import { useState } from "react";
import type { Doctor, Report, Specialty } from "@/lib/api";
import { specialtyHint, specialtyLabels } from "@/lib/specialty";

type PresenceFilter = "ALL" | "ONLINE" | "OFFLINE";

export function DoctorChooser({ report, doctors, selectedId, busy, onSelect }: {
  report: Report;
  doctors: Doctor[];
  selectedId: number | null;
  busy: boolean;
  onSelect: (doctorId: number) => void;
}) {
  const [specialty, setSpecialty] = useState<Specialty | "ALL">("ALL");
  const [presence, setPresence] = useState<PresenceFilter>("ALL");
  const [query, setQuery] = useState("");
  const search = query.trim().toLowerCase();
  const hint = specialtyHint(report, [report]);
  const options = doctors.filter(doctor => (specialty === "ALL" || doctor.specialty === specialty)
    && (!search || doctor.email.toLowerCase().includes(search) || doctor.displayName.toLowerCase().includes(search))
    && (presence === "ALL" || (presence === "ONLINE" ? doctor.online : !doctor.online)))
    .sort((a, b) => Number(b.specialty === hint.primary) - Number(a.specialty === hint.primary) || Number(b.online) - Number(a.online));

  return <div className="doctor-chooser">
    <div className="specialty-hint"><span className="badge">科室选择提示</span><strong>可咨询{specialtyLabels[hint.primary]}</strong><p>{hint.explanation}</p><small>只根据当前报告给出方向，不判断病情轻重，也不会替你选择医生。</small></div>
    <div className="doctor-filters" aria-label="筛选医生科室">
      {(["ALL", "GENERAL", "CARDIOLOGY", "ENDOCRINOLOGY"] as (Specialty | "ALL")[]).map(item => <button type="button" key={item} className={specialty === item ? "active" : ""} onClick={() => setSpecialty(item)}>{item === "ALL" ? "全部" : specialtyLabels[item]}</button>)}
    </div>
    <div className="consultation-doctor-filters"><label className="doctor-presence-filter">医生在线状态
      <select value={presence} onChange={event => setPresence(event.target.value as PresenceFilter)}>
        <option value="ALL">全部</option><option value="ONLINE">在线</option><option value="OFFLINE">离线</option>
      </select>
    </label><label>查找医生<input type="search" value={query} onChange={event => setQuery(event.target.value)} placeholder="姓名或注册邮箱" /></label></div>
    {options.length > 0 && <p className="doctor-list-hint">共 {options.length} 位医生；可在下方列表内滚动查看更多。</p>}
    <div className="doctor-options" role="region" aria-label="医生列表，可滚动" tabIndex={0}>{options.map(doctor => <button type="button" key={doctor.id} className={`doctor-option ${selectedId === doctor.id ? "selected" : ""}`} aria-pressed={selectedId === doctor.id} disabled={busy} onClick={() => onSelect(doctor.id)}>
      <span className="doctor-option-main"><span className="doctor-avatar" aria-hidden="true">{doctor.displayName.slice(0, 1)}</span>
      <span className="doctor-option-text"><strong>{doctor.displayName}</strong><small>{doctor.email}</small><small>{specialtyLabels[doctor.specialty]}</small></span></span>
      <span className="doctor-option-meta"><span className={`presence ${doctor.online ? "online" : ""}`}>{doctor.online ? "在线" : "离线"}</span>
      {doctor.specialty === hint.primary && <em>推荐科室</em>}</span>
    </button>)}</div>
    {options.length === 0 && <p className="note">没有匹配的医生。可以清空搜索或调整筛选。</p>}
  </div>;
}
