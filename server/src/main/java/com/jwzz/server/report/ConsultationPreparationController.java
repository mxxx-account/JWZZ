package com.jwzz.server.report;

import com.jwzz.server.auth.UserStore;
import java.security.Principal;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/reports/{reportId}/assistant/preparation")
public class ConsultationPreparationController {
    public record Current(ConsultationPreparation.Task task) {}
    public record Action(Integer revision, String action, String focus) {}
    private final UserStore users;
    private final ConsultationPreparation service;

    public ConsultationPreparationController(UserStore users, ConsultationPreparation service) {
        this.users = users;
        this.service = service;
    }

    @GetMapping
    public ResponseEntity<Current> latest(@PathVariable long reportId, Principal principal) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Current(service.latest(actor(principal), reportId)));
    }

    @PostMapping
    public ResponseEntity<ConsultationPreparation.Task> start(@PathVariable long reportId, Principal principal) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.start(actor(principal), reportId));
    }

    @PostMapping("/{taskId}")
    public ResponseEntity<ConsultationPreparation.Task> act(@PathVariable long reportId, @PathVariable long taskId,
                                                           @RequestBody Action action, Principal principal) {
        if (action.revision() == null || action.revision() < 1 || action.action() == null)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.act(actor(principal),
            reportId, taskId, action.revision(), action.action(), action.focus()));
    }

    private UserStore.User actor(Principal principal) {
        return users.findByEmail(principal.getName()).orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED));
    }
}
