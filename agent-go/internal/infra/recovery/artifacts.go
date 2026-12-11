package recovery

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"regexp"
	"strconv"
	"strings"
	"time"
)

const binlogHeaderBytes = 4

type logFile struct {
	Name     string `json:"name"`
	Checksum string `json:"checksum"`
	Start    int    `json:"start"`
	End      int    `json:"end"`
}
type manifest struct {
	Host         string    `json:"host"`
	Port         int       `json:"port"`
	ID           string    `json:"id"`
	DatabaseID   int64     `json:"databaseId"`
	DatabaseName string    `json:"databaseName"`
	Schema       string    `json:"schema"`
	ServerUUID   string    `json:"serverUuid"`
	CapturedAt   string    `json:"capturedAt"`
	Backup       Backup    `json:"backup"`
	Logs         []logFile `json:"logs"`
}

func hash(data []byte) string { s := sha256.Sum256(data); return hex.EncodeToString(s[:]) }
func (r Runner) root() string { return filepath.Join(r.BackupDirectory, "recovery") }
func (r Runner) backupFile(b Backup) ([]byte, error) {
	root, err := filepath.Abs(r.BackupDirectory)
	if err != nil {
		return nil, err
	}
	path, err := filepath.EvalSymlinks(b.File)
	if err != nil {
		return nil, fmt.Errorf("백업 파일 조회 실패")
	}
	rel, err := filepath.Rel(root, path)
	if err != nil || rel == ".." || strings.HasPrefix(rel, ".."+string(filepath.Separator)) {
		return nil, fmt.Errorf("Agent 백업 경로 불일치")
	}
	data, err := os.ReadFile(path)
	if err != nil || hash(data) != b.Checksum {
		return nil, fmt.Errorf("백업 체크섬 불일치")
	}
	return data, nil
}
func (r Runner) capture(ctx context.Context, req Request) (manifest, error) {
	m := manifest{Host: req.Host, Port: req.Port, DatabaseID: req.DatabaseID, DatabaseName: req.DatabaseName, Schema: req.Schema, Backup: req.Backup, Logs: []logFile{}}
	if req.Backup.JobID == 0 || req.Backup.Position.File == "" || len(req.Backup.Tables) == 0 {
		return m, fmt.Errorf("검증된 백업·binlog 좌표 필수")
	}
	if _, err := r.backupFile(req.Backup); err != nil {
		return m, err
	}
	db, err := sourceDB(ctx, req)
	if err != nil {
		return m, err
	}
	defer db.Close()
	var format string
	if err = db.QueryRowContext(ctx, "SELECT @@server_uuid,@@binlog_format").Scan(&m.ServerUUID, &format); err != nil || format != "ROW" {
		return m, fmt.Errorf("ROW binlog 설정·조회 권한 필요")
	}
	var last Position
	var binlogDoDB, binlogIgnoreDB, executedGTIDSet string
	if err = db.QueryRowContext(ctx, "SHOW MASTER STATUS").Scan(&last.File, &last.Position, &binlogDoDB, &binlogIgnoreDB, &executedGTIDSet); err != nil {
		return m, fmt.Errorf("binlog 좌표 조회 실패")
	}
	if m.ServerUUID == "" || m.ServerUUID != req.Backup.SourceServerUUID {
		return m, fmt.Errorf("백업·binlog 원본 서버 UUID 불일치")
	}
	m.CapturedAt = time.Now().UTC().Format(time.RFC3339Nano)
	names, err := sourceLogNames(ctx, db, req.Backup.Position.File, last.File)
	if err != nil {
		return m, err
	}
	if err = os.MkdirAll(r.root(), 0700); err != nil {
		return m, err
	}
	folder, err := os.MkdirTemp(r.root(), "archive-")
	if err != nil {
		return m, err
	}
	m.ID = filepath.Base(folder)
	committed := false
	defer func() {
		if !committed {
			os.RemoveAll(folder)
		}
	}()
	defaults, err := remoteDefaults(req)
	if err != nil {
		return m, err
	}
	defer os.Remove(defaults)
	for _, name := range names {
		if !regexp.MustCompile(`^[A-Za-z0-9_.-]+$`).MatchString(name) {
			return m, fmt.Errorf("binlog 파일명 오류")
		}
		cmd := exec.CommandContext(ctx, "mysqlbinlog", "--defaults-extra-file="+defaults, "--read-from-remote-server", "--raw", "--verify-binlog-checksum", "--result-file="+folder+string(filepath.Separator), name)
		if err = cmd.Run(); err != nil {
			return m, fmt.Errorf("원본 binlog 수집 실패 · REPLICATION SLAVE 권한 확인 필요")
		}
		path := filepath.Join(folder, name)
		if name == last.File {
			if err = os.Truncate(path, int64(last.Position)); err != nil {
				return m, err
			}
		}
		data, err := os.ReadFile(path)
		if err != nil {
			return m, err
		}
		start := binlogHeaderBytes
		if name == req.Backup.Position.File {
			start = req.Backup.Position.Position
		}
		if start > len(data) {
			return m, fmt.Errorf("백업 binlog 좌표 범위 오류")
		}
		m.Logs = append(m.Logs, logFile{name, hash(data), start, len(data)})
	}
	encoded, _ := json.Marshal(m)
	if err = os.WriteFile(filepath.Join(folder, "manifest.json"), encoded, 0600); err != nil {
		return m, err
	}
	committed = true
	return m, nil
}
func (r Runner) decode(ctx context.Context, m manifest) ([]DecodedLog, error) {
	out := []DecodedLog{}
	for _, log := range m.Logs {
		path := filepath.Join(r.root(), m.ID, log.Name)
		data, err := os.ReadFile(path)
		if err != nil || hash(data) != log.Checksum {
			return nil, fmt.Errorf("binlog 체크섬 불일치")
		}
		decoded, err := exec.CommandContext(ctx, "mysqlbinlog", "--verify-binlog-checksum", "--base64-output=DECODE-ROWS", "-vv", path).Output()
		if err != nil {
			return nil, fmt.Errorf("binlog 해석·체크섬 검사 실패")
		}
		boundaries := map[int]bool{len(data): true}
		for _, v := range regexp.MustCompile(`(?m)^# at (\d+)$`).FindAllStringSubmatch(string(decoded), -1) {
			n, _ := strconv.Atoi(v[1])
			boundaries[n] = true
		}
		if !boundaries[log.Start] {
			return nil, fmt.Errorf("백업 binlog 시작 경계 불일치")
		}
		for _, tx := range transactions(string(decoded)) {
			if !boundaries[tx.end] {
				return nil, fmt.Errorf("binlog 트랜잭션 불연속")
			}
		}
		out = append(out, DecodedLog{log.Name, string(decoded), log.Start, log.End})
	}
	return out, nil
}
func (r Runner) artifacts(ctx context.Context, req Request) (manifest, error) {
	var m manifest
	id, _ := req.Plan["archiveId"].(string)
	if !regexp.MustCompile(`^archive-[0-9]+$`).MatchString(id) {
		return m, fmt.Errorf("복구 아카이브 식별자 오류")
	}
	data, err := os.ReadFile(filepath.Join(r.root(), id, "manifest.json"))
	if err != nil {
		return m, fmt.Errorf("복구 아카이브 조회 실패")
	}
	if json.Unmarshal(data, &m) != nil {
		return m, fmt.Errorf("복구 아카이브 형식 오류")
	}
	if m.Host != req.Host || m.Port != req.Port || m.ID != id || m.DatabaseID != req.DatabaseID || m.DatabaseName != req.DatabaseName || m.Schema != req.Schema || !reflect.DeepEqual(m.Backup, req.Backup) {
		return m, fmt.Errorf("DB·백업 매핑 변경")
	}
	if _, err = r.backupFile(m.Backup); err != nil {
		return m, err
	}
	req.Purpose, _ = req.Plan["purpose"].(string)
	req.IncidentAt, _ = req.Plan["incidentAt"].(string)
	raw, _ := json.Marshal(req.Plan["excludedTransactions"])
	_ = json.Unmarshal(raw, &req.Excluded)
	current, err := r.makePlan(ctx, req, m)
	if err != nil {
		return m, err
	}
	encoded, _ := json.Marshal(current)
	var normalized map[string]any
	_ = json.Unmarshal(encoded, &normalized)
	if !reflect.DeepEqual(normalized, req.Plan) || len(current["blockers"].([]string)) > 0 {
		return m, fmt.Errorf("계획 근거 변경 · 계획 재생성 필요")
	}
	return m, nil
}

func sourceLogNames(ctx context.Context, db *sql.DB, firstFile, lastFile string) ([]string, error) {
	rows, err := db.QueryContext(ctx, "SHOW BINARY LOGS")
	if err != nil {
		return nil, fmt.Errorf("binlog 목록 조회 실패")
	}
	defer rows.Close()
	columns, _ := rows.Columns()
	names := []string{}
	found := false
	ended := false
	for rows.Next() {
		vals := make([]sql.RawBytes, len(columns))
		ptrs := make([]any, len(columns))
		for i := range vals {
			ptrs[i] = &vals[i]
		}
		if err = rows.Scan(ptrs...); err != nil {
			return nil, err
		}
		name := string(vals[0])
		if name == firstFile {
			found = true
		}
		if found && !ended {
			names = append(names, name)
		}
		if name == lastFile {
			ended = true
		}
	}
	if err = rows.Err(); err != nil {
		return nil, err
	}
	if !found || !ended {
		return nil, fmt.Errorf("백업 이후 binlog 누락")
	}
	return names, nil
}
