package com.dbfleetops.recovery;

import com.dbfleetops.database.domain.*;
import com.dbfleetops.database.dto.RegisterManagedDatabaseRequest;
import com.dbfleetops.database.infra.ManagedDatabaseRepository;
import com.dbfleetops.operation.job.application.required.JobStore;
import com.dbfleetops.operation.shared.application.required.AgentReader;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.assertj.core.api.Assertions.*;

class RecoveryServiceTest {
    private final RecoveryRunRepository runs=mock(RecoveryRunRepository.class);
    private final RecoveryWorkRepository works=mock(RecoveryWorkRepository.class);
    private final ManagedDatabaseRepository databases=mock(ManagedDatabaseRepository.class);
    private final RecoveryBackupSource backups=mock(RecoveryBackupSource.class);
    private final RecoveryService service=new RecoveryService(runs,works,databases,mock(AgentReader.class),mock(JobStore.class),new ObjectMapper(),Clock.systemUTC(),backups);
    private final ManagedDatabase db=ManagedDatabase.register(new RegisterManagedDatabaseRequest("coupon","localhost",3306,"coupon_lab",DatabaseEngine.MYSQL,"DEV",null,null,null));
    private RecoveryRun prepare() {
        when(backups.rulesMatch(anyLong(),any())).thenReturn(true);
        db.assignAgent(2L);when(databases.findById(1L)).thenReturn(Optional.of(db));
        var run=new RecoveryRun(1L,"RESUME_SERVICE","{}",Map.of("technical","통과","business","0","request:102","10002"));
        run.bindAgent(2L);run.start();run.attachJob(5L);
        when(runs.findLockedById(3L)).thenReturn(Optional.of(run));
        var work=new RecoveryWork(1L,2L,3L,"restore","{\"databaseName\":\"coupon\",\"schema\":\"coupon_lab\",\"host\":\"localhost\",\"port\":3306}");work.attach(5L);
        when(works.findByJobId(5L)).thenReturn(Optional.of(work));return run;
    }
    @Test void restoreAndReplayContinueButCannotApprove() {
        var run=prepare();var result="{\"candidateId\":\""+run.getCandidateId()+"\"}";
        assertThat(service.complete(5L,"restore",result).next().action()).isEqualTo("replay");
        assertThat(run.getStatus()).isEqualTo("REPLAYING");
        assertThat(service.complete(5L,"replay",result).next().action()).isEqualTo("verify");
        assertThat(run.getStatus()).isEqualTo("VERIFYING");
        assertThatThrownBy(run::approve).isInstanceOf(IllegalStateException.class);
    }
    @Test void oldJobCannotUpdateNewCandidate() {
        var run=prepare();run.attachJob(6L);
        assertThatThrownBy(()->service.complete(5L,"restore","{}")).hasMessageContaining("이전 복구 Job");
        assertThat(run.getStatus()).isEqualTo("RESTORING");
    }
    @Test void metadataChangeDuringApprovalInvalidatesResult() {
        var run=prepare();run.verifying();
        run.complete(run.getCandidateId(),"v1",List.of(new RecoveryRun.Check("technical","table","통과",null),new RecoveryRun.Check("business","rule","0",null),new RecoveryRun.Check("request:102","102","10002",null)));
        run.beginApproval();db.changeMetadata("renamed","DEV",null,null,null);
        var outcome=service.complete(5L,"verify","{}");
        assertThat(outcome.passed()).isFalse();assertThat(run.getStatus()).isEqualTo("STALE");
    }
    @Test void missingPurposeOrPlanTokenIsRejectedBeforeWorkLookup() {
        assertThatThrownBy(()->service.preview(1L,new RecoveryService.PlanRequest(null,null,null,null)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->service.create(1L,new RecoveryService.PlanRequest("INSPECT",null,null,null)))
                .hasMessageContaining("토큰 필수");
        verifyNoInteractions(works);
    }
}
