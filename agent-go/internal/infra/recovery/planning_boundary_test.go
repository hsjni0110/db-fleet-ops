package recovery

import (
	"encoding/json"
	"testing"
)

func TestCatalogCarriesExactSourceBoundaryForCutoverApproval(t *testing.T) {
	for _, scenario := range []struct {
		name string
		logs []logFile
		want Position
	}{
		{"백업 이후 변경 없음", nil, Position{"mysql-bin.000001", 300}},
		{"회전된 로그의 확정 구간", []logFile{{Name: "mysql-bin.000001", Start: 300, End: 900}, {Name: "mysql-bin.000002", Start: 4, End: 450}}, Position{"mysql-bin.000002", 450}},
	} {
		t.Run(scenario.name, func(t *testing.T) {
			result := catalog(manifest{Backup: Backup{Position: Position{"mysql-bin.000001", 300}}, Logs: scenario.logs})
			raw, _ := json.Marshal(result["sourceBoundary"])
			var actual Position
			if json.Unmarshal(raw, &actual) != nil || actual != scenario.want {
				t.Fatalf("승인 제외 범위의 마지막 원본 위치 누락: got=%+v want=%+v", actual, scenario.want)
			}
		})
	}
}
