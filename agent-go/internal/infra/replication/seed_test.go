package replication

import (
	"strings"
	"testing"
)

func TestPartialSchemaCannotSeedWholeInstance(t *testing.T) {
	manifest := SeedManifest{
		Scope: "SCHEMA", SourceUUID: "11111111-1111-1111-1111-111111111111",
		ServerVersion: "8.4.13", Schemas: []string{"orders"},
		ExecutedGTID: "11111111-1111-1111-1111-111111111111:1-100", Checksum: strings.Repeat("a", 64),
	}
	if err := manifest.Validate(manifest.SourceUUID, []string{"orders", "payments"}); err == nil {
		t.Fatal("전체 GTID를 기록한 부분 스키마를 전체 인스턴스 seed로 허용")
	}
	manifest.Scope = "INSTANCE_USER_DATA"
	if err := manifest.Validate(manifest.SourceUUID, []string{"orders", "payments"}); err == nil {
		t.Fatal("범위 이름만 변경한 불완전 업무 스키마 seed 허용")
	}
}

func TestSeedRequiresExactOriginAndCompleteSchemaInventory(t *testing.T) {
	manifest := SeedManifest{
		Scope: "INSTANCE_USER_DATA", SourceUUID: "11111111-1111-1111-1111-111111111111",
		ServerVersion: "8.4.13", Schemas: []string{"orders", "payments"},
		ExecutedGTID: "11111111-1111-1111-1111-111111111111:1-100", Checksum: strings.Repeat("a", 64),
	}
	if err := manifest.Validate(manifest.SourceUUID, []string{"payments", "orders"}); err != nil {
		t.Fatalf("동일한 전체 스키마 순서만 다르다고 거부: %v", err)
	}
	if err := manifest.Validate("22222222-2222-2222-2222-222222222222", manifest.Schemas); err == nil {
		t.Fatal("다른 원본의 seed 허용")
	}
	manifest.ExecutedGTID = ""
	if err := manifest.Validate(manifest.SourceUUID, manifest.Schemas); err == nil {
		t.Fatal("GTID 기준점 없는 seed 허용")
	}
}

func TestIncompleteSeedEvidenceIsRejected(t *testing.T) {
	valid := SeedManifest{Scope: "INSTANCE_USER_DATA", SourceUUID: "11111111-1111-1111-1111-111111111111", ServerVersion: "8.4.13", Schemas: []string{"orders"}, ExecutedGTID: "11111111-1111-1111-1111-111111111111:1-10", Checksum: strings.Repeat("a", 64)}
	cases := map[string]func(*SeedManifest){
		"지원하지 않는 버전": func(m *SeedManifest) { m.ServerVersion = "8.0.39" },
		"체크섬 누락":     func(m *SeedManifest) { m.Checksum = "" },
		"업무 스키마 없음":  func(m *SeedManifest) { m.Schemas = nil },
		"업무 스키마 중복":  func(m *SeedManifest) { m.Schemas = []string{"orders", "orders"} },
		"시스템 스키마 혼합": func(m *SeedManifest) { m.Schemas = []string{"mysql"} },
	}
	for name, change := range cases {
		t.Run(name, func(t *testing.T) {
			manifest := valid
			change(&manifest)
			if err := manifest.Validate(valid.SourceUUID, []string{"orders"}); err == nil {
				t.Fatal("불완전 seed 증거 허용")
			}
		})
	}
}

func TestSeedRejectsSchemaPrivilegePatterns(t *testing.T) {
	manifest := SeedManifest{Scope: InstanceUserDataScope, SourceUUID: "11111111-1111-1111-1111-111111111111", ServerVersion: SupportedSeedVersion, Schemas: []string{"m%"}, ExecutedGTID: "11111111-1111-1111-1111-111111111111:1", Checksum: strings.Repeat("a", 64)}
	if err := manifest.Validate(manifest.SourceUUID, manifest.Schemas); err == nil {
		t.Fatal("권한 패턴으로 해석될 스키마 이름을 지원 프로필로 허용")
	}
}
