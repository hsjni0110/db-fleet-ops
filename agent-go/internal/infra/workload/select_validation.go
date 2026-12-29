package workload

import (
	"fmt"
	"strings"
	"unicode"
)

// ValidateSelect는 단일 조회문만 허용한다. DB의 읽기 전용 트랜잭션과 함께 적용한다.
func ValidateSelect(query string) error {
	if len(query) == 0 || len(query) > 65536 {
		return fmt.Errorf("SELECT는 1~65536바이트여야 합니다")
	}
	var words []string
	ended := false
	for i := 0; i < len(query); {
		c := query[i]
		if unicode.IsSpace(rune(c)) {
			i++
			continue
		}
		if c == '#' || (c == '-' && i+2 < len(query) && query[i+1] == '-' && query[i+2] <= 32) {
			for i < len(query) && query[i] != '\n' {
				i++
			}
			continue
		}
		if c == '/' && i+1 < len(query) && query[i+1] == '*' {
			if i+2 < len(query) && (query[i+2] == '!' || query[i+2] == '+') {
				return fmt.Errorf("실행 주석과 SQL 힌트는 지원하지 않습니다")
			}
			end := strings.Index(query[i+2:], "*/")
			if end < 0 {
				return fmt.Errorf("닫히지 않은 주석")
			}
			i += end + 4
			continue
		}
		if ended {
			return fmt.Errorf("단일 SELECT만 허용합니다")
		}
		if c == ';' {
			ended = true
			i++
			continue
		}
		if c == '\'' || c == '"' || c == '`' {
			quote := c
			i++
			closed := false
			for i < len(query) {
				if query[i] == '\\' {
					return fmt.Errorf("백슬래시 대신 따옴표를 두 번 사용하세요")
				}
				if query[i] == quote {
					i++
					if i < len(query) && query[i] == quote {
						i++
						continue
					}
					closed = true
					break
				}
				i++
			}
			if !closed {
				return fmt.Errorf("닫히지 않은 문자열")
			}
			continue
		}
		if c == '?' {
			return fmt.Errorf("바인딩 변수 대신 조회 값을 직접 입력하세요")
		}
		if c == '@' || c == ':' {
			return fmt.Errorf("세션 변수와 대입은 지원하지 않습니다")
		}
		if (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_' {
			start := i
			for i < len(query) && ((query[i] >= 'a' && query[i] <= 'z') || (query[i] >= 'A' && query[i] <= 'Z') || (query[i] >= '0' && query[i] <= '9') || query[i] == '_') {
				i++
			}
			words = append(words, strings.ToUpper(query[start:i]))
			continue
		}
		i++
	}
	if len(words) == 0 || (words[0] != "SELECT" && words[0] != "WITH") {
		return fmt.Errorf("SELECT 또는 WITH SELECT만 허용합니다")
	}
	for _, word := range words {
		switch word {
		case "INSERT", "UPDATE", "DELETE", "REPLACE", "CREATE", "ALTER", "DROP", "TRUNCATE", "CALL", "INTO", "FOR", "LOCK", "GET_LOCK", "RELEASE_LOCK", "RELEASE_ALL_LOCKS", "LOAD_FILE":
			return fmt.Errorf("조회 부하에서 지원하지 않는 SQL 요소: %s", word)
		}
	}
	return nil
}
