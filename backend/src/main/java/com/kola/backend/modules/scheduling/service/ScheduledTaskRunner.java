package com.kola.backend.modules.scheduling.service;

import com.kola.backend.common.enums.ScheduledTaskStatus;
import com.kola.backend.modules.notification.service.NotificationService;
import com.kola.backend.modules.scheduling.entity.ScheduledTask;
import com.kola.backend.modules.scheduling.repository.ScheduledTaskRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Polling job (spec KOLA.md §4.6.3): checks every due, active task, executes
 * it via {@link TaskExecutionPort}, reschedules recurring tasks, and retries a
 * failure once ~24h later before marking the task FAILED.
 */
@Component
public class ScheduledTaskRunner {

    private static final Logger log = LoggerFactory.getLogger(ScheduledTaskRunner.class);
    private static final int MAX_RETRIES = 1;

    private final ScheduledTaskRepository repository;
    private final TaskExecutionPort taskExecutionPort;
    private final NotificationService notificationService;
    private final ScheduleNextRunCalculator nextRunCalculator;
    private final TransactionTemplate perTask;

    public ScheduledTaskRunner(ScheduledTaskRepository repository,
                                TaskExecutionPort taskExecutionPort,
                                NotificationService notificationService,
                                ScheduleNextRunCalculator nextRunCalculator,
                                PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.taskExecutionPort = taskExecutionPort;
        this.notificationService = notificationService;
        this.nextRunCalculator = nextRunCalculator;
        this.perTask = new TransactionTemplate(transactionManager);
    }

    /**
     * One transaction per task, not one for the whole run: a single task throwing used to roll back
     * the bookkeeping of every task processed before it — whose payments had already committed — so
     * they ran again on the next poll. Each task is re-read under a row lock and re-checked, which
     * is what keeps two instances waking at once from processing the same occurrence.
     */
    @Scheduled(fixedDelayString = "${app.scheduling.scheduled-transactions-poll-ms:60000}")
    public void runDueTasks() {
        Instant now = Instant.now();
        List<UUID> due = repository.findDueIds(ScheduledTaskStatus.ACTIVE, now);
        log.info("Scheduled task run: {} due task(s)", due.size());
        for (UUID id : due) {
            try {
                perTask.executeWithoutResult(status -> repository.findByIdForUpdate(id)
                        .filter(task -> task.getStatus() == ScheduledTaskStatus.ACTIVE
                                && !task.getNextRunAt().isAfter(now))
                        .ifPresent(this::process));
            } catch (RuntimeException ex) {
                log.error("Scheduled task {} could not be processed; retried on the next poll", id, ex);
            }
        }
    }

    private void process(ScheduledTask task) {
        boolean success = taskExecutionPort.execute(task);

        if (success) {
            task.setOccurrencesCompleted(task.getOccurrencesCompleted() + 1);
            task.setRetryCount(0);
            task.setLastFailureReason(null);
            notificationService.notifyTaskOutcome(task.getUserId(), task.getId(), true, null);

            if (nextRunCalculator.isFinished(task)) {
                task.setStatus(ScheduledTaskStatus.COMPLETED);
            } else {
                task.setNextRunAt(nextRunCalculator.next(task));
            }
        } else {
            task.setRetryCount(task.getRetryCount() + 1);
            task.setLastFailureReason("Solde insuffisant ou restriction KYC");
            notificationService.notifyTaskOutcome(task.getUserId(), task.getId(), false, task.getLastFailureReason());

            if (task.getRetryCount() > MAX_RETRIES) {
                task.setStatus(ScheduledTaskStatus.FAILED);
            } else {
                task.setNextRunAt(Instant.now().plus(Duration.ofHours(24)));
            }
        }

        repository.save(task);
    }
}
