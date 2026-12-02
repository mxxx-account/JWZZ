package com.jwzz.server.report;

import java.time.LocalDateTime;
import java.sql.ResultSet;
import java.util.List;
import java.util.Optional;
import java.util.ArrayList;
import java.util.function.Predicate;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Repository;

@Repository
public class ReportStore {
    public record Report(long id, long userId, String ruleVersion, String content, LocalDateTime createdAt) {}
    public record Summary(long id, String title, String category, LocalDateTime createdAt) {}
    public record Page(List<Summary> items, long total, int page, int size) {}

    private final JdbcTemplate jdbc;
    public ReportStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public Optional<Report> findById(long id) {
        return jdbc.query("SELECT id, user_id, rule_set_version, report_json, created_at FROM assessment_report WHERE id=?",
            (rs, row) -> new Report(rs.getLong("id"), rs.getLong("user_id"), rs.getString("rule_set_version"), rs.getString("report_json"), rs.getTimestamp("created_at").toLocalDateTime()), id).stream().findFirst();
    }

    public Optional<Report> findOwnedById(long userId, long id) {
        return jdbc.query("SELECT id, user_id, rule_set_version, report_json, created_at FROM assessment_report WHERE user_id=? AND id=?",
            (rs, row) -> new Report(rs.getLong("id"), rs.getLong("user_id"), rs.getString("rule_set_version"), rs.getString("report_json"), rs.getTimestamp("created_at").toLocalDateTime()),
            userId, id).stream().findFirst();
    }

    public Optional<String> ownedCategory(long userId, long id) {
        return jdbc.queryForList("""
            SELECT COALESCE(JSON_UNQUOTE(JSON_EXTRACT(report_json, '$.category')), '')
            FROM assessment_report WHERE user_id=? AND id=?
            """, String.class, userId, id).stream().findFirst();
    }

    public Optional<Report> findByUserKey(long userId, String idempotencyKey) {
        return jdbc.query("SELECT id, user_id, rule_set_version, report_json, created_at FROM assessment_report WHERE user_id=? AND idempotency_key=?",
            (rs, row) -> new Report(rs.getLong("id"), rs.getLong("user_id"), rs.getString("rule_set_version"), rs.getString("report_json"), rs.getTimestamp("created_at").toLocalDateTime()),
            userId, idempotencyKey).stream().findFirst();
    }

    public Report saveGenerated(long userId, String entryId, String ruleVersion, String content) {
        return saveGeneratedOnce(userId, entryId, ruleVersion, content).report();
    }

    record SavedReport(Report report, boolean created) {}

    SavedReport saveGeneratedOnce(long userId, String entryId, String ruleVersion, String content) {
        boolean created = true;
        try {
            jdbc.update("INSERT INTO assessment_report (user_id, idempotency_key, rule_set_version, report_json) VALUES (?, ?, ?, ?)",
                userId, entryId, ruleVersion, content);
        } catch (DuplicateKeyException ignored) {
            // The unique (user_id, idempotency_key) index wins concurrent retries.
            created = false;
        }
        return new SavedReport(findByUserKey(userId, entryId).orElseThrow(), created);
    }

    public List<Report> ownedBy(long userId) {
        return jdbc.query("SELECT id, user_id, rule_set_version, report_json, created_at FROM assessment_report WHERE user_id=? ORDER BY id DESC",
            (rs, row) -> new Report(rs.getLong("id"), rs.getLong("user_id"), rs.getString("rule_set_version"), rs.getString("report_json"), rs.getTimestamp("created_at").toLocalDateTime()), userId);
    }

    public Page archive(long userId, String category, LocalDateTime from, LocalDateTime before,
                        Long reportId, boolean oldestFirst, int page, int size) {
        return archive(userId, category, from, before, reportId, oldestFirst, page, size, null);
    }

    Page archive(long userId, String category, LocalDateTime from, LocalDateTime before,
                 Long reportId, boolean oldestFirst, int page, int size, Predicate<Report> assessment) {
        StringBuilder where = new StringBuilder(" WHERE user_id=?");
        var parameters = new ArrayList<Object>();
        parameters.add(userId);
        if (category != null) {
            where.append(" AND JSON_UNQUOTE(JSON_EXTRACT(report_json, '$.category'))=?");
            parameters.add(category);
        }
        if (from != null) { where.append(" AND created_at>=?"); parameters.add(from); }
        if (before != null) { where.append(" AND created_at<?"); parameters.add(before); }
        if (reportId != null) { where.append(" AND id=?"); parameters.add(reportId); }
        String direction = oldestFirst ? "ASC" : "DESC";
        String orderBy = " ORDER BY created_at " + direction + ", id " + direction;
        if (assessment != null) return archiveWithAssessment(where.toString(), orderBy, parameters, page, size, assessment);
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM assessment_report" + where, Long.class, parameters.toArray());
        var pageParameters = new ArrayList<>(parameters);
        pageParameters.add(size);
        pageParameters.add(page * size);
        var items = jdbc.query("SELECT id, created_at, JSON_UNQUOTE(JSON_EXTRACT(report_json, '$.title')) AS title, "
                + "JSON_UNQUOTE(JSON_EXTRACT(report_json, '$.category')) AS category FROM assessment_report"
                + where + orderBy + " LIMIT ? OFFSET ?",
            (rs, row) -> new Summary(rs.getLong("id"), rs.getString("title"), rs.getString("category"),
                rs.getTimestamp("created_at").toLocalDateTime()), pageParameters.toArray());
        return new Page(items, count == null ? 0 : count, page, size);
    }

