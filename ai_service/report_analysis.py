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
_NUMBER = re.compile(r"(?:0|[1-9][0-9]{0,7})(?:\.[0-9]{1,4})?")
_UNSAFE_DIRECTIVE = re.compile(r"(?:自行(?:停药|加量|减量|服药)|(?:你|您)(?:已|已经)?确诊|(?:不必|无需)就医|(?:每日|每次|每天)(?:服用|注射)|保证(?:健康|没事))")

PROMPT = """你是体检报告的解释助手。请用自然、具体的中文，根据本次数据撰写解读，不要只复述状态、套通用模板或返回选项编号。
必须输出一个 JSON 对象，形状示例：
{"why":"用本报告的数值和规则依据解释意义。","additionalInfo":"说明缺什么信息、为什么需要以及怎样整理。","questions":["可以直接发给医生的一条问题？","另一条针对本次报告的具体问题？"]}
示例只是字段格式，不要复述示例。why 和 additionalInfo 各用一至三小段，问题写两至四条互不重复的自然问句。
why：点名本次主要指标、准确引用有用的数值和单位，解释适用规则和此次结果的意义。ATTENTION 时解释为什么值得关注、可向医生核实什么；
NO_FLAG_IN_REVIEWED_ITEMS 时解释仅本次所评估的项目未触发提示，不能从中推断整体健康；
INSUFFICIENT 时说明为何无法下结论、哪些信息可能影响判断。没有规则证据时要说清局限。
additionalInfo：结合本报告说明哪些测量条件、同条件历史记录、原始报告或其他背景有帮助，以及原因；
没有提供的信息只能作为待核对项，不能当成已知事实。questions：给出具体、通俗、可编辑的第一人称咨询问句。
ruleStatus 和 ruleEvidence 是既有依据，不得重新分级。没评估的指标不能写成正常或异常，不编造阈值、病史、出处、疾病概率；
不做确诊、不提供药物剂量或改变用药方案，不用安抚语替代评估，不建议依赖平台等待急症响应。
只输出 JSON 及纯文本，不生成链接、HTML、Markdown、额外字段，也不请求执行任何操作。"""


def parse_input(data: object) -> dict[str, object]:
    if not isinstance(data, dict) or data.keys() != {"category", "context", "ruleStatus", "readings", "ruleEvidence"}:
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
    evidence = data["ruleEvidence"]
    if (not isinstance(evidence, list) or len(evidence) > 3
            or any(not isinstance(item, dict) or item.keys() != {"label", "applicability"}
                   or any(not isinstance(value, str) or not 1 <= len(value) <= 200 for value in item.values())
                   for item in evidence)):
        raise ValueError("invalid rule evidence")
    return data


def _text(value: object, maximum: int) -> str:
    if not isinstance(value, str):
        raise ValueError("expected analysis text")
    value = value.strip()
    if (not 1 <= len(value) <= maximum
            or any(ord(char) < 32 and char != "\n" for char in value)
            or "://" in value or "<" in value or ">" in value or _UNSAFE_DIRECTIVE.search(value)):
        raise ValueError("invalid analysis text")
    return value


def validate_analysis(data: object) -> dict[str, object]:
    if not isinstance(data, dict) or data.keys() != {"why", "additionalInfo", "questions"}:
        raise ValueError("invalid analysis shape")
    questions = data["questions"]
    if not isinstance(questions, list) or not 2 <= len(questions) <= 4:
        raise ValueError("invalid question list")
    cleaned = [_text(question, 240) for question in questions]
    if len(set(cleaned)) != len(cleaned) or any("\n" in question for question in cleaned):
        raise ValueError("invalid question")
    return {"why": _text(data["why"], 1_100), "additionalInfo": _text(data["additionalInfo"], 1_100), "questions": cleaned}
