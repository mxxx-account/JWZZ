package com.jwzz.server.report;

import jakarta.annotation.PreDestroy;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "app.report-ai.enabled", havingValue = "true")
class ReportAiAnalysisJob {
    private final ReportAiAnalysis analysis;
    private final AtomicBoolean running = new AtomicBoolean();
    private final java.util.concurrent.ExecutorService executor = Executors.newSingleThreadExecutor(task -> {
        var worker = new Thread(task, "report-ai-analysis");
        worker.setDaemon(true);
        return worker;
    });

    ReportAiAnalysisJob(ReportAiAnalysis analysis) { this.analysis = analysis; }

    @Scheduled(fixedDelayString = "${app.report-ai.poll-ms:2000}", initialDelayString = "${app.report-ai.initial-delay-ms:3000}")
    void tick() {
        if (executor.isShutdown() || !running.compareAndSet(false, true)) return;
        executor.execute(() -> {
            try {
                analysis.claim().ifPresent(job -> {
                    Optional<ReportAiPlan.Plan> plan = Optional.empty();
                    try { plan = analysis.call(job); }
                    finally { analysis.finish(job, plan); }
                });
            } catch (RuntimeException failure) {
                LoggerFactory.getLogger(ReportAiAnalysisJob.class).warn("Report AI worker failed ({})",
                    failure.getClass().getSimpleName());
            } finally { running.set(false); }
        });
    }

    @PreDestroy
    void stop() { executor.shutdownNow(); }
}
