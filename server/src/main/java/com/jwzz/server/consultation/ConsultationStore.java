package com.jwzz.server.consultation;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

@Repository
public class ConsultationStore {
    public record Consultation(long id, long reportId, long userId, Long targetDoctorId,
                               String question, String status, Long claimedDoctorId, String answer, LocalDateTime createdAt,
                               LocalDateTime claimedAt, LocalDateTime answeredAt, String shareStatus) {}

    private static final RowMapper<Consultation> ROW = (rs, row) -> new Consultation(
        rs.getLong("id"), rs.getLong("report_id"), rs.getLong("user_id"),
        rs.getObject("target_doctor_id", Long.class), rs.getString("question"),
        rs.getString("status"), rs.getObject("claimed_doctor_id", Long.class), rs.getString("answer"),
        rs.getTimestamp("created_at").toLocalDateTime(),
        rs.getTimestamp("claimed_at") == null ? null : rs.getTimestamp("claimed_at").toLocalDateTime(),
        rs.getTimestamp("answered_at") == null ? null : rs.getTimestamp("answered_at").toLocalDateTime(),
        rs.getString("submission_key") == null ? "LEGACY" : rs.getTimestamp("share_revoked_at") == null ? "SHARED" : "REVOKED");

    private final JdbcTemplate jdbc;
    public ConsultationStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public Consultation create(long reportId, long userId, long doctorId, String question) {
        return insert(reportId, userId, doctorId, question, null);
    }

    public Consultation createShared(long reportId, long userId, long doctorId, String question, String submissionKey) {
        return insert(reportId, userId, doctorId, question, java.util.Objects.requireNonNull(submissionKey));
    }

    private Consultation insert(long reportId, long userId, long doctorId, String question, String submissionKey) {
        var key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var statement = connection.prepareStatement(
                "INSERT INTO consultation_request (report_id, user_id, target_doctor_id, question, submission_key) VALUES (?, ?, ?, ?, ?)",
                java.sql.Statement.RETURN_GENERATED_KEYS);
            statement.setLong(1, reportId);
            statement.setLong(2, userId);
            statement.setLong(3, doctorId);
            statement.setString(4, question);
            statement.setString(5, submissionKey);
            return statement;
        }, key);
        return find(key.getKey().longValue()).orElseThrow();
    }

    public void lockSubmissionOwner(long userId) {
        jdbc.queryForObject("SELECT id FROM app_user WHERE id=? FOR UPDATE", Long.class, userId);
    }

    public Optional<Consultation> findBySubmission(long userId, String key) {
        return jdbc.query("SELECT * FROM consultation_request WHERE user_id=? AND submission_key=?", ROW, userId, key)
            .stream().findFirst();
    }

    public void revokeShare(long consultationId, long userId) {
        jdbc.update("""
            UPDATE consultation_request SET share_revoked_at=CURRENT_TIMESTAMP(6)
            WHERE id=? AND user_id=? AND submission_key IS NOT NULL AND share_revoked_at IS NULL
            """, consultationId, userId);
    }

    public Optional<Consultation> find(long id) {
        return jdbc.query("SELECT * FROM consultation_request WHERE id=?", ROW, id).stream().findFirst();
    }

    public Optional<Consultation> findLocked(long id) {
        return jdbc.query("SELECT * FROM consultation_request WHERE id=? FOR UPDATE", ROW, id).stream().findFirst();
    }

    public Optional<Consultation> findForDoctor(long id, long doctorId) {
        return jdbc.query("SELECT c.* FROM consultation_request c JOIN active_consultation_share s "
            + "ON s.consultation_id=c.id AND s.doctor_id=? WHERE c.id=?", ROW, doctorId, id).stream().findFirst();
    }

    public List<Consultation> forUser(long userId) {
        return jdbc.query("SELECT * FROM consultation_request WHERE user_id=? ORDER BY id DESC LIMIT 100", ROW, userId);
    }

    // Immutable creation IDs keep page boundaries stable when new messages arrive.
    public com.jwzz.server.common.ChatPage<Consultation> chatPage(long actor, boolean doctor, Long before, int size) {
        com.jwzz.server.common.ChatPage.validate(before, null, size);
        String sql = "SELECT c.* FROM consultation_request c";
        var args = new java.util.ArrayList<Object>();
        if (doctor) {
            sql += " JOIN active_consultation_share s ON s.consultation_id=c.id AND s.doctor_id=?"
                + " WHERE c.claimed_doctor_id=?";
            args.add(actor); args.add(actor);
        } else { sql += " WHERE c.user_id=?"; args.add(actor); }
        if (before != null) { sql += " AND c.id<?"; args.add(before); }
        args.add(size + 1);
        return com.jwzz.server.common.ChatPage.of(jdbc.query(sql + " ORDER BY c.id DESC LIMIT ?", ROW, args.toArray()), size, false);
    }

    public List<Consultation> forDoctor(long doctorId) {
        return jdbc.query("SELECT c.* FROM consultation_request c "
            + "JOIN active_consultation_share s ON s.consultation_id=c.id AND s.doctor_id=? "
            + "ORDER BY c.id DESC LIMIT 100", ROW, doctorId);
    }

    // The status predicate makes two simultaneous claims a single-winner operation in MySQL.
    public boolean claim(long id, long doctorId) {
        return jdbc.update("UPDATE consultation_request c LEFT JOIN report_access_grant g "
            + "ON g.report_id=c.report_id AND g.doctor_id=? AND g.revoked_at IS NULL "
            + "SET c.status='CLAIMED', c.target_doctor_id=?, c.claimed_doctor_id=?, c.claimed_at=CURRENT_TIMESTAMP "
            + "WHERE c.id=? AND c.status='OPEN' AND (c.target_doctor_id IS NULL OR c.target_doctor_id=?) "
            + "AND (c.submission_key IS NOT NULL AND c.share_revoked_at IS NULL AND c.target_doctor_id=? "
            + "OR c.submission_key IS NULL AND g.doctor_id IS NOT NULL)",
            doctorId, doctorId, doctorId, id, doctorId, doctorId) == 1;
    }

    public boolean answer(long id, long doctorId, String answer) {
        return jdbc.update("UPDATE consultation_request c LEFT JOIN report_access_grant g "
            + "ON g.report_id=c.report_id AND g.doctor_id=? AND g.revoked_at IS NULL "
            + "SET c.status='ANSWERED', c.answer=?, c.answered_at=CURRENT_TIMESTAMP "
            + "WHERE c.id=? AND c.status='CLAIMED' AND c.claimed_doctor_id=? "
            + "AND (c.submission_key IS NOT NULL AND c.share_revoked_at IS NULL AND c.target_doctor_id=? "
            + "OR c.submission_key IS NULL AND g.doctor_id IS NOT NULL)",
            doctorId, answer, id, doctorId, doctorId) == 1;
    }

    public void updateLatestDoctorAnswer(long id, long doctorId, String answer) {
        int updated=jdbc.update("UPDATE consultation_request SET status='ANSWERED', answer=?, answered_at=CURRENT_TIMESTAMP "
            + "WHERE id=? AND claimed_doctor_id=? AND status IN ('CLAIMED','ANSWERED')", answer, id, doctorId);
        if(updated!=1) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,"咨询已结束或尚未接受");
    }
}
