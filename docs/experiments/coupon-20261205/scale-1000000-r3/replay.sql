# The proper term is pseudo_replica_mode, but we use this compatibility alias
# to make the statement usable on server versions 8.0.24 and older.
/*!50530 SET @@SESSION.PSEUDO_SLAVE_MODE=1*/;
/*!50003 SET @OLD_COMPLETION_TYPE=@@COMPLETION_TYPE,COMPLETION_TYPE=0*/;
DELIMITER /*!*/;
# at 157
#261205  6:23:49 server id 1  end_log_pos 126 CRC32 0xc133d286 	Start: binlog v 4, server v 8.0.41 created 261205  6:23:49 at startup
ROLLBACK/*!*/;
BINLOG '
9a0Taw8BAAAAegAAAH4AAAAAAAQAOC4wLjQxAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA
AAAAAAAAAAAAAAAAAAD1rRNrEwANAAgAAAAABAAEAAAAYgAEGggAAAAICAgCAAAACgoKKioAEjQA
CigAAYbSM8E=
'/*!*/;
# at 10346451
#261205  6:24:02 server id 1  end_log_pos 10346528 CRC32 0x7dc15ce2 	Anonymous_GTID	last_committed=8	sequence_number=9	rbr_only=no	original_committed_timestamp=1796451842622105	immediate_commit_timestamp=1796451842622105	transaction_length=191
# original_commit_timestamp=1796451842622105 (2026-12-05 06:24:02.622105 UTC)
# immediate_commit_timestamp=1796451842622105 (2026-12-05 06:24:02.622105 UTC)
/*!80001 SET @@session.original_commit_timestamp=1796451842622105*//*!*/;
/*!80014 SET @@session.original_server_version=80041*//*!*/;
/*!80014 SET @@session.immediate_server_version=80041*//*!*/;
SET @@SESSION.GTID_NEXT= 'ANONYMOUS'/*!*/;
# at 10346528
#261205  6:24:02 server id 1  end_log_pos 10346642 CRC32 0x37c42f32 	Query	thread_id=19	exec_time=0	error_code=0
use `pitr_rehearsal`/*!*/;
SET TIMESTAMP=1796451842/*!*/;
SET @@session.pseudo_thread_id=19/*!*/;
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
# at 10346642
#261205  6:24:02 server id 1  end_log_pos 10346721 CRC32 0xefc6b523 	Anonymous_GTID	last_committed=9	sequence_number=10	rbr_only=yes	original_committed_timestamp=1796451842768569	immediate_commit_timestamp=1796451842768569	transaction_length=313
/*!50718 SET TRANSACTION ISOLATION LEVEL READ COMMITTED*//*!*/;
# original_commit_timestamp=1796451842768569 (2026-12-05 06:24:02.768569 UTC)
# immediate_commit_timestamp=1796451842768569 (2026-12-05 06:24:02.768569 UTC)
/*!80001 SET @@session.original_commit_timestamp=1796451842768569*//*!*/;
/*!80014 SET @@session.original_server_version=80041*//*!*/;
/*!80014 SET @@session.immediate_server_version=80041*//*!*/;
SET @@SESSION.GTID_NEXT= 'ANONYMOUS'/*!*/;
# at 10346721
#261205  6:24:02 server id 1  end_log_pos 10346806 CRC32 0x9e2fa002 	Query	thread_id=21	exec_time=0	error_code=0
SET TIMESTAMP=1796451842/*!*/;
BEGIN
/*!*/;
# at 10346806
#261205  6:24:02 server id 1  end_log_pos 10346876 CRC32 0xbf6fd2f0 	Table_map: `pitr_rehearsal`.`grant_record` mapped to number 120
# has_generated_invisible_primary_key=0
# at 10346876
#261205  6:24:02 server id 1  end_log_pos 10346924 CRC32 0x1a8edf55 	Write_rows: table id 120 flags: STMT_END_F

BINLOG '
Aq4TaxMBAAAARgAAAHzhnQAAAHgAAAAAAAEADnBpdHJfcmVoZWFyc2FsAAxncmFudF9yZWNvcmQA
AwMDAwAAAQEA8NJvvw==
Aq4Tax4BAAAAMAAAAKzhnQAAAHgAAAAAAAEAAgAD/wBlAAAAAQAAABEnAABV344a
'/*!*/;
# at 10346924
#261205  6:24:02 server id 1  end_log_pos 10346955 CRC32 0xcdc19126 	Xid = 94
COMMIT/*!*/;
SET @@SESSION.GTID_NEXT= 'AUTOMATIC' /* added by mysqlbinlog */ /*!*/;
DELIMITER ;
# End of log file
/*!50003 SET COMPLETION_TYPE=@OLD_COMPLETION_TYPE*/;
/*!50530 SET @@SESSION.PSEUDO_SLAVE_MODE=0*/;
