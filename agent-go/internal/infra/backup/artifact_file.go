package backup

import "os"

// 초 단위 이름을 공유하지 않고 각 백업 파일을 배타적으로 생성한다.
func newDumpFile(dir, schema string) (*os.File, error) {
	return os.CreateTemp(dir, sanitizeFileName(schema)+"-*.sql")
}
