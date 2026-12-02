package com.jwzz.server.report;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/** No model-authored text, diagnosis, fabricated numbers, or treatment enters the report. */
final class ReportAiPlan {
    private ReportAiPlan() {}

    enum Next { VERIFY_READING, VERIFY_CONTEXT, PREPARE_QUESTION }
    record Reading(String code, String value, String unit, boolean assessed) {}
    record Input(String category, String context, ReportAssessmentSummary.Status ruleStatus, List<Reading> readings) {}
    record Plan(List<String> highlights, Next next, String model) {}

    private static final Map<String, String> NAMES = Map.of(
        "systolic_bp", "收缩压", "diastolic_bp", "舒张压", "blood_glucose", "血糖", "hba1c", "糖化血红蛋白",
        "triglycerides", "甘油三酯", "total_cholesterol", "总胆固醇", "ldl_cholesterol", "LDL 胆固醇",
        "hdl_cholesterol", "HDL 胆固醇");

    static Optional<Plan> read(JsonNode json, Input input) {
        if (!json.isObject() || json.size() != 3 || !json.path("next").isTextual()
            || !json.path("model").isTextual() || !json.path("highlights").isArray())
            return Optional.empty();
        var choices = json.get("highlights");
        String model = json.get("model").textValue();
        if (choices.isEmpty() || choices.size() > 2 || !model.matches("[!-~]{1,200}"))
            return Optional.empty();
        var allowed = input.readings().stream().map(Reading::code).toList();
        var highlights = new ArrayList<String>();
        for (var choice : choices) {
            String code = choice.textValue();
            if (code == null || !allowed.contains(code) || highlights.contains(code)) return Optional.empty();
            highlights.add(code);
        }
        try {
            return Optional.of(new Plan(List.copyOf(highlights), Next.valueOf(json.get("next").textValue()), model));
        } catch (IllegalArgumentException invalid) {
            return Optional.empty();
        }
    }

    static String render(Plan plan, Input input) {
        var readings = input.readings().stream().collect(Collectors.toMap(Reading::code, reading -> reading));
        var selected = plan.highlights().stream().map(readings::get)
            .map(reading -> NAMES.get(reading.code()) + " " + reading.value() + " " + reading.unit())
            .collect(Collectors.joining("、"));
        String rule = switch (input.ruleStatus()) {
            case ATTENTION -> "本次记录中有项目触发了研发参考提示，不代表疾病诊断。";
            case NO_FLAG_IN_REVIEWED_ITEMS -> "已检查项目未触发提示，但这不能说明整体健康或排除疾病。";
            case INSUFFICIENT -> "现有规则不能给出结论，未评估不等于正常。";
        };
        String next = switch (plan.next()) {
            case VERIFY_READING -> "可先对照原始记录核对数值和单位。";
            case VERIFY_CONTEXT -> "可核对本次测量条件；不清楚时不要补填猜测。";
            case PREPARE_QUESTION -> "如果准备咨询，可带上原始记录，询问这些数值应如何理解。";
        };
        return "本次可先核对：" + selected + "。" + rule + next;
    }
}
