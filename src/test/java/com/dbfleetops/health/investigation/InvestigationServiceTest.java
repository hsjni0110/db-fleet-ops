package com.dbfleetops.health.investigation;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.dbfleetops.database.infra.*;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.*;

class InvestigationServiceTest {
    final ManagedDatabaseRepository databases = mock(ManagedDatabaseRepository.class);
    final DiagnosticRecordRepository records = mock(DiagnosticRecordRepository.class);
    final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    final InvestigationService service =
            new InvestigationService(
                    databases,
                    mock(DatabaseCredentialRepository.class),
                    records,
                    mock(MySqlInvestigationReader.class),
                    json);

    DiagnosticEvidence evidence(List<Map<String, Object>> rows) {
        return new DiagnosticEvidence(
                "test", "OK", "", Instant.parse("2026-12-06T00:00:10Z"), "SELECT", List.of(), rows);
    }

    void snapshot() throws Exception {
        Map<String, DiagnosticEvidence> data = new HashMap<>();
        data.put(
                "identity",
                evidence(
                        List.of(
                                Map.of(
                                        "serverUuid",
                                        "server-a",
                                        "bootAt",
                                        "2026-12-05T00:00:00Z"))));
        data.put(
                "clock",
                evidence(
                        List.of(
                                Map.of(
                                        "wallTime",
                                        "2026-12-06T00:00:10Z",
                                        "timerNow",
                                        10000000000000L))));
        data.put(
                "history",
                evidence(
                        List.of(
                                Map.of(
                                        "threadId",
                                        10,
                                        "sessionId",
                                        20,
                                        "eventId",
                                        1,
                                        "timerStart",
                                        1000000000000L,
                                        "timerEnd",
                                        2000000000000L),
                                Map.of(
                                        "threadId",
                                        10,
                                        "sessionId",
                                        20,
                                        "eventId",
                                        2,
                                        "timerStart",
                                        8000000000000L,
                                        "timerEnd",
                                        9000000000000L))));
        data.put(
                "locks",
                evidence(
                        List.of(
                                Map.of(
                                        "blockingThreadId",
                                        10,
                                        "blockingSessionId",
                                        20,
                                        "blockingTransactionId",
                                        "tx1",
                                        "transactionStartedAt",
                                        "2026-12-06T00:00:07Z"))));
        data.put(
                "transactions",
                evidence(
                        List.of(
                                Map.of(
                                        "threadId",
                                        10,
                                        "sessionId",
                                        20,
                                        "startedAt",
                                        "2026-12-06T00:00:07Z"))));
        var record =
                new DiagnosticRecord(1L, "OBSERVATION", null, null, json.writeValueAsString(data));
        ReflectionTestUtils.setField(record, "id", 5L);
        ReflectionTestUtils.setField(record, "observedAt", Instant.parse("2026-12-06T00:00:10Z"));
        when(records.findById(5L)).thenReturn(Optional.of(record));
    }

    DiagnosticRecord trace(
            String id, String uuid, long thread, long session, String from, String to)
            throws Exception {
        return new DiagnosticRecord(
                1L,
                "TRACE",
                null,
                id,
                json.writeValueAsString(
                        new InvestigationService.RequestTrace(
                                id,
                                "trace",
                                uuid,
                                thread,
                                session,
                                Instant.parse(from),
                                Instant.parse(to),
                                List.of())));
    }

