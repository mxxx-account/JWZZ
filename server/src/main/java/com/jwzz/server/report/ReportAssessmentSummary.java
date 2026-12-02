package com.jwzz.server.report;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.jwzz.server.indicator.DraftRuleEngine;
import com.jwzz.server.indicator.DraftRuleEngine.Finding;
import com.jwzz.server.indicator.IndicatorService;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Service;

/** Describes evidence already stored in a single immutable report; does not run rules again. */
@Service
public class ReportAssessmentSummary {
    public enum Status { ATTENTION, NO_FLAG_IN_REVIEWED_ITEMS, INSUFFICIENT }
    public enum Reason {
        UNSUPPORTED_SNAPSHOT, NO_ACTIVE_RULES, UNSUPPORTED_RULE_VERSION, MISSING_PERSONAL_CONTEXT,
        OUTSIDE_DEMO_SCOPE, MISSING_MEASUREMENT_CONTEXT, UNSUPPORTED_MEASUREMENT_CONTEXT,
        NO_RULE_FOR_ITEM, NO_RECOGNIZED_FINDING
    }
    public record Coverage(String code, boolean assessed, Reason reason) {}
    public record Evidence(String ruleCode, String label, List<String> itemCodes, String applicability,
                           String sourceTitle, String sourceUrl) {}
    public record Summary(long reportId, Status status, boolean draftPreview, String ruleVersion,
                          Reason reason, List<Coverage> coverage, List<Evidence> evidence) {}

    private enum Category {
        BP(Map.of("systolic_bp", "mmHg", "diastolic_bp", "mmHg"), "BP_CATEGORY", List.of("systolic_bp", "diastolic_bp")),
        GLUCOSE(Map.of("blood_glucose", "mmol/L", "hba1c", "%"), "FPG_CATEGORY", List.of("blood_glucose")),
        LIPID(Map.of("total_cholesterol", "mmol/L", "ldl_cholesterol", "mmol/L", "hdl_cholesterol", "mmol/L",
            "triglycerides", "mmol/L"), "TG_REFERENCE", List.of("triglycerides"));

        final Map<String, String> units;
        final String ruleCode;
        final List<String> ruleItems;
        Category(Map<String, String> units, String ruleCode, List<String> ruleItems) {
            this.units = units; this.ruleCode = ruleCode; this.ruleItems = ruleItems;
        }
    }

    private final ObjectReader reader;
    private final boolean showDraft;

    public ReportAssessmentSummary(ObjectMapper mapper, Environment environment) {
        this.reader = mapper.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        this.showDraft = environment.acceptsProfiles(Profiles.of("dev & !prod"));
    }

    Summary summarize(ReportStore.Report report) {
        JsonNode snapshot;
        Category category;
        try {
            snapshot = reader.readTree(report.content());
            if (snapshot == null || !ReportGenerationService.SNAPSHOT_SCHEMA_VERSION.equals(snapshot.path("schemaVersion").textValue()))
                return unsupported(report);
            category = Category.valueOf(snapshot.path("category").asText(""));
        } catch (JsonProcessingException | IllegalArgumentException exception) {
            return unsupported(report);
        }
        var recorded = recordedCodes(category, snapshot.path("values"));
        if (recorded.isEmpty() || (category != Category.LIPID && !recorded.containsAll(category.ruleItems)))
            return unsupported(report);

        String version = report.ruleVersion();
        if (!showDraft || "no-active-rules".equals(version))
            return insufficient(report, recorded, Reason.NO_ACTIVE_RULES, false);
        if (!DraftRuleEngine.RULE_VERSION.equals(version) || !version.equals(snapshot.path("ruleVersion").textValue())
            || !DraftRuleEngine.REVIEW_STATUS.equals(snapshot.path("rulesStatus").textValue()))
            return insufficient(report, recorded, Reason.UNSUPPORTED_RULE_VERSION, false);

        JsonNode age = snapshot.path("ageYears"), pregnant = snapshot.path("pregnant");
        if (!age.isIntegralNumber() || !age.canConvertToInt() || age.intValue() < 0 || age.intValue() > 120 || !pregnant.isBoolean())
            return insufficient(report, recorded, Reason.MISSING_PERSONAL_CONTEXT, true);
        if (age.intValue() < 18 || pregnant.booleanValue())
            return insufficient(report, recorded, Reason.OUTSIDE_DEMO_SCOPE, true);
        if (recorded.stream().noneMatch(category.ruleItems::contains))
            return insufficient(report, recorded, Reason.NO_RULE_FOR_ITEM, true);

        String context = snapshot.path("context").asText("");
        Reason limitation = contextReason(category, context);
        JsonNode interpretations = snapshot.path("interpretations");
        JsonNode matched = interpretations.isArray() && interpretations.size() == 1 ? interpretations.get(0) : null;
        Finding finding = limitation == null ? parseFinding(matched, category, version) : null;
        if (finding == null && limitation == null) limitation = Reason.NO_RECOGNIZED_FINDING;
        var coverage = new ArrayList<Coverage>();
        for (String code : recorded) {
            boolean coveredByRule = category.ruleItems.contains(code);
            coverage.add(new Coverage(code, coveredByRule && finding != null,
                coveredByRule ? limitation : Reason.NO_RULE_FOR_ITEM));
        }
        Status status = finding == Finding.ATTENTION ? Status.ATTENTION
            : finding == Finding.NO_FLAG && coverage.stream().allMatch(Coverage::assessed) ? Status.NO_FLAG_IN_REVIEWED_ITEMS
            : Status.INSUFFICIENT;
        Reason general = status == Status.INSUFFICIENT
            ? (limitation == null ? Reason.NO_RULE_FOR_ITEM : limitation) : null;
        List<Evidence> evidence = finding == null ? List.of() : List.of(new Evidence(category.ruleCode,
            matched.path("label").textValue(), category.ruleItems, matched.path("applicability").textValue(),
            matched.path("sourceTitle").textValue(), matched.path("sourceUrl").textValue()));
        return new Summary(report.id(), status, true, version, general, List.copyOf(coverage), evidence);
    }

