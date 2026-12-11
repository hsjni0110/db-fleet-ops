package com.dbfleetops.recovery;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;

import java.util.List;

class RecoverySynchronizationSchedulerTest {
    @Test
    void advancesBoundedBatchesAndContinuesAfterIndividualFailure() {
        var runs = mock(RecoveryRunRepository.class);
        var works = mock(RecoveryWorkRepository.class);
        var service = mock(RecoveryService.class);
        when(works.findPendingPreparationIds(eq(0L), any())).thenReturn(List.of(1L, 2L));
        when(works.findPendingPreparationIds(eq(2L), any())).thenReturn(List.of());
        when(runs.findSynchronizationIds(eq(0L), any())).thenReturn(List.of(3L));
        when(runs.findSynchronizationIds(eq(3L), any())).thenReturn(List.of(4L));
        when(runs.findSynchronizationIds(eq(4L), any())).thenReturn(List.of());
        doThrow(new IllegalStateException("concurrent update"))
                .when(service)
                .synchronizePreparation(1L);
        new RecoverySynchronizationScheduler(runs, works, service).synchronize();
        verify(service).synchronizePreparation(2L);
        verify(service).synchronizeRun(3L);
        verify(service).synchronizeRun(4L);
        verify(runs)
                .findSynchronizationIds(
                        eq(3L),
                        argThat(page -> page.getPageSize() == 100 && page.getPageNumber() == 0));
    }
}