    @Test
    void historyAllowsExactlySevenDaysButRejectsEvenOneNanosecondMore() {
        var database = mock(com.dbfleetops.database.domain.ManagedDatabase.class);
        when(database.getEngine()).thenReturn(com.dbfleetops.database.domain.DatabaseEngine.MYSQL);
        when(databases.findById(1L)).thenReturn(Optional.of(database));
        Instant from = Instant.parse("2026-12-01T00:00:00Z");
        Instant limit = from.plus(java.time.Duration.ofDays(7));
        when(records.findTop200ByDatabaseIdAndKindAndObservedAtBetweenOrderByObservedAtDesc(
                        1L, "OBSERVATION", from, limit))
                .thenReturn(List.of());

        assertThat(service.history(1L, from, limit)).isEmpty();
        assertThatThrownBy(() -> service.history(1L, from, limit.plusNanos(1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("7일");
        assertThatThrownBy(() -> service.history(1L, from, from))
                .isInstanceOf(IllegalArgumentException.class);
        verify(records, times(1))
                .findTop200ByDatabaseIdAndKindAndObservedAtBetweenOrderByObservedAtDesc(
                        anyLong(), anyString(), any(), any());
    }

    @Test
    void rejectsCrossDatabaseObservation() throws Exception {
        snapshot();
        assertThatThrownBy(() -> service.get(2L, 5L)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void correlatesOnlySelectedExecutionAndNotOtherPooledRequests() throws Exception {
        snapshot();
        when(records.findTracesForThreads(eq(1L), eq("server-a"), anyList()))
                .thenReturn(
                        List.of(
                                trace(
                                        "old",
                                        "server-a",
                                        10,
                                        20,
                                        "2026-12-06T00:00:00Z",
                                        "2026-12-06T00:00:03Z"),
                                trace(
                                        "current",
                                        "server-a",
                                        10,
                                        20,
                                        "2026-12-06T00:00:07Z",
                                        "2026-12-06T00:00:11Z"),
                                trace(
                                        "wrong-server",
                                        "server-b",
                                        10,
                                        20,
                                        "2026-12-06T00:00:07Z",
                                        "2026-12-06T00:00:11Z"),
                                trace(
                                        "wrong-session",
                                        "server-a",
                                        10,
                                        21,
                                        "2026-12-06T00:00:07Z",
                                        "2026-12-06T00:00:11Z")));
        assertThat(service.traces(1L, 5L, 10, 20, "10:2", null))
                .extracting(InvestigationService.RequestTrace::requestId)
                .containsExactly("current");
        assertThat(service.traces(1L, 5L, 10, 20, null, "tx1"))
                .extracting(InvestigationService.RequestTrace::requestId)
                .containsExactly("current");
        assertThat(service.traces(1L, 5L, 10, 20, "10:999", null)).isEmpty();
        assertThat(service.traces(1L, 5L, 10, 20, null, "tx2")).isEmpty();
    }

    @Test
    void parentConsumerAndDisabledInstrumentationDoNotMasqueradeAsNoResults() {
        var empty =
                new DiagnosticEvidence(
                        "history", "EMPTY", "", Instant.now(), "SELECT", List.of(), List.of());
        var parentOff =
                evidence(
                        List.of(
                                Map.of("NAME", "events_statements_current", "ENABLED", "NO"),
                                Map.of("NAME", "events_statements_history", "ENABLED", "YES")));
        var instrumentOn = evidence(List.of(Map.of("ENABLED", "YES", "TIMED", "YES")));
        assertThat(
                        InvestigationService.statementEvidence(
                                        "history", empty, parentOff, instrumentOn)
                                .status())
                .isEqualTo("DISABLED");
        var parentOn =
                evidence(List.of(Map.of("NAME", "events_statements_current", "ENABLED", "YES")));
        assertThat(
                        InvestigationService.statementEvidence(
                                        "history",
                                        empty,
                                        parentOn,
                                        evidence(List.of(Map.of("ENABLED", "NO", "TIMED", "NO"))))
                                .status())
                .isEqualTo("DISABLED");
        assertThat(
                        InvestigationService.statementEvidence(
                                        "history",
                                        empty,
                                        parentOn,
                                        evidence(List.of(Map.of("ENABLED", "YES", "TIMED", "NO"))))
                                .status())
                .isEqualTo("PARTIAL");
    }

    @Test
    void resolvesPhysicalTablesAndSchemaInsteadOfAliases() {
        assertThat(
                        DiagnosticSafety.table(
                                        "SELECT * FROM other.coupon AS c WHERE c.id=1",
                                        "default",
                                        "c")
                                .orElseThrow())
                .containsExactly("other", "coupon");
        assertThat(
                        DiagnosticSafety.table(
                                        "UPDATE `coupon` SET note=1 WHERE id=1",
                                        "coupon_lab",
                                        "coupon")
                                .orElseThrow())
                .containsExactly("coupon_lab", "coupon");
        assertThat(
                        DiagnosticSafety.table(
                                "SELECT 'FROM archive.wrong b' AS note, b.id FROM a, real_table b",
                                "default",
                                "b"))
                .isEmpty();
        assertThat(DiagnosticSafety.table("SELECT * FROM (SELECT 1) d", "coupon_lab", "<derived2>"))
                .isEmpty();
    }
}
