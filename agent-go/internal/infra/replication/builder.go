package replication

import (
	"context"
	"crypto/sha256"
	"database/sql"
	runtimeadapter "db-fleetops-agent/internal/infra/runtime"
	"db-fleetops-agent/internal/port"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"reflect"
	"regexp"
	"strings"
	"time"
)

type SeedBuilder struct {
	Runtime                    port.InstanceRuntime
	HostID, Network, Directory string
}

type CreateReplica struct {
	RuntimeID           string           `json:"runtimeId"`
	ExpectedServerUUID  string           `json:"expectedServerUuid"`
	DrainTimeoutSeconds int              `json:"drainTimeoutSeconds"`
	ClusterID           string           `json:"clusterId"`
	TopologyVersion     int64            `json:"topologyVersion"`
	ProxyRuntimeID      string           `json:"proxyRuntimeId"`
	Source              port.InstanceRef `json:"source"`
	SourceUUID          string           `json:"sourceUuid"`
	InstanceID          string           `json:"instanceId"`
	ServerID            uint32           `json:"serverId"`
	CommandID           string           `json:"commandId"`
	Username            string           `json:"username"`
	Password            string           `json:"password"`
	ServiceUsername     string           `json:"serviceUsername"`
	ServicePassword     string           `json:"servicePassword"`
}

type Stage struct {
	Name       string    `json:"name"`
	ObservedAt time.Time `json:"observedAt"`
}

type SeedResult struct {
	Stages            []Stage `json:"stages"`
	WritePausedMillis int64   `json:"writePausedMillis"`

	Verified      bool         `json:"verified"`
	Manifest      SeedManifest `json:"manifest"`
	RuntimeID     string       `json:"runtimeId"`
	ServerUUID    string       `json:"serverUuid"`
	PublishedPort int          `json:"publishedPort"`
}

func (b *SeedBuilder) Build(ctx context.Context, r CreateReplica) (SeedResult, error) {
	result := SeedResult{}
	record := func(name string) {
		result.Stages = append(result.Stages, Stage{Name: name, ObservedAt: time.Now().UTC()})
	}
	record("SOURCE_VALIDATION")
	if err := b.validate(r); err != nil {
		return result, err
	}
	observed, err := b.Runtime.Inspect(ctx, r.Source)
	if err != nil || observed.State != "running" {
		return result, fmt.Errorf("원본 소유권·실행 상태 확인 실패")
	}
	source, err := openDatabase("fleetops-db-"+r.Source.InstanceID, r.Username, r.Password)
	if err != nil {
		return result, err
	}
	defer source.Close()
	if err = verifySource(ctx, source, r); err != nil {
		return result, err
	}
	if err = validateSourceObjects(ctx, r.Source.RuntimeID); err != nil {
		return result, err
	}
	inventory, err := collectInventory(ctx, source)
	if err != nil {
		return result, err
	}
	if len(inventory.Schemas) == 0 {
		return result, fmt.Errorf("전체 업무 스키마가 없습니다")
	}
	record("CONTAINER_CREATION")
	runtime, err := b.Runtime.Ensure(ctx, port.InstanceSpec{ProfileID: "mysql-8.4.13", RootPassword: r.Password, CommandID: r.CommandID, HostID: b.HostID, InstanceID: r.InstanceID, VolumeID: r.InstanceID, ImageDigest: runtimeadapter.ManagedImage, DatabaseName: inventory.Schemas[0], CPU: "1", MemoryBytes: 1 << 30, NetworkMode: b.Network, ServerID: r.ServerID, InternalOnly: true})
	result.RuntimeID, result.PublishedPort = runtime.RuntimeID, runtime.PublishedPort
	if err != nil {
		return result, err
	}
	if err = waitForServer(ctx, runtime.RuntimeID); err != nil {
		return result, err
	}
	record("BOOTSTRAP")
	if err = initializeReplica(ctx, runtime.RuntimeID, r, inventory.Schemas); err != nil {
		return result, err
	}
	target, err := openDatabase("fleetops-db-"+r.InstanceID, r.Username, r.Password)
	if err != nil {
		return result, err
	}
	defer target.Close()
	if err = target.QueryRowContext(ctx, "SELECT @@server_uuid").Scan(&result.ServerUUID); err != nil {
		return result, err
	}
	if result.ServerUUID == r.SourceUUID {
		return result, fmt.Errorf("Replica 서버 UUID가 원본과 같습니다")
	}
	pauseStarted := time.Now()
	record("WRITE_PAUSE")
	err = WithWritePause(ctx, source, func(paused context.Context) error {
		if err := verifySource(paused, source, r); err != nil {
			return err
		}
		if err := validateSourceObjects(paused, r.Source.RuntimeID); err != nil {
			return err
		}
		current, err := collectInventory(paused, source)
		if err != nil {
			return err
		}
		if !reflect.DeepEqual(inventory, current) {
			return fmt.Errorf("준비 중 업무 스키마 정의가 변경되었습니다")
		}
		manifest := SeedManifest{SourceInstanceID: r.Source.InstanceID, Scope: InstanceUserDataScope, SourceUUID: r.SourceUUID, ServerVersion: SupportedSeedVersion, Schemas: current.Schemas}
		if err = source.QueryRowContext(paused, "SELECT @@GLOBAL.gtid_executed").Scan(&manifest.ExecutedGTID); err != nil {
			return err
		}
		manifest.SchemaFingerprint, err = schemaFingerprint(paused, r.Source.RuntimeID)
		if err != nil {
			return err
		}
		record("FULL_SEED_DUMP")
		path, checksum, err := b.dump(paused, r, current.Schemas)
		if err != nil {
			return err
		}
		manifest.Checksum = checksum
		if err = manifest.Validate(r.SourceUUID, current.Schemas); err != nil {
			return err
		}
		record("SEED_RESTORE")
		file, err := os.Open(path)
		if err != nil {
			return err
		}
		err = rootSQL(paused, runtime.RuntimeID, file)
		file.Close()
		if err != nil {
			return err
		}
		record("GTID_AND_DATA_VERIFICATION")
		if err = verifySeed(paused, source, target, current, manifest); err != nil {
			return err
		}
		result.Manifest = manifest
		return nil
	})
	if err != nil {
		return result, err
	}
	result.WritePausedMillis = time.Since(pauseStarted).Milliseconds()
	record("WRITE_RESUMED")
	if err = rootSQL(ctx, runtime.RuntimeID, strings.NewReader("SET PERSIST read_only=ON; SET PERSIST super_read_only=ON;")); err != nil {
		return result, err
	}
	data, err := json.MarshalIndent(result.Manifest, "", "  ")
	if err != nil {
		return result, err
	}
	if err = os.WriteFile(filepath.Join(b.Directory, "replica-"+r.InstanceID, "manifest.json"), data, 0600); err != nil {
		return result, err
	}
	record("SEED_VERIFIED")
	result.Verified = true
	return result, nil
}

