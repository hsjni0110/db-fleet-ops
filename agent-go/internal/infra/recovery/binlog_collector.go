package recovery

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"hash/crc32"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"regexp"
	"strconv"
	"strings"
	"time"
)

var collectedGTIDPattern = regexp.MustCompile(`SET @@SESSION.GTID_NEXT= '([^']+)'`)

// 수신 끝과 확정 끝을 분리한다. 부분 이벤트는 보류하고 완전하지만 손상된 이벤트는 거부한다.
func completeEvents(raw []byte) (int, map[int]bool, error) {
	if len(raw) < 4 || !bytes.Equal(raw[:4], []byte{0xfe, 'b', 'i', 'n'}) {
		return 0, nil, fmt.Errorf("binlog 헤더 오류")
	}
	at := 4
	boundaries := map[int]bool{4: true}
	for at+19 <= len(raw) {
		size := int(binary.LittleEndian.Uint32(raw[at+9 : at+13]))
		if size < 23 || size > 1<<30 {
			return 0, nil, fmt.Errorf("binlog 이벤트 크기 오류")
		}
		if at+size > len(raw) {
			break
		}
		event := raw[at : at+size]
		// 첫 지원 프로필은 CRC32만 허용한다. checksum NONE은 확정하지 않는다.
		if crc32.ChecksumIEEE(event[:size-4]) != binary.LittleEndian.Uint32(event[size-4:]) {
			return 0, nil, fmt.Errorf("binlog 이벤트 체크섬 불일치")
		}
		if int(binary.LittleEndian.Uint32(event[13:17])) != at+size {
			return 0, nil, fmt.Errorf("binlog 이벤트 위치 불연속")
		}
		at += size
		boundaries[at] = true
	}
	return at, boundaries, nil
}
func committedBoundary(raw []byte, decoded string, start int) (int, time.Time, error) {
	complete, boundaries, err := completeEvents(raw)
	if err != nil {
		return 0, time.Time{}, err
	}
	if !boundaries[start] {
		return 0, time.Time{}, fmt.Errorf("기준점이 이벤트 경계가 아님")
	}
	end := start
	var committedAt time.Time
	for _, tx := range transactions(decoded) {
		if tx.start < start {
			continue
		}
		if tx.end > complete {
			break
		}
		if !boundaries[tx.start] || !boundaries[tx.end] || tx.at.IsZero() {
			return 0, time.Time{}, fmt.Errorf("트랜잭션 경계·커밋 시각 미확인")
		}
		end = tx.end
		committedAt = tx.at
	}
	return end, committedAt, nil
}

