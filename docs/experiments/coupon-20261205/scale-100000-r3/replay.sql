# The proper term is pseudo_replica_mode, but we use this compatibility alias
# to make the statement usable on server versions 8.0.24 and older.
/*!50530 SET @@SESSION.PSEUDO_SLAVE_MODE=1*/;
/*!50003 SET @OLD_COMPLETION_TYPE=@@COMPLETION_TYPE,COMPLETION_TYPE=0*/;
DELIMITER /*!*/;
# at 157
#261205  6:23:08 server id 1  end_log_pos 126 CRC32 0x25577f59 	Start: binlog v 4, server v 8.0.41 created 261205  6:23:08 at startup
ROLLBACK/*!*/;
BINLOG '
zK0Taw8BAAAAegAAAH4AAAAAAAQAOC4wLjQxAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA
AAAAAAAAAAAAAAAAAADMrRNrEwANAAgAAAAABAAEAAAAYgAEGggAAAAICAgCAAAACgoKKioAEjQA
CigAAVl/VyU=
'/*!*/;
# at 1036761
#261205  6:23:17 server id 1  end_log_pos 1036838 CRC32 0x8473ba73 	Anonymous_GTID	last_committed=8	sequence_number=9	rbr_only=no	original_committed_timestamp=1796451797854153	immediate_commit_timestamp=1796451797854153	transaction_length=191
# original_commit_timestamp=1796451797854153 (2026-12-05 06:23:17.854153 UTC)
# immediate_commit_timestamp=1796451797854153 (2026-12-05 06:23:17.854153 UTC)
/*!80001 SET @@session.original_commit_timestamp=1796451797854153*//*!*/;
/*!80014 SET @@session.original_server_version=80041*//*!*/;
/*!80014 SET @@session.immediate_server_version=80041*//*!*/;
SET @@SESSION.GTID_NEXT= 'ANONYMOUS'/*!*/;
# at 1036838
#261205  6:23:17 server id 1  end_log_pos 1036952 CRC32 0x9f1e63bd 	Query	thread_id=17	exec_time=0	error_code=0
use `pitr_rehearsal`/*!*/;
SET TIMESTAMP=1796451797/*!*/;
SET @@session.pseudo_thread_id=17/*!*/;
SET @@session.foreign_key_checks=1, @@session.sql_auto_is_null=0, @@session.unique_checks=1, @@session.autocommit=1/*!*/;
SET @@session.sql_mode=1168113696/*!*/;
SET @@session.auto_increment_increment=1, @@session.auto_increment_offset=1/*!*/;
/*!\C latin1 *//*!*/;
SET @@session.character_set_client=8,@@session.collation_connection=8,@@session.collation_server=255/*!*/;
SET @@session.lc_time_names=0/*!*/;
SET @@session.collation_database=DEFAULT/*!*/;
/*!80011 SET @@session.default_collation_for_utf8mb4=255*//*!*/;
ANALYZE TABLE coupon, grant_record
/*!*/;
# at 1036952
#261205  6:23:18 server id 1  end_log_pos 1037031 CRC32 0x0952d448 	Anonymous_GTID	last_committed=9	sequence_number=10	rbr_only=yes	original_committed_timestamp=1796451798025273	immediate_commit_timestamp=1796451798025273	transaction_length=313
/*!50718 SET TRANSACTION ISOLATION LEVEL READ COMMITTED*//*!*/;
# original_commit_timestamp=1796451798025273 (2026-12-05 06:23:18.025273 UTC)
# immediate_commit_timestamp=1796451798025273 (2026-12-05 06:23:18.025273 UTC)
/*!80001 SET @@session.original_commit_timestamp=1796451798025273*//*!*/;
/*!80014 SET @@session.original_server_version=80041*//*!*/;
/*!80014 SET @@session.immediate_server_version=80041*//*!*/;
SET @@SESSION.GTID_NEXT= 'ANONYMOUS'/*!*/;
# at 1037031
#261205  6:23:18 server id 1  end_log_pos 1037116 CRC32 0x3ed5b5d2 	Query	thread_id=19	exec_time=0	error_code=0
SET TIMESTAMP=1796451798/*!*/;
BEGIN
/*!*/;
# at 1037116
#261205  6:23:18 server id 1  end_log_pos 1037186 CRC32 0xfa26975e 	Table_map: `pitr_rehearsal`.`grant_record` mapped to number 120
# has_generated_invisible_primary_key=0
# at 1037186
#261205  6:23:18 server id 1  end_log_pos 1037234 CRC32 0x0bda97eb 	Write_rows: table id 120 flags: STMT_END_F

BINLOG '
1q0TaxMBAAAARgAAAILTDwAAAHgAAAAAAAEADnBpdHJfcmVoZWFyc2FsAAxncmFudF9yZWNvcmQA
AwMDAwAAAQEAXpcm+g==
1q0Tax4BAAAAMAAAALLTDwAAAHgAAAAAAAEAAgAD/wBlAAAAAQAAABEnAADrl9oL
'/*!*/;
# at 1037234
#261205  6:23:18 server id 1  end_log_pos 1037265 CRC32 0xeb38eb5a 	Xid = 90
COMMIT/*!*/;
SET @@SESSION.GTID_NEXT= 'AUTOMATIC' /* added by mysqlbinlog */ /*!*/;
DELIMITER ;
# End of log file
/*!50003 SET COMPLETION_TYPE=@OLD_COMPLETION_TYPE*/;
/*!50530 SET @@SESSION.PSEUDO_SLAVE_MODE=0*/;
