package com.jwzz.server.indicator;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

@Component
public class DraftRuleEngine {
    public static final String RULE_VERSION = "draft-2026-01";
    public static final String REVIEW_STATUS = "AWAITING_CLINICAL_REVIEW";
    public enum Finding { ATTENTION, NO_FLAG }
    public record Interpretation(String ruleCode, String ruleVersion, String reviewStatus,
                                 String label, String explanation, String applicability,
                                 String sourceTitle, String sourceUrl, Finding finding) {}
    private static final String BP_SOURCE = "AHA/ACC 2025 High Blood Pressure Guideline";
    private static final String BP_URL = "https://professional.heart.org/en/science-news/2025-high-blood-pressure-guideline/top-things-to-know";
    private static final String GLUCOSE_SOURCE = "ADA Standards of Care in Diabetes—2026, Diagnosis and Classification";
    private static final String GLUCOSE_URL = "https://diabetesjournals.org/care/article/49/Supplement_1/S27/163926";
    private static final String TG_SOURCE = "American Heart Association, What Your Cholesterol Levels Mean";
    private static final String TG_URL = "https://www.heart.org/en/health-topics/cholesterol/about-cholesterol/what-your-cholesterol-levels-mean";

    // This exact vocabulary also decodes snapshots produced before finding was persisted.
    private enum Band {
        BP_VERY_HIGH("BP_CATEGORY", "读数极高，需复测并尽快联系医疗人员", Finding.ATTENTION),
        BP_TWO("BP_CATEGORY", "高血压 2 级参考区间", Finding.ATTENTION),
        BP_ONE("BP_CATEGORY", "高血压 1 级参考区间", Finding.ATTENTION),
        BP_ELEVATED("BP_CATEGORY", "血压升高参考区间", Finding.ATTENTION),
        BP_REFERENCE("BP_CATEGORY", "正常参考区间", Finding.NO_FLAG),
        FPG_HIGH("FPG_CATEGORY", "达到 ADA 空腹血浆血糖高值参考界限", Finding.ATTENTION),
        FPG_INTERMEDIATE("FPG_CATEGORY", "处于 ADA 空腹血浆血糖中间参考区间", Finding.ATTENTION),
        FPG_REFERENCE("FPG_CATEGORY", "低于 ADA 空腹血浆血糖中间区间起点", Finding.NO_FLAG),
        TG_ELEVATED("TG_REFERENCE", "甘油三酯不低于常用参考界限", Finding.ATTENTION),
        TG_REFERENCE("TG_REFERENCE", "甘油三酯低于常用参考界限", Finding.NO_FLAG);

        private final String code;
        private final String label;
        private final Finding finding;
        Band(String code, String label, Finding finding) {
            this.code = code; this.label = label; this.finding = finding;
        }
    }

    public static java.util.Optional<Finding> legacyFinding(String version, String code, String label) {
        if (!RULE_VERSION.equals(version)) return java.util.Optional.empty();
        return java.util.Arrays.stream(Band.values()).filter(band -> band.code.equals(code) && band.label.equals(label))
            .findFirst().map(band -> band.finding);
    }

    public static boolean knownSource(String code, String url) {
        return switch (code) {
            case "BP_CATEGORY" -> BP_URL.equals(url);
            case "FPG_CATEGORY" -> GLUCOSE_URL.equals(url);
            case "TG_REFERENCE" -> TG_URL.equals(url);
            default -> false;
        };
    }

    public List<Interpretation> evaluate(IndicatorService.PreparedEntry entry) {
        var request = entry.request();
        if (request.ageYears() < 18 || request.pregnant()) return List.of();
        Map<String, IndicatorService.NormalizedValue> values = entry.values().stream()
            .collect(Collectors.toMap(IndicatorService.NormalizedValue::code, value -> value));
        List<Interpretation> result = new ArrayList<>();
        if (request.category().equals("BP") && ("HOME".equals(request.context()) || "CLINIC".equals(request.context()))) {
            BigDecimal systolic = values.get("systolic_bp").value();
            BigDecimal diastolic = values.get("diastolic_bp").value();
            if (systolic.compareTo(new BigDecimal("90")) < 0 || diastolic.compareTo(new BigDecimal("60")) < 0)
                return List.of(); // AHA high-BP categories must not label unusually low readings "normal".
            Band band = systolic.compareTo(new BigDecimal("180")) > 0 || diastolic.compareTo(new BigDecimal("120")) > 0
                ? Band.BP_VERY_HIGH
                : systolic.compareTo(new BigDecimal("140")) >= 0 || diastolic.compareTo(new BigDecimal("90")) >= 0
                ? Band.BP_TWO
                : systolic.compareTo(new BigDecimal("130")) >= 0 || diastolic.compareTo(new BigDecimal("80")) >= 0
                ? Band.BP_ONE
                : systolic.compareTo(new BigDecimal("120")) >= 0 ? Band.BP_ELEVATED : Band.BP_REFERENCE;
            result.add(draft(band, "仅按这一次读数对照 AHA 成人分类，不能据此确诊。若读数极高或出现不适，请及时寻求医疗帮助。",
                "非妊娠成年人；单次家庭或诊室血压，仅供参考", BP_SOURCE, BP_URL));
        }
        if (request.category().equals("GLUCOSE") && request.context().equals("FASTING_PLASMA")) {
            IndicatorService.NormalizedValue glucose = values.get("blood_glucose");
            BigDecimal mgdl = glucose.rawUnit().equals("mg/dL") ? glucose.rawValue()
                : glucose.value().multiply(new BigDecimal("18.0182"));
            if (mgdl.compareTo(new BigDecimal("70")) < 0) return List.of(); // The FPG high-range table does not interpret low glucose.
            Band band = mgdl.compareTo(new BigDecimal("126")) >= 0 ? Band.FPG_HIGH
                : mgdl.compareTo(new BigDecimal("100")) >= 0 ? Band.FPG_INTERMEDIATE : Band.FPG_REFERENCE;
            result.add(draft(band, "只适用于实验室空腹血浆血糖；单次自填数值不能确诊或排除糖尿病，需由医疗人员结合复检和其他信息判断。",
                "非妊娠成年人；空腹实验室血浆，非指尖血糖", GLUCOSE_SOURCE, GLUCOSE_URL));
        }
        if (request.category().equals("LIPID") && values.containsKey("triglycerides")) {
            IndicatorService.NormalizedValue tg = values.get("triglycerides");
            BigDecimal mgdl = tg.rawUnit().equals("mg/dL") ? tg.rawValue()
                : tg.value().multiply(new BigDecimal("88.57"));
            Band band = mgdl.compareTo(new BigDecimal("150")) >= 0 ? Band.TG_ELEVATED : Band.TG_REFERENCE;
            result.add(draft(band, "AHA 将低于 150 mg/dL 视作通常正常；甘油三酯须结合其他血脂和个人风险由医生解读。",
                "非妊娠成年人；实验室血脂检查", TG_SOURCE, TG_URL));
        }
        return List.copyOf(result);
    }

    private Interpretation draft(Band band, String explanation, String applicability, String source, String url) {
        return new Interpretation(band.code, RULE_VERSION, REVIEW_STATUS, band.label, explanation, applicability, source, url, band.finding);
    }
}