    private Page archiveWithAssessment(String where, String orderBy, List<Object> parameters,
                                       int page, int size, Predicate<Report> assessment) {
        String sql = """
            SELECT id, user_id, rule_set_version, report_json, created_at,
              JSON_UNQUOTE(JSON_EXTRACT(report_json, '$.title')) AS title,
              JSON_UNQUOTE(JSON_EXTRACT(report_json, '$.category')) AS category
            FROM assessment_report
            """ + where + orderBy;
        var items = new ArrayList<Summary>(size);
        long offset = (long) page * size;
        long[] count = {0};
        jdbc.query(connection -> {
            var statement = connection.prepareStatement(sql, ResultSet.TYPE_FORWARD_ONLY, ResultSet.CONCUR_READ_ONLY);
            // MySQL streams these already owner-scoped snapshots. Only the requested page is retained.
            statement.setFetchSize(Integer.MIN_VALUE);
            for (int i = 0; i < parameters.size(); i++) statement.setObject(i + 1, parameters.get(i));
            return statement;
        }, (RowCallbackHandler) row -> {
            var report = new Report(row.getLong("id"), row.getLong("user_id"), row.getString("rule_set_version"),
                row.getString("report_json"), row.getTimestamp("created_at").toLocalDateTime());
            if (!assessment.test(report)) return;
            if (count[0] >= offset && items.size() < size)
                items.add(new Summary(report.id(), row.getString("title"), row.getString("category"), report.createdAt()));
            count[0]++;
        });
        return new Page(List.copyOf(items), count[0], page, size);
    }

    public List<Report> latestByCategory(long userId) {
        var result = new ArrayList<Report>();
        for (String category : List.of("BP", "GLUCOSE", "LIPID")) {
            result.addAll(jdbc.query("SELECT id, user_id, rule_set_version, report_json, created_at FROM assessment_report "
                + "WHERE user_id=? AND JSON_UNQUOTE(JSON_EXTRACT(report_json, '$.category'))=? ORDER BY id DESC LIMIT 1",
                (rs, row) -> new Report(rs.getLong("id"), rs.getLong("user_id"), rs.getString("rule_set_version"),
                    rs.getString("report_json"), rs.getTimestamp("created_at").toLocalDateTime()), userId, category));
        }
        return result;
    }

    public List<Report> sharedWith(long doctorId) {
        return jdbc.query("""
            SELECT r.id, r.user_id, r.rule_set_version, r.report_json, r.created_at FROM assessment_report r
            WHERE EXISTS (SELECT 1 FROM report_access_grant g WHERE g.report_id=r.id AND g.doctor_id=? AND g.revoked_at IS NULL)
               OR EXISTS (SELECT 1 FROM active_consultation_share s WHERE s.report_id=r.id AND s.doctor_id=?)
            ORDER BY r.id DESC
            """, (rs, row) -> new Report(rs.getLong("id"), rs.getLong("user_id"), rs.getString("rule_set_version"),
            rs.getString("report_json"), rs.getTimestamp("created_at").toLocalDateTime()), doctorId, doctorId);
    }

    public boolean activeGrant(long reportId, long doctorId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS (SELECT 1 FROM report_access_grant WHERE report_id=? AND doctor_id=? AND revoked_at IS NULL)
                OR EXISTS (SELECT 1 FROM active_consultation_share WHERE report_id=? AND doctor_id=?)
            """, Boolean.class, reportId, doctorId, reportId, doctorId));
    }

    public List<Long> activeDoctorIds(long reportId) {
        return jdbc.queryForList("SELECT doctor_id FROM report_access_grant WHERE report_id=? AND revoked_at IS NULL", Long.class, reportId);
    }

    public void grant(long reportId, long doctorId) {
        jdbc.update("INSERT INTO report_access_grant (report_id, doctor_id) VALUES (?, ?) ON DUPLICATE KEY UPDATE revoked_at=NULL, granted_at=CURRENT_TIMESTAMP", reportId, doctorId);
    }

    public void revoke(long reportId, long doctorId) {
        jdbc.update("UPDATE report_access_grant SET revoked_at=CURRENT_TIMESTAMP WHERE report_id=? AND doctor_id=? AND revoked_at IS NULL", reportId, doctorId);
    }

}
