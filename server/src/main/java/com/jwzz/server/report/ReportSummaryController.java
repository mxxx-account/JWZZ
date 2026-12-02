package com.jwzz.server.report;

import com.jwzz.server.auth.UserStore;
import java.security.Principal;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class ReportSummaryController {
    private final UserStore users;
    private final ReportStore reports;
    private final ReportAssessmentSummary summaries;

    public ReportSummaryController(UserStore users, ReportStore reports, ReportAssessmentSummary summaries) {
        this.users = users; this.reports = reports; this.summaries = summaries;
    }

    @GetMapping("/api/reports/{id}/summary")
    public ResponseEntity<ReportAssessmentSummary.Summary> forOwner(@PathVariable long id, Principal principal) {
        var actor = users.findByEmail(principal.getName())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        var report = reports.findOwnedById(actor.id(), id)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(summaries.summarize(report));
    }
}
