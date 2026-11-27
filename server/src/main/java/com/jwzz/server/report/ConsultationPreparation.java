package com.jwzz.server.report;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jwzz.server.auth.UserStore;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class ConsultationPreparation {
    static final int MAX_ATTEMPTS = 3;
    static final int DEADLINE_SECONDS = 10;
    private static final String COLUMNS = """
        SELECT id, report_id, report_version, measurement_context, comparable, focus,
        CASE WHEN state='RUNNING' AND deadline<=UTC_TIMESTAMP(6) THEN 'FAILED' ELSE state END AS effective_state,
        paused, revision, attempts, result_json FROM consultation_preparation
        """;
    public record Result(String draft, String corpusVersion, String topicId, List<ReportKnowledge.Passage> sources) {}
    public record Task(long id, long reportId, String reportVersion, String context, boolean comparable,
        String focus, String state, boolean paused, int revision, int attempts,
        int maxAttempts, int deadlineSeconds, int externalCallLimit, Result result) {}
    private final JdbcTemplate jdbc;
    private final ReportStore reports;
    private final ReportEvidenceService evidence;
    private final ReportKnowledge knowledge;
    private final ObjectMapper mapper;

    public ConsultationPreparation(JdbcTemplate jdbc, ReportStore reports, ReportEvidenceService evidence,
                                   ReportKnowledge knowledge, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.reports = reports;
        this.evidence = evidence;
        this.knowledge = knowledge;
        this.mapper = mapper;
    }

    public Task latest(UserStore.User actor, long reportId) {
        owned(actor, reportId);
        return query(" WHERE user_id=? AND report_id=? ORDER BY id DESC LIMIT 1", actor.id(), reportId);
    }

    public Task start(UserStore.User actor, long reportId) {
        var report = owned(actor, reportId);
        var current = query(" WHERE user_id=? AND active_report_id=?", actor.id(), reportId);
        if (current != null) return current;
        var records = evidence.forOwner(actor, reportId);
        if (records.current() == null) throw conflict("该报告快照暂不支持准备任务。");
        try {
            jdbc.update("""
                INSERT INTO consultation_preparation (report_id,user_id,report_version,measurement_context,comparable)
                VALUES (?,?,?,?,?)
                """, reportId, actor.id(), report.ruleVersion(), records.current().context(),
                records.status() == ReportEvidenceService.Status.AVAILABLE);
        } catch (DuplicateKeyException concurrentStart) {
            // Only the unique active-report slot wins; the loser reads that same task.
        }
        return latest(actor, reportId);
    }

    public Task act(UserStore.User actor, long reportId, long id, int revision, String action, String focus) {
        owned(actor, reportId);
        var task = requireTask(actor.id(), reportId, id);
        if (task.revision() != revision) throw conflict("任务已更新，请读取最新进度。");
        if ("CANCELLED".equals(task.state())) throw conflict("任务已取消。");
        return switch (action) {
            case "save" -> save(actor.id(), task, focus);
            case "pause" -> update(actor.id(), task, """
                paused=TRUE, state=CASE WHEN state='RUNNING' THEN 'READY' ELSE state END, deadline=NULL
                """);
            case "resume" -> update(actor.id(), task, "paused=FALSE");
            case "cancel" -> update(actor.id(), task, "state='CANCELLED', paused=FALSE, deadline=NULL, result_json=NULL");
            case "approve" -> {
                if (task.paused() || !"REVIEW".equals(task.state())) throw conflict("当前没有可确认的草稿。");
                yield update(actor.id(), task, "state='APPROVED'");
            }
            case "generate" -> generate(actor.id(), task);
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "未知的任务操作。");
        };
    }

    private Task save(long user, Task task, String focus) {
        if (task.paused()) throw conflict("请先恢复任务。");
        if (focus == null || !Set.of("GENERAL", "REVIEW", "RECORDS").contains(focus))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择咨询重点，或选择通用准备。");
        if (Objects.equals(focus, task.focus())) return task;
        requireUpdated(jdbc.update("""
            UPDATE consultation_preparation SET focus=?,state='READY',revision=revision+1,
                deadline=NULL,result_json=NULL WHERE id=? AND user_id=? AND revision=?
            """, focus, task.id(), user, task.revision()));
        return requireTask(user, task.reportId(), task.id());
    }

    private Task generate(long user, Task task) {
        if (task.paused() || !Set.of("READY", "FAILED").contains(task.state())) throw conflict("请先保存补充条件，或等待当前生成结束。");
        if (task.attempts() >= MAX_ATTEMPTS) throw conflict("本次任务的生成次数已用完。");
        requireUpdated(jdbc.update("""
            UPDATE consultation_preparation SET state='RUNNING', revision=revision+1, attempts=attempts+1,
                deadline=TIMESTAMPADD(SECOND, ?, UTC_TIMESTAMP(6)), result_json=NULL
            WHERE id=? AND user_id=? AND revision=?
            """, DEADLINE_SECONDS, task.id(), user, task.revision()));
        int runningRevision = task.revision() + 1;
        var retrieved = knowledge.forTopic("bp-consultation-prep");
        if (!"ANSWERED".equals(retrieved.status())) {
            jdbc.update("""
                UPDATE consultation_preparation SET state='FAILED',deadline=NULL,revision=revision+1
                WHERE id=? AND user_id=? AND revision=? AND state='RUNNING'
                """, task.id(), user, runningRevision);
        } else {
            String draft = render(task);
            String result = encode(new Result(draft, retrieved.corpusVersion(), retrieved.topic().id(), retrieved.passages()));
            // No locks held during retrieval; stale, timed-out or cancelled results cannot be published.
            jdbc.update("""
                UPDATE consultation_preparation SET state='REVIEW',revision=revision+1,deadline=NULL,result_json=?
                WHERE id=? AND user_id=? AND revision=? AND state='RUNNING' AND deadline>UTC_TIMESTAMP(6)
                """, result, task.id(), user, runningRevision);
        }
        return requireTask(user, task.reportId(), task.id());
    }

    private static String render(Task task) {
        String question = switch (task.focus()) {
            case "REVIEW" -> "看这份报告时，您希望我优先说明哪些情况？";
            case "RECORDS" -> "如果我想整理后续记录，您希望我保留哪些信息？";
            default -> "我想整理和您讨论的问题，您希望我补充哪些资料？";
        };
        return "医生您好，想请您帮我看看这份血压报告。"
            + (task.comparable() ? "还有较早的同场景记录，是否适合一起参考？" : "")
            + question;
    }

    private Task update(long user, Task task, String assignments) {
        requireUpdated(jdbc.update("UPDATE consultation_preparation SET " + assignments
            + ",revision=revision+1 WHERE id=? AND user_id=? AND revision=?", task.id(), user, task.revision()));
        return requireTask(user, task.reportId(), task.id());
    }

    private Task requireTask(long user, long report, long id) {
        var task = query(" WHERE id=? AND user_id=? AND report_id=?", id, user, report);
        if (task == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return task;
    }

    private Task query(String suffix, Object... args) {
        return jdbc.query(COLUMNS + suffix, (rs, row) -> new Task(
            rs.getLong("id"), rs.getLong("report_id"), rs.getString("report_version"), rs.getString("measurement_context"),
            rs.getBoolean("comparable"), rs.getString("focus"), rs.getString("effective_state"),
            rs.getBoolean("paused"), rs.getInt("revision"), rs.getInt("attempts"), MAX_ATTEMPTS, DEADLINE_SECONDS,
            0, decode(rs.getString("result_json"))), args).stream().findFirst().orElse(null);
    }

    private ReportStore.Report owned(UserStore.User actor, long reportId) {
        if (!"USER".equals(actor.role())) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return reports.findOwnedById(actor.id(), reportId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    private String encode(Result result) {
        try { return mapper.writeValueAsString(result); }
        catch (JsonProcessingException e) { throw new IllegalStateException("无法保存准备草稿", e); }
    }
    private Result decode(String result) {
        if (result == null) return null;
        try { return mapper.readValue(result, Result.class); }
        catch (JsonProcessingException e) { throw new IllegalStateException("无法读取准备草稿", e); }
    }
    private void requireUpdated(int rows) {
        if (rows != 1) throw conflict("任务已更新，请读取最新进度。");
    }
    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