func (b *SeedBuilder) validate(r CreateReplica) error {
	if b.Runtime == nil || b.HostID == "" || b.Directory == "" || b.Network == "" || r.Source.HostID != b.HostID || r.Source.VolumeID != r.Source.InstanceID || r.Source.CommandID == "" || !serverUUIDPattern.MatchString(r.InstanceID) || r.InstanceID == r.Source.InstanceID || r.CommandID == "" || r.ServerID < 2 {
		return fmt.Errorf("%w: Replica 대상 소유권·프로필 오류", port.ErrNoSideEffect)
	}
	validName := regexp.MustCompile(`^[a-z][a-z0-9_]{0,31}$`)
	if r.Username != "fleetops_admin" || len(r.Password) < 12 || !validName.MatchString(r.ServiceUsername) || r.ServiceUsername == "root" || r.ServiceUsername == r.Username || len(r.ServicePassword) < 12 {
		return fmt.Errorf("%w: Replica 계정 입력 오류", port.ErrNoSideEffect)
	}
	return nil
}

func verifySource(ctx context.Context, db *sql.DB, r CreateReplica) error {
	var uuid, version, gtid, consistency, format string
	var serverID uint32
	var readOnly, logBin, syncBin, flush int
	err := db.QueryRowContext(ctx, "SELECT @@server_uuid,@@version,@@server_id,@@gtid_mode,@@enforce_gtid_consistency,@@binlog_format,@@super_read_only,@@log_bin,@@sync_binlog,@@innodb_flush_log_at_trx_commit").Scan(&uuid, &version, &serverID, &gtid, &consistency, &format, &readOnly, &logBin, &syncBin, &flush)
	if err != nil {
		return err
	}
	if uuid != r.SourceUUID || version != SupportedSeedVersion || serverID == r.ServerID || gtid != "ON" || consistency != "ON" || format != "ROW" || readOnly != 0 || logBin != 1 || syncBin != 1 || flush != 1 {
		return fmt.Errorf("원본 UUID 또는 지원 복제 프로필이 다릅니다")
	}
	var binlogFile, include, exclude, executed string
	var position uint64
	if err = db.QueryRowContext(ctx, "SHOW BINARY LOG STATUS").Scan(&binlogFile, &position, &include, &exclude, &executed); err != nil {
		return err
	}
	if include != "" || exclude != "" {
		return fmt.Errorf("원본 Binlog 필터가 있어 전체 복제를 보장할 수 없습니다")
	}
	channels, err := db.QueryContext(ctx, "SHOW REPLICA STATUS")
	if err != nil {
		return err
	}
	defer channels.Close()
	if channels.Next() {
		return fmt.Errorf("다른 원본을 복제하는 서버는 Primary seed 원본으로 지원하지 않습니다")
	}
	return channels.Err()
}