    private static List<String> recordedCodes(Category category, JsonNode values) {
        if (!values.isArray() || values.isEmpty() || values.size() > category.units.size()) return List.of();
        var codes = new ArrayList<String>();
        var seen = new HashSet<String>();
        for (JsonNode value : values) {
            String code = value.path("code").asText("");
            String unit = category.units.get(code);
            JsonNode numeric = value.path("value");
            if (unit == null || !unit.equals(value.path("unit").textValue()) || !seen.add(code)
                || !IndicatorService.CONVERSION_VERSION.equals(value.path("conversionVersion").textValue())
                || !numeric.isNumber() || numeric.decimalValue().signum() <= 0) return List.of();
            codes.add(code);
        }
        return List.copyOf(codes);
    }

    private static Reason contextReason(Category category, String context) {
        if (context.isBlank() || IndicatorService.UNSPECIFIED_BP_CONTEXT.equals(context))
            return Reason.MISSING_MEASUREMENT_CONTEXT;
        boolean supported = switch (category) {
            case BP -> Set.of("HOME", "CLINIC").contains(context);
            case GLUCOSE -> context.equals("FASTING_PLASMA");
            case LIPID -> Set.of("FASTING", "NON_FASTING").contains(context);
        };
        return supported ? null : Reason.UNSUPPORTED_MEASUREMENT_CONTEXT;
    }

    private static Finding parseFinding(JsonNode node, Category category, String version) {
        if (node == null || !category.ruleCode.equals(node.path("ruleCode").textValue())
            || !version.equals(node.path("ruleVersion").textValue())
            || !DraftRuleEngine.REVIEW_STATUS.equals(node.path("reviewStatus").textValue())
            || !DraftRuleEngine.knownSource(category.ruleCode, node.path("sourceUrl").textValue())
            || !hasText(node.path("sourceTitle")) || !hasText(node.path("applicability")) || !hasText(node.path("label")))
            return null;
        if (!node.has("finding")) // Legacy report is decoded only by the exact version, rule code and known label.
            return DraftRuleEngine.legacyFinding(version, category.ruleCode, node.path("label").textValue()).orElse(null);
        try { return Finding.valueOf(node.path("finding").asText("")); }
        catch (IllegalArgumentException exception) { return null; }
    }

    private static boolean hasText(JsonNode node) { return node.isTextual() && !node.textValue().isBlank(); }

    private static Summary unsupported(ReportStore.Report report) {
        return insufficient(report, List.of(), Reason.UNSUPPORTED_SNAPSHOT, false);
    }

    private static Summary insufficient(ReportStore.Report report, List<String> codes, Reason reason, boolean preview) {
        return new Summary(report.id(), Status.INSUFFICIENT, preview, report.ruleVersion(), reason,
            codes.stream().map(code -> new Coverage(code, false, reason)).toList(), List.of());
    }
}
