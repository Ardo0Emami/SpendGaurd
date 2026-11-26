package ai.spendguard.assessment.ml;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Poll and reaper timers (03 section 8.4). Disabled with {@code spendguard.outbox.enabled=false} (the test profile). */
@Component
@EnableScheduling
@ConditionalOnProperty(prefix = "spendguard.outbox", name = "enabled", havingValue = "true", matchIfMissing = true)
class OutboxScheduler {

    private static final Logger log = LoggerFactory.getLogger(OutboxScheduler.class);

    private final OutboxWorker worker;

    OutboxScheduler(OutboxWorker worker) {
        this.worker = worker;
    }

    @Scheduled(fixedDelayString = "${spendguard.outbox.poll-interval:PT2S}")
    void poll() {
        try {
            worker.poll();
        } catch (RuntimeException e) {
            log.warn("outbox poll failed", e);
        }
    }

    @Scheduled(fixedDelayString = "${spendguard.outbox.reaper-interval:PT30S}", initialDelayString = "${spendguard.outbox.reaper-interval:PT30S}")
    void reap() {
        try {
            worker.reapOnce();
        } catch (RuntimeException e) {
            log.warn("outbox reaper failed", e);
        }
    }
}
