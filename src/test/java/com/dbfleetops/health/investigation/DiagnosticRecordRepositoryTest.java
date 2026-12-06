package com.dbfleetops.health.investigation;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import java.util.ArrayList;
import java.util.List;
import static org.assertj.core.api.Assertions.*;

@DataJpaTest(showSql=false)
class DiagnosticRecordRepositoryTest {
    @Autowired DiagnosticRecordRepository records;
    @Test void historicalTraceIsNotDisplacedByNewerRequestsOnOtherThreads() {
        var old=new DiagnosticRecord(1L,"TRACE",null,"old-request","{}");old.indexTrace(10,"server-a");records.save(old);
        var newer=new ArrayList<DiagnosticRecord>();
        for(int i=0;i<1001;i++) { var r=new DiagnosticRecord(1L,"TRACE",null,"new-"+i,"{}");r.indexTrace(20,"server-a");newer.add(r); }
        records.saveAll(newer); records.flush();
        assertThat(records.findTracesForThreads(1L,"server-a",List.of(10L))).extracting(DiagnosticRecord::getRecordKey).containsExactly("old-request");
        assertThat(records.findTracesForThreads(2L,"server-a",List.of(10L))).isEmpty();
    }
}