// 내용 기반 식별과 파일·디렉터리 fsync로 재게시를 멱등 처리한다.
func (r Runner) publishArchive(m manifest, files map[string][]byte) (manifest, error) {
	id, err := archiveContentID(m)
	if err != nil {
		return m, err
	}
	m.ID = id
	encoded, err := json.Marshal(m)
	if err != nil {
		return m, err
	}
	target := filepath.Join(r.root(), m.ID)
	if _, err = os.Stat(target); err == nil {
		saved, e := os.ReadFile(filepath.Join(target, "manifest.json"))
		if e != nil || !bytes.Equal(saved, encoded) {
			return m, fmt.Errorf("확정 manifest 충돌")
		}
		for _, log := range m.Logs {
			data, e := os.ReadFile(filepath.Join(target, log.Name))
			if e != nil || hash(data) != log.Checksum {
				return m, fmt.Errorf("확정 파일 누락·손상")
			}
		}
		if err = syncDirectory(r.root()); err != nil {
			return m, err
		}
		return m, nil
	} else if !os.IsNotExist(err) {
		return m, err
	}
	if err = os.MkdirAll(r.root(), 0700); err != nil {
		return m, err
	}
	stage, err := os.MkdirTemp(r.root(), ".collecting-")
	if err != nil {
		return m, err
	}
	defer os.RemoveAll(stage)
	for _, log := range m.Logs {
		if filepath.Base(log.Name) != log.Name || log.Name == "." || log.Name == ".." || hash(files[log.Name]) != log.Checksum {
			return m, fmt.Errorf("게시 파일 식별·체크섬 불일치")
		}
		if err = writeSynced(filepath.Join(stage, log.Name), files[log.Name]); err != nil {
			return m, err
		}
	}
	if r.publicationBarrier != nil {
		r.publicationBarrier("FILES_SYNCED")
	}
	if err = writeSynced(filepath.Join(stage, "manifest.json"), encoded); err != nil {
		return m, err
	}
	if err = syncDirectory(stage); err != nil {
		return m, err
	}
	if err = os.Rename(stage, target); err != nil {
		return m, err
	}
	if r.publicationBarrier != nil {
		r.publicationBarrier("RENAMED")
	}
	if err = syncDirectory(r.root()); err != nil {
		return m, err
	}
	if r.publicationBarrier != nil {
		r.publicationBarrier("PUBLISHED")
	}
	return m, nil
}
func writeSynced(path string, data []byte) error {
	f, err := os.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if err != nil {
		return err
	}
	defer f.Close()
	if _, err = f.Write(data); err != nil {
		return err
	}
	return f.Sync()
}
func syncDirectory(path string) error {
	f, err := os.Open(path)
	if err != nil {
		return err
	}
	defer f.Close()
	return f.Sync()
}

// Collection은 수신 좌표와 파일 영속화로 확정한 복구 근거를 별도로 보고한다.
type Collection struct {
	Warning     string    `json:"warning,omitempty"`
	ArchiveID   string    `json:"archiveId"`
	Received    Position  `json:"received"`
	Confirmed   Position  `json:"confirmed"`
	ConfirmedAt string    `json:"confirmedAt"`
	Logs        []logFile `json:"logs"`
	ServerUUID  string    `json:"serverUuid"`
}

