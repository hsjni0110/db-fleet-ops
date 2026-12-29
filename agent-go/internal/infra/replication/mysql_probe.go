package replication

import (
	"context"
	"database/sql"
	"db-fleetops-agent/internal/port"
	"fmt"
	"strconv"
	"strings"
	"time"
)

type Observation = port.ReplicationObservation

func Probe(ctx context.Context, sourceID, replicaID, username, password string) Observation {
	observation := Observation{ObservedAt: time.Now().UTC(), LagSeconds: -1}
	source, err := openDatabase("fleetops-db-"+sourceID, username, password)
	if err != nil {
		observation.Error = "Primary 연결 실패"
		return observation
	}
	defer source.Close()
	var primaryReadOnly, primarySuperReadOnly bool
	if err := source.QueryRowContext(ctx, "SELECT @@server_uuid,@@read_only,@@super_read_only").Scan(&observation.PrimaryUUID, &primaryReadOnly, &primarySuperReadOnly); err == nil {
		observation.PrimaryWritable = !primaryReadOnly && !primarySuperReadOnly
	}
	target, err := openDatabase("fleetops-db-"+replicaID, username, password)
	if err != nil {
		observation.Error = "Replica 연결 실패"
		return observation
	}
	defer target.Close()
	if err = probeTarget(ctx, target, &observation); err != nil {
		observation.Error = "Replica 상태 조회 실패"
	}
	if err == nil {
		if err = probeGTIDProgress(ctx, source, &observation); err != nil {
			observation.Error = "Primary 출처 또는 GTID 비교 실패"
		}
	}
	return observation
}

// 동일한 Primary 스냅샷을 기준으로 수신·적용 차이를 계산한다. 수신 집합에 없는 seed 이력은 적용 집합으로 보완한다.
func probeGTIDProgress(ctx context.Context, source *sql.DB, result *Observation) error {
	var readOnly, superReadOnly bool
	err := source.QueryRowContext(ctx, "SELECT @@server_uuid,@@read_only,@@super_read_only,@@GLOBAL.gtid_executed").Scan(
		&result.PrimaryUUID, &readOnly, &superReadOnly, &result.PrimaryExecutedGTID)
	if err != nil {
		return err
	}
	result.PrimaryWritable = !readOnly && !superReadOnly
	if result.PrimaryUUID != result.SourceUUID {
		return fmt.Errorf("복제 Source UUID 불일치")
	}
	known := []string{}
	for _, set := range []string{result.ExecutedGTID, result.ReceivedGTID} {
		if set != "" {
			known = append(known, set)
		}
	}
	err = source.QueryRowContext(ctx,
		"SELECT GTID_SUBTRACT(?,?),GTID_SUBTRACT(?,?),GTID_SUBTRACT(?,?),GTID_SUBTRACT(?,?)",
		result.PrimaryExecutedGTID, result.ExecutedGTID,
		result.ExecutedGTID, result.PrimaryExecutedGTID,
		result.PrimaryExecutedGTID, strings.Join(known, ","),
		result.ReceivedGTID, result.ExecutedGTID,
	).Scan(&result.MissingGTID, &result.ErrantGTID, &result.UnreceivedGTID, &result.PendingGTID)
	result.GTIDComparisonValid = err == nil
	return err
}

func probeTarget(ctx context.Context, db *sql.DB, result *Observation) error {
	err := db.QueryRowContext(ctx, "SELECT @@server_uuid,@@GLOBAL.gtid_executed,@@read_only,@@super_read_only").Scan(&result.ServerUUID, &result.ExecutedGTID, &result.ReadOnly, &result.SuperReadOnly)
	if err != nil {
		return err
	}
	rows, err := db.QueryContext(ctx, "SHOW REPLICA STATUS")
	if err != nil {
		return err
	}
	defer rows.Close()
	columns, err := rows.Columns()
	if err != nil {
		return err
	}
	if !rows.Next() {
		return fmt.Errorf("복제 채널 없음")
	}
	values := make([]sql.NullString, len(columns))
	targets := make([]any, len(columns))
	for i := range values {
		targets[i] = &values[i]
	}
	if err = rows.Scan(targets...); err != nil {
		return err
	}
	fields := map[string]string{}
	for i, name := range columns {
		fields[name] = values[i].String
	}
	if rows.Next() {
		return fmt.Errorf("다중 복제 채널 지원 안 함")
	}
	if err = rows.Err(); err != nil {
		return err
	}
	result.SourceUUID = fields["Source_UUID"]
	result.ReceivedGTID = fields["Retrieved_Gtid_Set"]
	result.ReceiverRunning = fields["Replica_IO_Running"] == "Yes"
	result.ApplierRunning = fields["Replica_SQL_Running"] == "Yes"
	result.AutoPosition = fields["Auto_Position"] == "1"
	result.ReceiverError, _ = strconv.Atoi(fields["Last_IO_Errno"])
	result.ApplierError, _ = strconv.Atoi(fields["Last_SQL_Errno"])
	if lag, err := strconv.ParseInt(fields["Seconds_Behind_Source"], 10, 64); err == nil {
		result.LagSeconds = lag
	}
	for _, name := range []string{"Replicate_Do_DB", "Replicate_Ignore_DB", "Replicate_Do_Table", "Replicate_Ignore_Table", "Replicate_Wild_Do_Table", "Replicate_Wild_Ignore_Table", "Replicate_Rewrite_DB", "Replicate_Ignore_Server_Ids"} {
		if fields[name] != "" {
			result.Filtered = true
		}
	}
	return nil
}
