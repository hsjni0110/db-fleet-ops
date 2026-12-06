package com.dbfleetops.health.investigation;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class DiagnosticSafetyTest {
    @Test void onlyExplainsCompleteSingleStatements() {
        assertThat(DiagnosticSafety.explain("UPDATE coupon SET owner_id=1 WHERE id=2", false))
                .isEqualTo("EXPLAIN UPDATE coupon SET owner_id=1 WHERE id=2");
        for (String sql : new String[]{"UPDATE coupon SET id=?", "SELECT 1; DELETE FROM coupon", "CALL p()", "SELECT * FROM (SELECT cleanup()) t", "SELECT app.cleanup()", "EXPLAIN ANALYZE SELECT 1", "SELECT /* hidden */ 1", "SELECT 1 INTO OUTFILE '/tmp/x'"}) {
            assertThatThrownBy(() -> DiagnosticSafety.explain(sql, false)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> DiagnosticSafety.explain("UPDATE coupon SET id=1", true)).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void requestMustMatchDatabaseThreadSessionAndTime() {
        assertThat(DiagnosticSafety.overlaps("2026-12-06T00:00:00Z", "2026-12-06T00:00:03Z", "2026-12-06T00:00:02Z", "2026-12-06T00:00:04Z")).isTrue();
        assertThat(DiagnosticSafety.overlaps("2026-12-06T00:00:00Z", "2026-12-06T00:00:01Z", "2026-12-06T00:00:02Z", "2026-12-06T00:00:04Z")).isFalse();
    }
}
