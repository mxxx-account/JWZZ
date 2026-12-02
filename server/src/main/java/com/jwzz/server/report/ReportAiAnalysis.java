package com.jwzz.server.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class ReportAiAnalysis {
    static final String CONSENT_VERSION = "deepseek-report-v1";
    record Preference(boolean available, boolean decided, boolean enabled, String consentVersion) {}
    record View(long reportId, String status, String content, ReportAiPlan.Detail detail,
                String model, String ruleVersion, LocalDateTime finishedAt) {}
    private record Consent(boolean enabled, String version, long revision) {
        boolean active() { return enabled && CONSENT_VERSION.equals(version); }
    }
    record Job(long reportId, long userId, long consentRevision) {}

    private final JdbcTemplate jdbc;
    private final boolean enabled;
    private final ReportStore reports;
    private final ReportAssessmentSummary summaries;
    private final ObjectMapper mapper;
    private final ReportDraftModelGateway gateway;

    ReportAiAnalysis(JdbcTemplate jdbc, @Value("${app.report-ai.enabled:false}") boolean enabled,
                     ReportStore reports, ReportAssessmentSummary summaries, ObjectMapper mapper,
                     ReportDraftModelGateway gateway) {
        this.jdbc = jdbc; this.enabled = enabled; this.reports = reports; this.summaries = summaries;
        this.mapper = mapper; this.gateway = gateway;
    }

    Preference preference(long userId) {
        var decision = consent(userId, false).filter(row -> CONSENT_VERSION.equals(row.version()));
        return new Preference(enabled, decision.isPresent(), decision.map(Consent::active).orElse(false), CONSENT_VERSION);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Preference choose(long userId, boolean allow, String version) {
        if (!CONSENT_VERSION.equals(version) || (allow && !enabled))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请刷新 AI 解读设置后重试。");
        jdbc.update("""
            INSERT INTO report_ai_preference(user_id,enabled,consent_version,revision) VALUES (?,FALSE,?,0)
            ON DUPLICATE KEY UPDATE user_id=user_id
            """, userId, CONSENT_VERSION);
        Consent before = consent(userId, true).orElseThrow();
        if (before.revision() == 0 || before.enabled() != allow || !before.version().equals(version)) {
            jdbc.update("""
                UPDATE report_ai_preference SET enabled=?,consent_version=?,revision=revision+1,changed_at=CURRENT_TIMESTAMP(6)
                WHERE user_id=?
                """, allow, version, userId);
            if (!allow || !before.version().equals(version)) {
                jdbc.update("""
                    UPDATE report_ai_analysis SET status='CANCELLED',content=NULL,detail_json=NULL,model=NULL,finished_at=CURRENT_TIMESTAMP(6)
                    WHERE user_id=? AND status<>'CANCELLED'
                    """, userId);
            }
        }
        return preference(userId);
    }

    private Optional<Consent> consent(long userId, boolean lock) {
        return jdbc.query("SELECT enabled,consent_version,revision FROM report_ai_preference WHERE user_id=?" +
            (lock ? " FOR UPDATE" : ""), (row, n) -> new Consent(row.getBoolean(1), row.getString(2), row.getLong(3)), userId)
            .stream().findFirst();
    }

    void enqueue(ReportStore.Report report, ReportGenerationService.Snapshot snapshot) {
        if (!enabled || snapshot.ageYears() == null || snapshot.ageYears() < 18) return;
        consent(report.userId(), true).filter(Consent::active).ifPresent(approval -> jdbc.update("""
            INSERT INTO report_ai_analysis(report_id,user_id,consent_revision,status,rule_version)
            VALUES (?,?,?,'QUEUED',?)
            """, report.id(), report.userId(), approval.revision(), report.ruleVersion()));
    }

    View read(long userId, long reportId) {
        var report = reports.findOwnedById(userId, reportId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return jdbc.query("""
            SELECT status,content,detail_json,model,rule_version,finished_at FROM report_ai_analysis WHERE report_id=? AND user_id=?
            """, (row, n) -> {
                var detail = decodeDetail(row.getString("detail_json"));
                var text = detail == null ? row.getString("content") : detail.why();
                String state = row.getString("status");
                return new View(reportId, "DONE".equals(state) && text == null ? "FAILED" : state, text, detail,
                    row.getString("model"), row.getString("rule_version"), row.getObject("finished_at", LocalDateTime.class));
            }, reportId, userId).stream().findFirst()
            .orElseGet(() -> new View(reportId, enabled ? "NOT_REQUESTED" : "DISABLED", null, null, null, report.ruleVersion(), null));
    }

    private ReportAiPlan.Detail decodeDetail(String text) {
        if (text == null) return null;
        try {
            return ReportAiPlan.detail(mapper.readTree(text)).orElse(null);
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            return null;
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Optional<Job> claim() {
        if (!enabled) return Optional.empty();
        // Do not automatically send the same health data twice if the previous delivery was uncertain.
        jdbc.update("""
            UPDATE report_ai_analysis SET status='FAILED',finished_at=CURRENT_TIMESTAMP(6)
            WHERE (status='RUNNING' AND started_at<CURRENT_TIMESTAMP(6)-INTERVAL 1 MINUTE)
               OR (status='QUEUED' AND created_at<CURRENT_TIMESTAMP(6)-INTERVAL 10 MINUTE)
            """);
        var next = jdbc.query("""
            SELECT report_id,user_id,consent_revision FROM report_ai_analysis
            WHERE status='QUEUED' ORDER BY report_id LIMIT 1 FOR UPDATE SKIP LOCKED
            """, (row, n) -> new Job(row.getLong(1), row.getLong(2), row.getLong(3))).stream().findFirst();
        next.ifPresent(job -> jdbc.update("""
            UPDATE report_ai_analysis SET status='RUNNING',started_at=CURRENT_TIMESTAMP(6) WHERE report_id=?
            """, job.reportId()));
        return next;
    }

    private boolean authorized(Job job, boolean lock) {
        return consent(job.userId(), lock).filter(row -> row.active() && row.revision() == job.consentRevision()).isPresent();
    }

    Optional<ReportAiPlan.Plan> call(Job job) {
        var input = input(job);
        if (input.isEmpty() || !authorized(job, false)) return Optional.empty();
        return gateway.analyze(input.get());
    }

    private Optional<ReportAiPlan.Input> input(Job job) {
        var snapshot = reports.findOwnedById(job.userId(), job.reportId());
        if (snapshot.isEmpty()) return Optional.empty();
        try {
            var report = snapshot.get();
            var recorded = mapper.readValue(report.content(), ReportGenerationService.Snapshot.class);
            if (!ReportGenerationService.SNAPSHOT_SCHEMA_VERSION.equals(recorded.schemaVersion())
                || recorded.ageYears() == null || recorded.ageYears() < 18) return Optional.empty();
            var summary = summaries.summarize(report);
            var assessed = summary.coverage().stream().filter(ReportAssessmentSummary.Coverage::assessed)
                .map(ReportAssessmentSummary.Coverage::code).toList();
            return Optional.of(new ReportAiPlan.Input(recorded.category(), recorded.context(), summary.status(),
                recorded.values().stream().map(value -> new ReportAiPlan.Reading(value.code(),
                    value.value().stripTrailingZeros().toPlainString(), value.unit(), assessed.contains(value.code()))).toList(),
                summary.evidence().stream().map(e -> new ReportAiPlan.Evidence(e.label(), e.applicability())).toList()));
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            return Optional.empty();
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void finish(Job job, Optional<ReportAiPlan.Plan> plan) {
        boolean allowed = authorized(job, true);
        var saved = allowed ? plan : Optional.<ReportAiPlan.Plan>empty();
        jdbc.update("""
            UPDATE report_ai_analysis SET status=?,content=NULL,detail_json=?,model=?,finished_at=CURRENT_TIMESTAMP(6)
            WHERE report_id=? AND status='RUNNING'
            """, !allowed ? "CANCELLED" : saved.isPresent() ? "DONE" : "FAILED",
            saved.map(result -> mapper.valueToTree(result.detail()).toString()).orElse(null),
            saved.map(ReportAiPlan.Plan::model).orElse(null), job.reportId());
    }
}
