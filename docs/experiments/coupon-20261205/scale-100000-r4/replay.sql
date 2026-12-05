# The proper term is pseudo_replica_mode, but we use this compatibility alias
# to make the statement usable on server versions 8.0.24 and older.
/*!50530 SET @@SESSION.PSEUDO_SLAVE_MODE=1*/;
/*!50003 SET @OLD_COMPLETION_TYPE=@@COMPLETION_TYPE,COMPLETION_TYPE=0*/;
DELIMITER /*!*/;
# at 157
#261205  6:23:28 server id 1  end_log_pos 126 CRC32 0x9ddfdae4 	Start: binlog v 4, server v 8.0.41 created 261205  6:23:28 at startup
ROLLBACK/*!*/;
BINLOG '
4K0Taw8BAAAAegAAAH4AAAAAAAQAOC4wLjQxAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA
AAAAAAAAAAAAAAAAAADgrRNrEwANAAgAAAAABAAEAAAAYgAEGggAAAAICAgCAAAACgoKKioAEjQA
CigAAeTa350=
'/*!*/;
# at 1036761
#261205  6:23:37 server id 1  end_log_pos 1036838 CRC32 0x0fc2a3b2 	Anonymous_GTID	last_committed=8	sequence_number=9	rbr_only=no	original_committed_timestamp=1796451817482747	immediate_commit_timestamp=1796451817482747	transaction_length=191
# original_commit_timestamp=1796451817482747 (2026-12-05 06:23:37.482747 UTC)
# immediate_commit_timestamp=1796451817482747 (2026-12-05 06:23:37.482747 UTC)
/*!80001 SET @@session.original_commit_timestamp=1796451817482747*//*!*/;
/*!80014 SET @@session.original_server_version=80041*//*!*/;
/*!80014 SET @@session.immediate_server_version=80041*//*!*/;
SET @@SESSION.GTID_NEXT= 'ANONYMOUS'/*!*/;
# at 1036838
#261205  6:23:37 server id 1  end_log_pos 1036952 CRC32 0x20f72ade 	Query	thread_id=18	exec_time=0	error_code=0
use `pitr_rehearsal`/*!*/;
SET TIMESTAMP=1796451817/*!*/;
SET @@session.pseudo_thread_id=18/*!*/;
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
#261205  6:23:37 server id 1  end_log_pos 1037031 CRC32 0x00af35bb 	Anonymous_GTID	last_committed=9	sequence_number=10	rbr_only=yes	original_committed_timestamp=1796451817714101	immediate_commit_timestamp=1796451817714101	transaction_length=313
/*!50718 SET TRANSACTION ISOLATION LEVEL READ COMMITTED*//*!*/;
# original_commit_timestamp=1796451817714101 (2026-12-05 06:23:37.714101 UTC)
# immediate_commit_timestamp=1796451817714101 (2026-12-05 06:23:37.714101 UTC)
/*!80001 SET @@session.original_commit_timestamp=1796451817714101*//*!*/;
/*!80014 SET @@session.original_server_version=80041*//*!*/;
/*!80014 SET @@session.immediate_server_version=80041*//*!*/;
SET @@SESSION.GTID_NEXT= 'ANONYMOUS'/*!*/;
# at 1037031
#261205  6:23:37 server id 1  end_log_pos 1037116 CRC32 0x3757399d 	Query	thread_id=20	exec_time=0	error_code=0
SET TIMESTAMP=1796451817/*!*/;
BEGIN
/*!*/;
# at 1037116
#261205  6:23:37 server id 1  end_log_pos 1037186 CRC32 0x30d0fce3 	Table_map: `pitr_rehearsal`.`grant_record` mapped to number 120
# has_generated_invisible_primary_key=0
# at 1037186
#261205  6:23:37 server id 1  end_log_pos 1037234 CRC32 0xdd7268f0 	Write_rows: table id 120 flags: STMT_END_F

BINLOG '
6a0TaxMBAAAARgAAAILTDwAAAHgAAAAAAAEADnBpdHJfcmVoZWFyc2FsAAxncmFudF9yZWNvcmQA
AwMDAwAAAQEA4/zQMA==
6a0Tax4BAAAAMAAAALLTDwAAAHgAAAAAAAEAAgAD/wBlAAAAAQAAABEnAADwaHLd
'/*!*/;
# at 1037234
#261205  6:23:37 server id 1  end_log_pos 1037265 CRC32 0xdf9d8f2e 	Xid = 92
COMMIT/*!*/;
SET @@SESSION.GTID_NEXT= 'AUTOMATIC' /* added by mysqlbinlog */ /*!*/;
DELIMITER ;
# End of log file
/*!50003 SET COMPLETION_TYPE=@OLD_COMPLETION_TYPE*/;
/*!50530 SET @@SESSION.PSEUDO_SLAVE_MODE=0*/;
