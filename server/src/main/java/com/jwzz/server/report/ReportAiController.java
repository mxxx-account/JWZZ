package com.jwzz.server.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.jwzz.server.auth.UserStore;
import java.security.Principal;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class ReportAiController {
    private final ReportAiAnalysis analysis;
    private final UserStore users;

    ReportAiController(ReportAiAnalysis analysis, UserStore users) { this.analysis = analysis; this.users = users; }

    @GetMapping("/api/reports/ai-preference")
    ResponseEntity<ReportAiAnalysis.Preference> preference(Principal principal) {
        return privateResponse(analysis.preference(userId(principal)));
    }

    @PutMapping("/api/reports/ai-preference")
    ResponseEntity<ReportAiAnalysis.Preference> choose(@RequestBody JsonNode choice, Principal principal) {
        if (choice == null || !choice.isObject() || choice.size() != 2 || !choice.path("enabled").isBoolean()
            || !choice.path("consentVersion").isTextual()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return privateResponse(analysis.choose(userId(principal), choice.path("enabled").booleanValue(),
            choice.path("consentVersion").textValue()));
    }

    @GetMapping("/api/reports/{id}/ai-analysis")
    ResponseEntity<ReportAiAnalysis.View> read(@PathVariable long id, Principal principal) {
        return privateResponse(analysis.read(userId(principal), id));
    }

    private long userId(Principal principal) {
        return users.findByEmail(principal.getName()).filter(user -> user.role().equals("USER"))
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN)).id();
    }

    private static <T> ResponseEntity<T> privateResponse(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
