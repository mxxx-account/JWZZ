package com.jwzz.server.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.jwzz.server.auth.DoctorDirectoryStore;
import com.jwzz.server.auth.UserStore;
import com.jwzz.server.common.RequestRateLimiter;
import com.jwzz.server.indicator.IndicatorService;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** The model proposes names, never arguments, and never receives tool results. */
@Service
public class ReportToolAgent {
    enum Tool { CURRENT_REPORT, COMPARABLE_HISTORY, APPROVED_KNOWLEDGE, SPECIALTY_DIRECTORY, PREPARATION_CHECKLIST }
    enum Focus {
        REVIEW(Tool.APPROVED_KNOWLEDGE, "bp-consultation-prep"),
        RECORDS(Tool.COMPARABLE_HISTORY, "bp-comparable-records"),
        DIRECTORY(Tool.SPECIALTY_DIRECTORY, "bp-consultation-prep");
        private final Tool required;
        private final String topic;
        Focus(Tool required, String topic) { this.required = required; this.topic = topic; }
    }
    enum Planner { LOCAL, MODEL, DISABLED, RATE_LIMITED, UNAVAILABLE }
    enum HistoryStatus { FOUND, NOT_COMPARABLE, NO_MATCH }
    record Step(Tool tool, boolean returnedEvidence) {}
    record History(HistoryStatus status, ReportEvidenceService.Reading previous) {}
    record Result(long reportId, Planner planner, List<Step> steps, ReportEvidenceService.Reading current,
                  History history, ReportKnowledge.Answer knowledge, List<String> specialties, List<String> checklist) {}

    private static final Logger LOG = LoggerFactory.getLogger(ReportToolAgent.class);
    private final ReportEvidenceService evidence;
    private final ReportKnowledge knowledge;
    private final DoctorDirectoryStore doctors;
    private final ReportDraftModelGateway model;
    private final RequestRateLimiter limiter;
    private final boolean enableModel;

    public ReportToolAgent(ReportEvidenceService evidence, ReportKnowledge knowledge, DoctorDirectoryStore doctors,
                           ReportDraftModelGateway model, RequestRateLimiter limiter,
                           @Value("${app.agent.model-enabled}") boolean enableModel) {
        this.evidence = evidence;
        this.knowledge = knowledge;
        this.doctors = doctors;
        this.model = model;
        this.limiter = limiter;
        this.enableModel = enableModel;
    }

    static Optional<List<Tool>> parsePlan(JsonNode json, Focus focus) {
        if (json == null || !json.isObject() || json.size() != 1) return Optional.empty();
        JsonNode items = json.path("tools");
        if (!items.isArray() || items.size() < 3 || items.size() > Tool.values().length) return Optional.empty();
        var tools = new ArrayList<Tool>();
        for (JsonNode item : items) {
            if (!item.isTextual()) return Optional.empty();
            try { tools.add(Tool.valueOf(item.textValue())); }
            catch (IllegalArgumentException exception) { return Optional.empty(); }
        }
        return validPlan(tools, focus) ? Optional.of(List.copyOf(tools)) : Optional.empty();
    }

    private static boolean validPlan(List<Tool> tools, Focus focus) {
        return tools.size() >= 3 && tools.size() <= Tool.values().length
            && tools.get(0) == Tool.CURRENT_REPORT && tools.get(tools.size() - 1) == Tool.PREPARATION_CHECKLIST
            && tools.contains(focus.required) && tools.stream().distinct().count() == tools.size();
    }

    Result run(UserStore.User actor, long reportId, Focus focus, boolean useModel) {
        // No external call before the report is checked. This does not fetch historical records.
        requireCurrent(actor, reportId);
        Planner planner = Planner.LOCAL;
        List<Tool> plan = List.of(Tool.CURRENT_REPORT, focus.required, Tool.PREPARATION_CHECKLIST);
        if (useModel) {
            planner = enableModel ? Planner.UNAVAILABLE : Planner.DISABLED;
            if (enableModel) {
                try {
                    // Share the paid-call budget with the existing report-draft feature.
                    limiter.check("report-draft-model", actor.id(), 5);
                    var selected = model.selectTools(focus).filter(tools -> validPlan(tools, focus));
                    if (selected.isPresent()) {
                        plan = selected.get();
                        planner = Planner.MODEL;
                    }
                } catch (ResponseStatusException exception) {
                    if (!exception.getStatusCode().equals(HttpStatus.TOO_MANY_REQUESTS)) throw exception;
                    planner = Planner.RATE_LIMITED;
                }
            }
        }

        var steps = new ArrayList<Step>();
        var checklist = new ArrayList<String>();
        ReportEvidenceService.Reading current = null;
        History history = null;
        ReportKnowledge.Answer sources = null;
        List<String> specialties = null;
        for (Tool tool : plan) {
            // Fix the principal and report in server code, including after waiting on the model.
            current = requireCurrent(actor, reportId);
            boolean returnedEvidence = switch (tool) {
                case CURRENT_REPORT -> true;
                case COMPARABLE_HISTORY -> {
                    var comparison = evidence.forOwner(actor, reportId);
                    var previous = comparison.previous();
                    var status = previous != null ? HistoryStatus.FOUND : IndicatorService.UNSPECIFIED_BP_CONTEXT.equals(current.context())
                        ? HistoryStatus.NOT_COMPARABLE : HistoryStatus.NO_MATCH;
                    history = new History(status, previous);
                    yield previous != null;
                }
                case APPROVED_KNOWLEDGE -> {
                    sources = knowledge.forTopic(focus.topic);
                    yield !sources.passages().isEmpty();
                }
                case SPECIALTY_DIRECTORY -> {
                    specialties = doctors.listedSpecialties();
                    yield !specialties.isEmpty();
                }
                case PREPARATION_CHECKLIST -> {
                    checklist.add("想请医生看看本次血压报告，并确认还需要我补充哪些信息。");
                    if (history != null) checklist.add(switch (history.status()) {
                        case FOUND -> "我整理了一次同场景的早期记录，想确认两次记录是否适合一起查看。";
                        case NOT_COMPARABLE -> "本次报告未记录测量场景，不把其他记录当作同条件对照。";
                        case NO_MATCH -> "暂未找到更早的同场景记录，想确认咨询时应带哪些材料。";
                    });
                    if (sources != null && !sources.passages().isEmpty())
                        checklist.add("我已整理相关资料，想请医生确认哪些记录对本次咨询有帮助。");
                    if (specialties != null) checklist.add(specialties.isEmpty()
                        ? "目录暂未列出可选科室，可在咨询前先确认接诊科室。"
                        : "我会查看目录中的科室，再自行选择咨询对象。");
                    yield true;
                }
            };
            steps.add(new Step(tool, returnedEvidence));
        }
        // Minimal trace: no report/account IDs, readings, or provider response body.
        LOG.info("Report tool agent planner={} steps={}", planner, steps);
        return new Result(reportId, planner, List.copyOf(steps), current, history, sources, specialties, List.copyOf(checklist));
    }

    private ReportEvidenceService.Reading requireCurrent(UserStore.User actor, long reportId) {
        var current = evidence.currentForOwner(actor, reportId).current();
        if (current == null)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "仅支持可读取的血压报告。");
        return current;
    }
}
