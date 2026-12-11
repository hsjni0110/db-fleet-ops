package recovery

import (
	"context"
	"db-fleetops-agent/internal/port"
	"errors"
	"os"
	"path/filepath"
	"testing"
)

func TestExecuteValidatesCandidateBeforeArchive(t *testing.T) {
	runner := Runner{BackupDirectory: t.TempDir()}
	result, err := runner.Execute(context.Background(), Request{Action: "restore"})
	if err == nil || err.Error() != "복구 인스턴스 ID 오류" || result != nil {
		t.Fatalf("expected candidate validation before archive access, got %v, %v", result, err)
	}
	result, err = runner.Execute(context.Background(), Request{Action: "restore", CandidateID: "12345678-1234-1234-1234-123456789abc"})
	if err != nil || result["invalidated"] != true || result["error"] != "복구 아카이브 식별자 오류" {
		t.Fatalf("expected durable invalidation for missing archive, got %v, %v", result, err)
	}
}

func TestBackupFileRejectsSymlinkEscapeAndChangedContents(t *testing.T) {
	root, err := filepath.EvalSymlinks(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	runner := Runner{BackupDirectory: root}
	data := []byte("verified dump")
	path := filepath.Join(root, "backup.sql")
	if err := os.WriteFile(path, data, 0600); err != nil {
		t.Fatal(err)
	}
	backup := Backup{File: path, Checksum: hash(data)}
	if _, err := runner.backupFile(backup); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, []byte("changed dump"), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := runner.backupFile(backup); err == nil || err.Error() != "백업 체크섬 불일치" {
		t.Fatalf("expected checksum failure, got %v", err)
	}
	outside := filepath.Join(t.TempDir(), "backup.sql")
	if err := os.WriteFile(outside, data, 0600); err != nil {
		t.Fatal(err)
	}
	link := filepath.Join(root, "linked.sql")
	if err := os.Symlink(outside, link); err != nil {
		t.Fatal(err)
	}
	backup.File = link
	if _, err := runner.backupFile(backup); err == nil || err.Error() != "Agent 백업 경로 불일치" {
		t.Fatalf("expected path validation before checksum, got %v", err)
	}
}

func TestReplayClaimsOnceBeforeParsingRanges(t *testing.T) {
	commands := t.TempDir()
	// 재생 시작 표시를 생성하지 못하면 잘못된 범위 요청 데이터를 디코딩하기 전에 중단해야 합니다.
	if err := os.WriteFile(filepath.Join(commands, "docker"), []byte("#!/bin/sh\nexit 1\n"), 0700); err != nil {
		t.Fatal(err)
	}
	t.Setenv("PATH", commands)
	err := (Runner{}).replay(context.Background(), "candidate", Request{Plan: map[string]any{"ranges": "malformed"}}, manifest{})
	if err == nil || err.Error() != "binlog 중복 재생 차단 · 신규 인스턴스 복구 필요" {
		t.Fatalf("expected replay guard failure first, got %v", err)
	}
}

func TestRestoreStartsCandidateBeforeReadingDump(t *testing.T) {
	commands := t.TempDir()
	if err := os.WriteFile(filepath.Join(commands, "docker"), []byte("#!/bin/sh\nexit 1\n"), 0700); err != nil {
		t.Fatal(err)
	}
	t.Setenv("PATH", commands)
	err := (Runner{}).restore(context.Background(), "candidate", Request{})
	if err == nil || err.Error() != "Agent 실행 오류 · Docker·복구 DB 연결 및 권한 확인 필요 (info)" {
		t.Fatalf("expected container startup failure before dump access, got %v", err)
	}
}

func TestRestoreFailureKeepsResourceReceipt(t *testing.T) {
	commands := t.TempDir()
	if err := os.WriteFile(filepath.Join(commands, "docker"), []byte("#!/bin/sh\nexit 0\n"), 0700); err != nil {
		t.Fatal(err)
	}
	t.Setenv("PATH", commands)
	id := "12345678-1234-1234-1234-123456789abc"
	r := Runner{BackupDirectory: t.TempDir(), Runtime: receiptRuntime{}, HostID: "host"}
	err := r.restore(context.Background(), "candidate", Request{CandidateID: id})
	var failure *resourceFailure
	if !errors.As(err, &failure) {
		t.Fatalf("생성 후 실패의 자원 누락: %v", err)
	}
	result := failure.result()
	resource := result["resource"].(map[string]any)
	if resource["volumeId"] != id || resource["runtimeId"] != "container" || result["candidateId"] != id {
		t.Fatalf("실패 자원 불일치: %v", result)
	}
}

type receiptRuntime struct{}

func (receiptRuntime) Ensure(_ context.Context, s port.InstanceSpec) (port.RuntimeInstance, error) {
	return port.RuntimeInstance{RuntimeID: "container", VolumeID: s.VolumeID, Created: true, State: "running"}, nil
}
func (receiptRuntime) Inspect(context.Context, port.InstanceRef) (port.RuntimeInstance, error) {
	return port.RuntimeInstance{}, nil
}
func (receiptRuntime) Stop(context.Context, port.InstanceRef) error   { return nil }
func (receiptRuntime) Remove(context.Context, port.InstanceRef) error { return nil }
