package com.dbfleetops.health.investigation;

import org.junit.jupiter.api.Test;
import java.sql.*;
import java.time.LocalDateTime;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class MySqlInvestigationReaderTest {
    final MySqlInvestigationReader reader=new MySqlInvestigationReader(null);
    @Test void separatesNoRowsPermissionEndedUnsupportedAndFailure() throws Exception {
        for(var item:new Object[][]{{1142,"PERMISSION_DENIED"},{1094,"ENDED"},{1146,"UNSUPPORTED"},{2013,"ERROR"}}) {
            var c=mock(Connection.class);
            when(c.prepareStatement("SELECT 1")).thenThrow(new SQLException("test","",(int)item[0]));
            var result=reader.query(c,"question","SELECT 1");
            assertThat(result.status()).isEqualTo(item[1]);
            assertThat(result.sql()).isEqualTo("SELECT 1");
            assertThat(result.observedAt()).isNotNull();
        }
        var c=mock(Connection.class);var s=mock(PreparedStatement.class);var rs=mock(ResultSet.class);
        when(c.prepareStatement("SELECT 1")).thenReturn(s);when(s.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(mock(ResultSetMetaData.class));
        assertThat(reader.query(c,"question","SELECT 1").status()).isEqualTo("EMPTY");
    }
    @Test void serializesMysqlDatetimeAsUtcAndPreservesBoundConditions() throws Exception {
        var c=mock(Connection.class);var s=mock(PreparedStatement.class);var rs=mock(ResultSet.class);var meta=mock(ResultSetMetaData.class);
        when(c.prepareStatement("SELECT startedAt WHERE id=?")).thenReturn(s);when(s.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(meta);when(meta.getColumnCount()).thenReturn(1);when(meta.getColumnLabel(1)).thenReturn("startedAt");
        when(rs.next()).thenReturn(true,false);when(rs.getObject(1)).thenReturn(LocalDateTime.of(2026,12,6,5,0));
        var result=reader.query(c,"start time","SELECT startedAt WHERE id=?",42);
        assertThat(result.rows().getFirst().get("startedAt")).isEqualTo("2026-12-06T05:00:00Z");
        assertThat(result.parameters()).containsExactly(42);verify(s).setObject(1,42);verify(s).setQueryTimeout(4);
    }
}
