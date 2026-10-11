package com.kola.backend.modules.scheduling;

import com.kola.backend.common.enums.Currency;
import com.kola.backend.common.enums.ScheduleFrequency;
import com.kola.backend.common.enums.ScheduledTaskStatus;
import com.kola.backend.common.enums.ScheduledTaskType;
import com.kola.backend.modules.scheduling.entity.ScheduledTask;
import com.kola.backend.modules.scheduling.repository.ScheduledTaskRepository;
import com.kola.backend.modules.scheduling.service.ScheduledTaskRunner;
import com.kola.backend.modules.scheduling.service.TaskExecutionPort;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * One task blowing up must not undo the bookkeeping of the others: their payments have committed,
 * so a rolled-back "done" would make the next poll pay them again.
 */
@SpringBootTest
@ActiveProfiles("test")
class ScheduledTaskRunnerTest {

    @Autowired
    private ScheduledTaskRunner runner;
    @Autowired
    private ScheduledTaskRepository repository;
    @MockitoBean
    private TaskExecutionPort taskExecutionPort;

    private final UUID userId = UUID.randomUUID();

    @AfterEach
    void cleanUp() {
        repository.deleteAll(repository.findByUserIdOrderByNextRunAtAsc(userId));
    }

    @Test
    void aTaskThatThrowsDoesNotRollBackTheOthers() {
        ScheduledTask exploding = repository.save(task("explose"));
        ScheduledTask fine = repository.save(task("passe"));
        when(taskExecutionPort.execute(any())).thenAnswer(call -> {
            ScheduledTask task = call.getArgument(0);
            if (task.getId().equals(exploding.getId())) {
                throw new IllegalStateException("boom");
            }
            return true;
        });

        runner.runDueTasks();

        assertThat(repository.findById(fine.getId()).orElseThrow().getStatus())
                .isEqualTo(ScheduledTaskStatus.COMPLETED);
        assertThat(repository.findById(exploding.getId()).orElseThrow().getStatus())
                .isEqualTo(ScheduledTaskStatus.ACTIVE);
    }

    private ScheduledTask task(String reference) {
        ScheduledTask task = new ScheduledTask();
        task.setUserId(userId);
        task.setType(ScheduledTaskType.P2P_TRANSFER);
        task.setFrequency(ScheduleFrequency.ONCE);
        task.setAmount(new BigDecimal("1000"));
        task.setCurrency(Currency.XOF);
        task.setBeneficiaryReference(reference);
        task.setNextRunAt(Instant.now().minusSeconds(5));
        return task;
    }
}
