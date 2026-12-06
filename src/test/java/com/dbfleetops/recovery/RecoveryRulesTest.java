package com.dbfleetops.recovery;

import org.junit.jupiter.api.Test;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.dbfleetops.database.infra.ManagedDatabaseRepository;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RecoveryRulesTest {
    @Test void acceptsCountButRejectsMutationsAndSideEffects() {
        RecoveryRules.validate(new RecoveryRules.Input(null,"누락 주문","SELECT COUNT(*) FROM order_items i LEFT JOIN orders o ON o.id=i.order_id WHERE o.id IS NULL"));
        for(var sql:List.of("DELETE FROM orders","SELECT COUNT(*) FROM orders; DROP TABLE orders","SELECT COUNT(*) INTO OUTFILE '/tmp/file' FROM orders","SELECT COUNT(*) FROM orders WHERE SLEEP(30)=0","SELECT /* comment */ COUNT(*) FROM orders"))
            assertThatThrownBy(()->RecoveryRules.validate(new RecoveryRules.Input(null,"검사",sql))).isInstanceOf(IllegalStateException.class);
    }
    @Test void ruleChangesInvalidateSnapshot() throws Exception {
        var repository=mock(RecoveryRuleRepository.class);var json=new ObjectMapper();
        var service=new RecoveryRules(repository,mock(ManagedDatabaseRepository.class),json);
        when(repository.findByDatabaseIdOrderByIdAsc(1L)).thenReturn(List.of(new RecoveryRule("id",1L,"누락","SELECT COUNT(*) FROM orders WHERE id IS NULL")));
        var snapshot=json.readTree(json.writeValueAsString(service.snapshot(1L)));
        assertThat(service.matches(1L,snapshot)).isTrue();
        when(repository.findByDatabaseIdOrderByIdAsc(1L)).thenReturn(List.of(new RecoveryRule("id",1L,"변경","SELECT COUNT(*) FROM orders WHERE id=0")));
        assertThat(service.matches(1L,snapshot)).isFalse();
    }
}
