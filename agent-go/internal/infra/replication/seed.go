package replication

import (
	"fmt"
	"regexp"
	"strings"
)

const (
	InstanceUserDataScope = "INSTANCE_USER_DATA"
	SupportedSeedVersion  = "8.4.13"
)

var (
	serverUUIDPattern = regexp.MustCompile(`^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$`)
	schemaNamePattern = regexp.MustCompile(`^[a-z][a-z0-9_]{0,63}$`)
	sha256Pattern     = regexp.MustCompile(`^[0-9a-f]{64}$`)
)

// SeedManifest는 전체 업무 스키마의 출처와 복제 시작 기준점을 보관한다.
type SeedManifest struct {
	SchemaFingerprint string   `json:"schemaFingerprint,omitempty"`
	SourceInstanceID  string   `json:"sourceInstanceId"`
	Scope             string   `json:"scope"`
	SourceUUID        string   `json:"sourceUuid"`
	ServerVersion     string   `json:"serverVersion"`
	Schemas           []string `json:"schemas"`
	ExecutedGTID      string   `json:"executedGtid"`
	Checksum          string   `json:"checksum"`
}

// Validate는 수집한 원본 정보와 manifest의 범위를 비교한다.
// 파일 체크섬 실측과 GTID 문법·포함 관계 검증은 실제 MySQL 연동 단계에서 수행한다.
func (m SeedManifest) Validate(expectedSource string, expectedSchemas []string) error {
	if m.Scope != InstanceUserDataScope {
		return fmt.Errorf("전체 업무 스키마 seed가 아닙니다")
	}
	if !serverUUIDPattern.MatchString(m.SourceUUID) || !strings.EqualFold(m.SourceUUID, expectedSource) {
		return fmt.Errorf("seed 원본 UUID가 일치하지 않습니다")
	}
	if m.ServerVersion != SupportedSeedVersion {
		return fmt.Errorf("지원하지 않는 seed 서버 버전입니다")
	}
	if strings.TrimSpace(m.ExecutedGTID) == "" {
		return fmt.Errorf("seed GTID 기준점이 없습니다")
	}
	if !sha256Pattern.MatchString(m.Checksum) {
		return fmt.Errorf("seed SHA-256 체크섬 형식이 올바르지 않습니다")
	}
	return validateSchemaInventory(m.Schemas, expectedSchemas)
}

func validateSchemaInventory(actual, expected []string) error {
	actualSet, err := userSchemaSet(actual)
	if err != nil {
		return err
	}
	expectedSet, err := userSchemaSet(expected)
	if err != nil {
		return err
	}
	if len(actualSet) != len(expectedSet) {
		return fmt.Errorf("seed에 포함된 업무 스키마 범위가 원본과 다릅니다")
	}
	for schema := range expectedSet {
		if _, exists := actualSet[schema]; !exists {
			return fmt.Errorf("seed에 원본 업무 스키마가 누락되었습니다")
		}
	}
	return nil
}

func userSchemaSet(schemas []string) (map[string]struct{}, error) {
	if len(schemas) == 0 {
		return nil, fmt.Errorf("업무 스키마 목록이 비어 있습니다")
	}
	result := make(map[string]struct{}, len(schemas))
	for _, schema := range schemas {
		if !schemaNamePattern.MatchString(schema) {
			return nil, fmt.Errorf("지원 프로필 밖의 업무 스키마 이름입니다")
		}
		switch strings.ToLower(schema) {
		case "", "mysql", "sys", "information_schema", "performance_schema":
			return nil, fmt.Errorf("업무 스키마 목록에 허용되지 않는 스키마가 있습니다")
		}
		if _, exists := result[schema]; exists {
			return nil, fmt.Errorf("업무 스키마 목록에 중복이 있습니다")
		}
		result[schema] = struct{}{}
	}
	return result, nil
}
