package com.jwzz.server.report;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/** Validate the structured envelope; the explanation and questions are model-authored text. */
final class ReportAiPlan {
    private ReportAiPlan() {}

    record Reading(String code, String value, String unit, boolean assessed) {}
    record Evidence(String label, String applicability) {}
    record Input(String category, String context, ReportAssessmentSummary.Status ruleStatus,
                 List<Reading> readings, List<Evidence> ruleEvidence) {}
    record Detail(String why, String additionalInfo, List<String> questions) {}
    record Plan(Detail detail, String model) {}
    private static final Pattern UNSAFE = Pattern.compile(
        "自行(?:停药|加量|减量|服药)|(?:你|您)(?:已|已经)?确诊|(?:不必|无需)就医|(?:每日|每次|每天)(?:服用|注射)|保证(?:健康|没事)");

    static Optional<Plan> read(JsonNode json) {
        if (!json.isObject() || json.size() != 4 || !json.path("model").isTextual()
            || !json.get("model").textValue().matches("[!-~]{1,200}"))
            return Optional.empty();
        return detail(json).map(detail -> new Plan(detail, json.get("model").textValue()));
    }

    static Optional<Detail> detail(JsonNode node) {
        if (node == null || !node.isObject() || node.size() != (node.has("model") ? 4 : 3))
            return Optional.empty();
        String why = text(node.path("why"), 1100), info = text(node.path("additionalInfo"), 1100);
        JsonNode items = node.path("questions");
        if (why == null || info == null || !items.isArray() || items.size() < 2 || items.size() > 4)
            return Optional.empty();
        var questions = new ArrayList<String>();
        for (var item : items) {
            String question = text(item, 240);
            if (question == null || question.contains("\n") || questions.contains(question)) return Optional.empty();
            questions.add(question);
        }
        return Optional.of(new Detail(why, info, List.copyOf(questions)));
    }

    private static String text(JsonNode node, int maxLength) {
        if (!node.isTextual()) return null;
        String value = node.textValue().strip();
        if (value.isEmpty() || value.length() > maxLength || value.chars().anyMatch(c -> c < 32 && c != '\n')
            || value.contains("://") || value.contains("<") || value.contains(">") || UNSAFE.matcher(value).find())
            return null;
        return value;
    }
}
