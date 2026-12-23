package architecture

import (
	"go/parser"
	"go/token"
	"io/fs"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
)

// 계층의 허용 방향을 소스 import로 검사해 실행 기반 구현이 핵심 계층으로 새어 들어오는 것을 막는다.
func TestCoreDependenciesPointInward(t *testing.T) {
	forbidden := map[string][]string{
		"domain":      {"port", "application", "infra", "task"},
		"port":        {"application", "infra", "task"},
		"application": {"infra", "task"},
	}
	for layer, dependencies := range forbidden {
		err := filepath.WalkDir(filepath.Join("..", layer), func(path string, entry fs.DirEntry, walkErr error) error {
			if walkErr != nil {
				return walkErr
			}
			if entry.IsDir() || !strings.HasSuffix(path, ".go") || strings.HasSuffix(path, "_test.go") {
				return nil
			}
			file, parseErr := parser.ParseFile(token.NewFileSet(), path, nil, parser.ImportsOnly)
			if parseErr != nil {
				return parseErr
			}
			for _, spec := range file.Imports {
				importPath, quoteErr := strconv.Unquote(spec.Path.Value)
				if quoteErr != nil {
					return quoteErr
				}
				for _, dependency := range dependencies {
					prefix := "db-fleetops-agent/internal/" + dependency
					if importPath == prefix || strings.HasPrefix(importPath, prefix+"/") {
						t.Errorf("%s: %s 계층에서 %s 구현을 참조하면 안 됩니다", path, layer, dependency)
					}
				}
			}
			return nil
		})
		if err != nil {
			t.Fatal(err)
		}
	}
}
