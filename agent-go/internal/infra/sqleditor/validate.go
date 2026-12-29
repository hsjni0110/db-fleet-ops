package sqleditor

import (
	"fmt"
	"regexp"
	"strings"
	"unicode"
)

// ValidateSQL은 문자열·주석 밖 문장 구분자를 검사한다. 실행 주석은 별도 SQL을 숨길 수 있어 거부한다.
func ValidateSQL(s string) error {
	if len(s) == 0 || len(s) > 65536 {
		return fmt.Errorf("SQL 크기 제한")
	}
	ended, meaningful := false, false
	for i := 0; i < len(s); {
		c := s[i]
		if unicode.IsSpace(rune(c)) {
			i++
			continue
		}
		if c == '#' || (c == '-' && i+2 < len(s) && s[i+1] == '-' && s[i+2] <= 32) {
			for i < len(s) && s[i] != '\n' {
				i++
			}
			continue
		}
		if c == '/' && i+1 < len(s) && s[i+1] == '*' {
			if i+2 < len(s) && (s[i+2] == '!' || s[i+2] == '+') {
				return fmt.Errorf("실행 주석 금지")
			}
			j := strings.Index(s[i+2:], "*/")
			if j < 0 {
				return fmt.Errorf("닫히지 않은 주석")
			}
			i += j + 4
			continue
		}
		if ended {
			return fmt.Errorf("단일 SQL만 허용")
		}
		if c == ';' {
			ended = true
			i++
			continue
		}
		meaningful = true
		if c == '\'' || c == '"' || c == '`' {
			q := c
			i++
			closed := false
			for i < len(s) {
				if s[i] == '\\' { // SQL mode에 따라 문장 경계가 달라지는 입력은 거부한다.
					return fmt.Errorf("백슬래시 대신 따옴표를 두 번 사용하세요")
				}
				if s[i] == q {
					i++
					if i < len(s) && s[i] == q {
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
		i++
	}
	if !meaningful {
		return fmt.Errorf("빈 SQL")
	}
	switch firstKeyword(s) {
	case "BEGIN", "START", "COMMIT", "ROLLBACK", "SAVEPOINT", "RELEASE", "XA", "USE", "SET", "LOCK", "UNLOCK", "CALL", "DELIMITER":
		return fmt.Errorf("연결 유지가 필요한 트랜잭션·세션 문장은 지원하지 않습니다")
	}
	return nil
}

var identifierPattern = regexp.MustCompile(`^[a-z][a-z0-9_]{0,63}$`)
var serviceUserPattern = regexp.MustCompile(`^[a-z][a-z0-9_]{0,31}$`)