// ponytail: 현재 전체 파일을 메모리에 읽는다. 대형 로그 운영 전 스트리밍·저장 예산 검증이 필요하다.
func (r Runner) Collect(ctx context.Context, req Request) (Collection, error) {
	var result Collection
	lock, lockErr := r.artifactLock(req.Backup.TaskID)
	if lockErr != nil {
		return result, lockErr
	}
	defer unlockArtifact(lock)
	if _, err := os.Lstat(r.retirementPath(req.Backup.TaskID)); !os.IsNotExist(err) {
		return result, fmt.Errorf("정리된 산출물 수집 금지")
	}
	if req.Backup.TaskID <= 0 || req.Backup.SourceServerUUID == "" {
		return result, fmt.Errorf("출처가 확인된 백업 필요")
	}
	if _, err := r.backupFile(req.Backup); err != nil {
		return result, err
	}
	checkpoint := filepath.Join(r.root(), fmt.Sprintf("protection-%d.json", req.Backup.TaskID))
	m := manifest{Host: req.Host, Port: req.Port, DatabaseID: req.DatabaseID, DatabaseName: req.DatabaseName, Schema: req.Schema, ServerUUID: req.Backup.SourceServerUUID, Backup: req.Backup, CapturedAt: req.Backup.CreatedAt, Logs: []logFile{}}
	files := map[string][]byte{}
	if encoded, err := os.ReadFile(checkpoint); err == nil {
		var previous manifest
		if json.Unmarshal(encoded, &previous) != nil || !reflect.DeepEqual(previous.Backup, req.Backup) || previous.ServerUUID != m.ServerUUID {
			return result, fmt.Errorf("체크포인트 출처 불일치")
		}
		expectedID, idErr := archiveContentID(previous)
		if idErr != nil || expectedID != previous.ID {
			return result, fmt.Errorf("체크포인트 근거 변경")
		}
		m = previous
		for _, log := range m.Logs {
			data, e := os.ReadFile(filepath.Join(r.root(), m.ID, log.Name))
			if e != nil || hash(data) != log.Checksum {
				return result, fmt.Errorf("저장된 구간 누락·손상")
			}
			files[log.Name] = data
		}
	} else if !os.IsNotExist(err) {
		return result, err
	}
	if len(m.Logs) > 0 {
		tail := m.Logs[len(m.Logs)-1]
		result = Collection{ArchiveID: m.ID, Received: Position{File: tail.Name, Position: tail.End}, Confirmed: Position{File: tail.Name, Position: tail.End}, ConfirmedAt: m.CapturedAt, Logs: append([]logFile(nil), m.Logs...), ServerUUID: m.ServerUUID}
	}
	db, err := sourceDB(ctx, req)
	if err != nil {
		return result, err
	}
	defer db.Close()
	var uuid, format, checksum, gtidMode string
	if err = db.QueryRowContext(ctx, "SELECT @@server_uuid,@@binlog_format,@@binlog_checksum,@@gtid_mode").Scan(&uuid, &format, &checksum, &gtidMode); err != nil || uuid != m.ServerUUID || format != "ROW" || checksum != "CRC32" || gtidMode != "ON" {
		return result, fmt.Errorf("수집 원본 UUID·ROW·CRC32·GTID 불일치")
	}
	var last Position
	var doDB, ignoreDB, gtid string
	err = db.QueryRowContext(ctx, "SHOW BINARY LOG STATUS").Scan(&last.File, &last.Position, &doDB, &ignoreDB, &gtid)
	if err != nil {
		err = db.QueryRowContext(ctx, "SHOW MASTER STATUS").Scan(&last.File, &last.Position, &doDB, &ignoreDB, &gtid)
	}
	if err != nil || doDB != "" || ignoreDB != "" {
		return result, fmt.Errorf("Binlog 좌표·필터 확인 실패")
	}
	result.Received = last
	first := req.Backup.Position.File
	if len(m.Logs) > 0 {
		first = m.Logs[len(m.Logs)-1].Name
	}
	names, err := sourceLogNames(ctx, db, first, last.File)
	if err != nil {
		return result, err
	}
	defaults, err := remoteDefaults(req)
	if err != nil {
		return result, err
	}
	defer os.Remove(defaults)
	if err = os.MkdirAll(r.root(), 0700); err != nil {
		return result, err
	}
	stage, err := os.MkdirTemp(r.root(), ".receive-")
	if err != nil {
		return result, err
	}
	defer os.RemoveAll(stage)
	for index, name := range names {
		if !regexp.MustCompile(`^[A-Za-z0-9_-]+\.[0-9]+$`).MatchString(name) {
			return result, fmt.Errorf("수집 파일명 오류")
		}
		cmd := exec.CommandContext(ctx, "mysqlbinlog", "--defaults-extra-file="+defaults, "--read-from-remote-server", "--raw", "--result-file="+stage+string(filepath.Separator), name)
		if err = cmd.Run(); err != nil {
			return result, fmt.Errorf("Binlog 수신 실패 · 이전 확정점 유지")
		}
		path := filepath.Join(stage, name)
		raw, err := os.ReadFile(path)
		if err != nil {
			return result, err
		}
		if name == last.File && len(raw) > last.Position {
			raw = raw[:last.Position]
		}
		complete, _, err := completeEvents(raw)
		if err != nil {
			return result, err
		}
		if err = os.WriteFile(path, raw[:complete], 0600); err != nil {
			return result, err
		}
		decoded, err := exec.CommandContext(ctx, "mysqlbinlog", "--verify-binlog-checksum", "--base64-output=DECODE-ROWS", "-vv", path).Output()
		if err != nil {
			return result, fmt.Errorf("Binlog 해석 실패")
		}
		start := 4
		if name == req.Backup.Position.File {
			start = req.Backup.Position.Position
		}
		end, at, err := committedBoundary(raw, string(decoded), start)
		if err != nil {
			return result, err
		}
		// 다운로드는 별도 연결이므로 실제 거래 GTID를 관측 원본의 실행 집합과 대조한다.
		// 다른 서버의 정상 CRC 로그도 허용하지 않으며 익명 거래는 출처 증거로 쓰지 않는다.
		var downloaded []string
		for _, transaction := range transactions(string(decoded)) {
			if transaction.end > end {
				break
			}
			match := collectedGTIDPattern.FindStringSubmatch(transaction.evidence)
			if len(match) != 2 || match[1] == "ANONYMOUS" || match[1] == "AUTOMATIC" {
				return result, fmt.Errorf("수신 거래 GTID 출처 미확인")
			}
			downloaded = append(downloaded, match[1])
		}
		if len(downloaded) > 0 {
			var included int
			if err = db.QueryRowContext(ctx, "SELECT GTID_SUBSET(?,?),@@server_uuid", strings.Join(downloaded, ","), gtid).Scan(&included, &uuid); err != nil || included != 1 || uuid != m.ServerUUID {
				return result, fmt.Errorf("수신 거래 GTID가 관측 원본 실행 집합과 불일치")
			}
		}
		if index+1 < len(names) {
			// 회전 이벤트의 다음 파일과 실제 목록이 일치해야 파일 사이의 공백이 없다.
			next := names[index+1]
			if !strings.Contains(string(decoded), "Rotate to "+next+"  pos: 4") || end > complete {
				return result, fmt.Errorf("Binlog 회전 연결 근거 없음")
			}
			end = complete
		}
		if previous, ok := files[name]; ok && (len(previous) > end || !bytes.Equal(previous, raw[:len(previous)])) {
			return result, fmt.Errorf("재연결 구간 내용 불일치")
		}
		data := append([]byte(nil), raw[:end]...)
		files[name] = data
		log := logFile{Name: name, Checksum: hash(data), Start: start, End: end}
		if len(m.Logs) > 0 && m.Logs[len(m.Logs)-1].Name == name {
			m.Logs[len(m.Logs)-1] = log
		} else {
			m.Logs = append(m.Logs, log)
		}
		previousAt, _ := time.Parse(time.RFC3339Nano, m.CapturedAt)
		if !at.IsZero() && at.After(previousAt) {
			m.CapturedAt = at.UTC().Format(time.RFC3339Nano)
		}
	}
	if err = db.QueryRowContext(ctx, "SELECT @@server_uuid").Scan(&uuid); err != nil || uuid != m.ServerUUID {
		return result, fmt.Errorf("수집 종료 출처 변경")
	}
	m, err = r.publishArchive(m, files)
	if err != nil {
		return result, err
	}
	encoded, _ := json.Marshal(m)
	temp, err := os.CreateTemp(r.root(), ".checkpoint-")
	if err != nil {
		return result, err
	}
	defer os.Remove(temp.Name())
	if _, err = temp.Write(encoded); err == nil {
		err = temp.Sync()
	}
	closeErr := temp.Close()
	if err != nil {
		return result, err
	}
	if closeErr != nil {
		return result, closeErr
	}
	if err = os.Rename(temp.Name(), checkpoint); err != nil {
		return result, err
	}
	if err = syncDirectory(r.root()); err != nil {
		return result, err
	}
	tail := m.Logs[len(m.Logs)-1]
	result.ArchiveID = m.ID
	result.Confirmed = Position{File: tail.Name, Position: tail.End}
	result.ConfirmedAt = m.CapturedAt
	result.Logs = m.Logs
	result.ServerUUID = m.ServerUUID
	return result, nil
}

func archiveContentID(m manifest) (string, error) {
	m.ID = ""
	encoded, err := json.Marshal(m)
	if err != nil {
		return "", err
	}
	number, _ := strconv.ParseUint(hash(encoded)[:16], 16, 64)
	return "archive-" + strconv.FormatUint(number, 10), nil
}
