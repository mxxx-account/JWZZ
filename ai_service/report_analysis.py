"""Strict, identifier-free request and response shapes for report explanation."""

from __future__ import annotations

import re


_READINGS = {
    "BP": {"systolic_bp": "mmHg", "diastolic_bp": "mmHg"},
    "GLUCOSE": {"blood_glucose": "mmol/L", "hba1c": "%"},
    "LIPID": {code: "mmol/L" for code in ("total_cholesterol", "ldl_cholesterol", "hdl_cholesterol", "triglycerides")},
}
_CONTEXTS = {
    "BP": ("UNSPECIFIED", "HOME", "CLINIC"),
    "GLUCOSE": ("FASTING_PLASMA", "RANDOM", "POST_MEAL", "CAPILLARY"),
    "LIPID": ("FASTING", "NON_FASTING"),
}
_STATES = ("ATTENTION", "NO_FLAG_IN_REVIEWED_ITEMS", "INSUFFICIENT")
_NEXT = ("VERIFY_READING", "VERIFY_CONTEXT", "PREPARE_QUESTION")
_NUMBER = re.compile(r"(?:0|[1-9][0-9]{0,7})(?:\.[0-9]{1,4})?")

PROMPT = """Select one or two priority readings to explain from the CURRENT panel and a next information-checking step.
Use the numeric readings, units, measurement context, and coverage supplied. The provided ruleStatus is final.
If a reading was not assessed, do not infer it is normal or abnormal. For blood pressure treat the pair as a group.
If the context is unspecified, VERIFY_CONTEXT is appropriate. For ATTENTION favor readings assessed by existing rules.
Return exactly a JSON object like {"highlights":["systolic_bp","diastolic_bp"],"next":"VERIFY_CONTEXT"}.
Only use provided reading codes. Next is VERIFY_READING, VERIFY_CONTEXT, or PREPARE_QUESTION.
Do not output prose, extra keys, medical thresholds, diagnosis, or treatment."""


def parse_input(data: object) -> dict[str, object]:
    if not isinstance(data, dict) or data.keys() != {"category", "context", "ruleStatus", "readings"}:
        raise ValueError("invalid analysis input")
    category, context, state, readings = (data[k] for k in ("category", "context", "ruleStatus", "readings"))
    if (not isinstance(category, str) or category not in _READINGS or context not in _CONTEXTS[category]
            or state not in _STATES or not isinstance(readings, list) or not 1 <= len(readings) <= 4):
        raise ValueError("invalid analysis category or context")
    present: set[str] = set()
    for item in readings:
        if not isinstance(item, dict) or item.keys() != {"code", "value", "unit", "assessed"}:
            raise ValueError("invalid analysis reading")
        code, value = item["code"], item["value"]
        if (not isinstance(code, str) or code in present or _READINGS[category].get(code) != item["unit"]
                or code not in _READINGS[category] or not isinstance(value, str) or not _NUMBER.fullmatch(value)
                or type(item["assessed"]) is not bool):
            raise ValueError("invalid analysis reading value")
        present.add(code)
    return data


def validate_plan(data: object, panel: dict[str, object]) -> dict[str, object]:
    if not isinstance(data, dict) or data.keys() != {"highlights", "next"}:
        raise ValueError("invalid analysis plan")
    highlights, next_step = data["highlights"], data["next"]
    available = {item["code"] for item in panel["readings"]}
    if (not isinstance(highlights, list) or not 1 <= len(highlights) <= 2
            or any(not isinstance(code, str) or code not in available for code in highlights)
            or len(set(highlights)) != len(highlights) or next_step not in _NEXT):
        raise ValueError("analysis outside the request scope")
    return {"highlights": highlights, "next": next_step}