func initializeReplica(ctx context.Context, container string, r CreateReplica, schemas []string) error {
	// 새 소유 볼륨에서만 실행한다. 계정 초기화가 독립 GTID를 만들지 않게 한다.
	var query strings.Builder
	query.WriteString("SET SESSION sql_log_bin=0; SET SESSION sql_mode='NO_BACKSLASH_ESCAPES'; RESET BINARY LOGS AND GTIDS; ")
	query.WriteString("CREATE USER 'fleetops_admin'@'%' IDENTIFIED BY " + sqlLiteral(r.Password) + "; GRANT SELECT, PROCESS, REPLICATION CLIENT ON *.* TO 'fleetops_admin'@'%'; ")
	user := sqlLiteral(r.ServiceUsername) + "@'%'"
	query.WriteString("CREATE USER " + user + " IDENTIFIED BY " + sqlLiteral(r.ServicePassword) + "; ")
	for _, schema := range schemas {
		query.WriteString("GRANT SELECT ON " + identifier(strings.ReplaceAll(schema, "_", `\_`)) + ".* TO " + user + "; ")
	}
	return rootSQL(ctx, container, strings.NewReader(query.String()))
}

func (b *SeedBuilder) dump(ctx context.Context, r CreateReplica, schemas []string) (string, string, error) {
	directory := filepath.Join(b.Directory, "replica-"+r.InstanceID)
	if err := os.MkdirAll(directory, 0700); err != nil {
		return "", "", err
	}
	path := filepath.Join(directory, "seed.sql")
	file, err := os.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if err != nil {
		return "", "", err
	}
	defer file.Close()
	args := []string{"--single-transaction", "--skip-lock-tables", "--skip-add-locks", "--skip-triggers", "--hex-blob", "--no-tablespaces", "--column-statistics=0", "--set-gtid-purged=ON", "--databases"}
	command := rootCommand(ctx, r.Source.RuntimeID, "mysqldump", append(args, schemas...)...)
	hash := sha256.New()
	command.Stdout = io.MultiWriter(file, hash)
	if err = command.Run(); err != nil {
		return path, "", fmt.Errorf("전체 seed 덤프 중단")
	}
	if err = file.Sync(); err != nil {
		return path, "", err
	}
	return path, hex.EncodeToString(hash.Sum(nil)), nil
}

func verifySeed(ctx context.Context, source, target *sql.DB, expected inventory, manifest SeedManifest) error {
	actual, err := collectInventory(ctx, target)
	if err != nil {
		return err
	}
	if !reflect.DeepEqual(actual, expected) {
		return fmt.Errorf("복원본 업무 스키마·PK 범위가 다릅니다")
	}
	var sourceMissing, targetExtra string
	err = target.QueryRowContext(ctx, "SELECT GTID_SUBTRACT(?,@@GLOBAL.gtid_executed),GTID_SUBTRACT(@@GLOBAL.gtid_executed,?)", manifest.ExecutedGTID, manifest.ExecutedGTID).Scan(&sourceMissing, &targetExtra)
	if err != nil {
		return err
	}
	if sourceMissing != "" || targetExtra != "" {
		return fmt.Errorf("복원본 GTID 기준점이 일치하지 않습니다")
	}
	for _, table := range expected.Tables {
		before, err := fingerprint(ctx, source, table)
		if err != nil {
			return err
		}
		after, err := fingerprint(ctx, target, table)
		if err != nil {
			return err
		}
		if before != after {
			return fmt.Errorf("PK 정렬 기반 업무 데이터 SHA-256 불일치")
		}
	}
	return nil
}
