package com.jwzz.server.report;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.jwzz.server.auth.DoctorDirectoryStore;
import com.jwzz.server.auth.UserStore;
import com.jwzz.server.common.RequestRateLimiter;
import com.jwzz.server.report.ReportToolAgent.Focus;
import com.jwzz.server.report.ReportToolAgent.Planner;
import com.jwzz.server.report.ReportToolAgent.Tool;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class ReportToolAgentTest {
    private final UserStore.User user = new UserStore.User(1, "tool-test@example.invalid", "", "USER", "");
    private final ReportEvidenceService evidence = mock(ReportEvidenceService.class);
    private final ReportKnowledge knowledge = mock(ReportKnowledge.class);
    private final DoctorDirectoryStore directory = mock(DoctorDirectoryStore.class);
    private final ReportDraftModelGateway model = mock(ReportDraftModelGateway.class);
    private final RequestRateLimiter limiter = mock(RequestRateLimiter.class);
    private final ReportToolAgent agent = new ReportToolAgent(evidence, knowledge, directory, model, limiter, true);
    private final ReportEvidenceService.Reading reading = new ReportEvidenceService.Reading(
        LocalDateTime.of(2026, 1, 1, 9, 0), "UNSPECIFIED", BigDecimal.valueOf(123), BigDecimal.valueOf(76));
    private final ReportEvidenceService.Evidence report = new ReportEvidenceService.Evidence(
        9, ReportEvidenceService.Status.CURRENT_ONLY, List.of(), reading, null, null, "");

    @Test
    void modelCanAddAndOrderToolsButOnlySelectedToolsRun() {
        when(evidence.currentForOwner(user, 9)).thenReturn(report);
        when(knowledge.forTopic("bp-consultation-prep")).thenReturn(new ReportKnowledge.Answer(
            "ANSWERED", "test", null, List.of(new ReportKnowledge.Passage("text", "pub", "title", "sec", "url")), ""));
        when(directory.listedSpecialties()).thenReturn(List.of("GENERAL"));
        var plan = List.of(Tool.CURRENT_REPORT, Tool.SPECIALTY_DIRECTORY, Tool.APPROVED_KNOWLEDGE, Tool.PREPARATION_CHECKLIST);
        when(model.selectTools(Focus.REVIEW)).thenReturn(Optional.of(plan));
        var result = agent.run(user, 9, Focus.REVIEW, true);
        assertEquals(Planner.MODEL, result.planner());
        assertEquals(plan, result.steps().stream().map(ReportToolAgent.Step::tool).toList());
        assertEquals(List.of("GENERAL"), result.specialties());
        assertEquals(3, result.checklist().size());
        verify(evidence, never()).forOwner(user, 9);
        verify(directory, never()).list();
        verify(evidence, times(5)).currentForOwner(user, 9);
        verify(model, times(1)).selectTools(Focus.REVIEW);
    }

    @Test
    void invalidModelPlanFallsBackAndRateLimitBlocksModel() {
        when(evidence.currentForOwner(user, 9)).thenReturn(report);
        when(directory.listedSpecialties()).thenReturn(List.of());
        when(model.selectTools(Focus.DIRECTORY)).thenReturn(Optional.of(List.of(
            Tool.CURRENT_REPORT, Tool.SPECIALTY_DIRECTORY, Tool.SPECIALTY_DIRECTORY, Tool.PREPARATION_CHECKLIST)));
        var result = agent.run(user, 9, Focus.DIRECTORY, true);
        assertEquals(Planner.UNAVAILABLE, result.planner());
        assertEquals(3, result.steps().size());
        assertFalse(result.steps().get(1).returnedEvidence());
        verifyNoInteractions(knowledge);
        verify(directory, times(1)).listedSpecialties();

        doThrow(new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS))
            .when(limiter).check("report-draft-model", 1, 5);
        assertEquals(Planner.RATE_LIMITED, agent.run(user, 9, Focus.DIRECTORY, true).planner());
        verify(model, times(1)).selectTools(Focus.DIRECTORY);
    }

    @Test
    void inaccessibleReportDoesNotReachModelAndIsRecheckedAfterPlanning() {
        var notFound = new ResponseStatusException(HttpStatus.NOT_FOUND);
        when(evidence.currentForOwner(user, 9)).thenThrow(notFound);
        assertSame(notFound, assertThrows(ResponseStatusException.class, () -> agent.run(user, 9, Focus.DIRECTORY, true)));
        verifyNoInteractions(model, limiter, directory, knowledge);

        doReturn(report).doThrow(notFound).when(evidence).currentForOwner(user, 9);
        when(model.selectTools(Focus.DIRECTORY)).thenReturn(Optional.empty());
        assertSame(notFound, assertThrows(ResponseStatusException.class, () -> agent.run(user, 9, Focus.DIRECTORY, true)));
        verify(model).selectTools(Focus.DIRECTORY);
        verifyNoInteractions(directory, knowledge);
    }
}
