package com.jwzz.server.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.jwzz.server.auth.UserStore;
import java.security.Principal;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/reports/{reportId}/assistant/tools")
public class ReportToolAgentController {
    private final UserStore users;
    private final ReportToolAgent agent;

    public ReportToolAgentController(UserStore users, ReportToolAgent agent) {
        this.users = users;
        this.agent = agent;
    }

    @PostMapping
    public ResponseEntity<ReportToolAgent.Result> run(@PathVariable long reportId, @RequestBody JsonNode request,
                                                      Principal principal) {
        if (request == null || !request.isObject() || request.size() != 2
            || !request.path("focus").isTextual() || !request.path("useModel").isBoolean())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        ReportToolAgent.Focus focus;
        try { focus = ReportToolAgent.Focus.valueOf(request.path("focus").textValue()); }
        catch (IllegalArgumentException exception) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST); }
        var actor = users.findByEmail(principal.getName()).orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(agent.run(actor, reportId, focus, request.path("useModel").booleanValue()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Void> invalidJson() {
        return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).build();
    }
}
