package com.jwzz.server.consultation;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doAnswer;

import com.fasterxml.jackson.databind.node.BooleanNode;
import com.jwzz.server.auth.DoctorDirectoryStore;
import com.jwzz.server.auth.UserStore;
import com.jwzz.server.notification.NotificationOutbox;
import com.jwzz.server.report.ReportStore;
import java.security.Principal;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.web.server.ResponseStatusException;

@EnabledIfEnvironmentVariable(named = "JWZZ_IT_DB_URL", matches = ".+")
@SpringBootTest(properties = {
    "app.redis.enabled=false", "demo.doctor.email=", "demo.doctor.password=",
    "app.notifications.dispatch-enabled=false", "app.followups.dispatch-enabled=false"
})
class ConsultationSharingIntegrationTest {
    @Autowired ConsultationController controller;
    @Autowired ConsultationStore consultations;
    @Autowired ReportStore reports;
    @Autowired UserStore users;
    @Autowired DoctorDirectoryStore doctors;
    @Autowired MessageStore messages;
    @Autowired JdbcTemplate jdbc;
    @MockitoSpyBean NotificationOutbox outbox;
    private UserStore.User owner, stranger, doctor, otherDoctor;
    private long report;

    @DynamicPropertySource
    static void testDatabase(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getenv("JWZZ_IT_DB_URL"));
    }

    @BeforeEach
    void seed() {
        owner = user("USER");
        stranger = user("USER");
        doctor = user("DOCTOR");
        otherDoctor = user("DOCTOR");
        report = reports.saveGenerated(owner.id(), UUID.randomUUID().toString(), "test", "{}").id();
    }

    @Test
    void exactConcurrentRetriesShareOnlyOneConsultationAndOneMessage() throws Exception {
        var request = request("请帮我看看这份记录。");
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> { start.await(); return controller.shareAndSend(request, owner::email); });
            var second = pool.submit(() -> { start.await(); return controller.shareAndSend(request, owner::email); });
            start.countDown();
            var committed = first.get(15, TimeUnit.SECONDS);
            assertEquals(committed.id(), second.get(15, TimeUnit.SECONDS).id());
            assertEquals(1, consultations.forUser(owner.id()).size());
            assertEquals(1, messages.forConversation(committed.id()).size());
            assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM notification_outbox WHERE event_type='CONSULTATION_SUBMITTED' AND resource_id=?
                """, Integer.class, committed.id()));
            assertTrue(reports.activeGrant(report, doctor.id()));
            assertFalse(reports.activeGrant(report, otherDoctor.id()));
            assertTrue(reports.activeDoctorIds(report).isEmpty(), "No legacy grant created");
            assertThrows(ResponseStatusException.class,
                () -> controller.shareAndSend(new ConsultationController.SharedRequest(report, doctor.id(), "changed",
                    request.submissionKey(), BooleanNode.TRUE), owner::email));
        } finally { pool.shutdownNow(); }
    }

    @Test
    void outboxFailureRollsBackShareConsultationAndMessage() {
        doAnswer(invocation -> {
            invocation.callRealMethod();
            throw new IllegalStateException("synthetic failure after outbox write");
        }).when(outbox).enqueue(anyString(), eq(NotificationOutbox.Type.CONSULTATION_SUBMITTED), eq(doctor.id()), anyLong());
        var failure = assertThrows(DataAccessException.class, () -> controller.shareAndSend(request("should rollback"), owner::email));
        assertEquals("synthetic failure after outbox write", failure.getMostSpecificCause().getMessage());
        assertTrue(consultations.forUser(owner.id()).isEmpty());
        assertTrue(consultations.forDoctor(doctor.id()).isEmpty());
        assertFalse(reports.activeGrant(report, doctor.id()));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM consultation_message WHERE sender_id=?", Integer.class, owner.id()));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM notification_outbox WHERE recipient_id=?", Integer.class, doctor.id()));
    }

    @Test
    void revokingAndSubmittingAgainNeverRestoresOldConversation() {
        var originalRequest = request("第一次咨询。");
        var first = controller.shareAndSend(originalRequest, owner::email);
        assertNotFound(() -> controller.stopSharing(first.id(), stranger::email));
        assertTrue(consultations.findForDoctor(first.id(), otherDoctor.id()).isEmpty());
        assertTrue(consultations.claim(first.id(), doctor.id()));
        controller.stopSharing(first.id(), owner::email);
        controller.stopSharing(first.id(), owner::email);
        assertFalse(reports.activeGrant(report, doctor.id()));
        assertEquals("REVOKED", controller.shareAndSend(originalRequest, owner::email).shareStatus());
        var second = controller.shareAndSend(request("第二次咨询。"), owner::email);
        assertTrue(reports.activeGrant(report, doctor.id()), "New consult can access the report");
        assertTrue(consultations.findForDoctor(first.id(), doctor.id()).isEmpty(), "Old chat stays revoked");
        assertTrue(consultations.findForDoctor(second.id(), doctor.id()).isPresent());
        assertEquals(1, consultations.forDoctor(doctor.id()).size());
    }

    @Test
    void mustOwnReportAndExplicitlyConfirmSharing() {
        assertNotFound(() -> controller.shareAndSend(request("not my report"), stranger::email));
        var withoutConsent = new ConsultationController.SharedRequest(report, doctor.id(), "no consent",
            UUID.randomUUID().toString(), BooleanNode.FALSE);
        assertEquals(400, assertThrows(ResponseStatusException.class,
            () -> controller.shareAndSend(withoutConsent, owner::email)).getStatusCode().value());
        assertFalse(reports.activeGrant(report, doctor.id()));
    }

    private ConsultationController.SharedRequest request(String text) {
        return new ConsultationController.SharedRequest(report, doctor.id(), text, UUID.randomUUID().toString(), BooleanNode.TRUE);
    }

    private void assertNotFound(Runnable request) {
        assertEquals(404, assertThrows(ResponseStatusException.class, request::run).getStatusCode().value());
    }

    private UserStore.User user(String role) {
        var email = "it-share-" + UUID.randomUUID() + "@example.invalid";
        users.create(email, "not-a-login-hash", role);
        var actor = users.findByEmail(email).orElseThrow();
        if (role.equals("DOCTOR")) doctors.upsert(actor.id(), "Synthetic doctor", "GENERAL");
        return actor;
    }
}
