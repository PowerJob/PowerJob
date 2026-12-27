package tech.powerjob.server.core.workflow;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionSystemException;
import tech.powerjob.server.persistence.remote.model.WorkflowInstanceInfoDO;
import tech.powerjob.server.persistence.remote.repository.WorkflowInstanceInfoRepository;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * @author Echo009
 * @since 2026/12/26
 */
class WorkflowInstanceUpdaterTest {

    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private final WorkflowInstanceInfoRepository wfInstances = mock(WorkflowInstanceInfoRepository.class);
    private final WorkflowInstanceUpdater updater = new WorkflowInstanceUpdater(transactions, wfInstances);
    private final List<String> events = new ArrayList<>();

    @BeforeEach
    void setUp() {
        when(wfInstances.findWithLockByWfInstanceId(1L)).thenReturn(Optional.of(new WorkflowInstanceInfoDO()));
    }

    @Test
    void actionsRunAfterTheCommitAndDoNotAffectEachOther() {
        doAnswer(call -> events.add("commit")).when(transactions).commit(any());

        updater.update(1L, wfInstance -> {
            updater.afterCommit(() -> {
                throw new IllegalStateException("can't reach the worker");
            });
            updater.afterCommit(() -> events.add("dispatch"));
            events.add("update");
        });

        assertEquals(Arrays.asList("update", "commit", "dispatch"), events);
    }

    @Test
    void actionsAreDiscardedIfTheCommitFails() {
        doThrow(new TransactionSystemException("could not commit")).when(transactions).commit(any());

        assertThrows(TransactionSystemException.class, () -> updater.update(1L, wfInstance -> updater.afterCommit(() -> events.add("dispatch"))));

        assertEquals(Collections.emptyList(), events);
    }

    @Test
    void brokenConnectionIsNotMistakenForAFailedUpdate() {
        // Depending on the database, the failed statement doesn't tell that the connection is broken, but the rollback fails as well.
        doThrow(new TransactionSystemException("could not roll back")).when(transactions).rollback(any());

        assertThrows(TransactionSystemException.class, () -> updater.update(1L, wfInstance -> {
            throw new IllegalStateException("connection is closed");
        }, (wfInstance, e) -> events.add("failed")));

        assertEquals(Collections.emptyList(), events);
    }
}
