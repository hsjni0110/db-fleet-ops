package sqleditor

import "strings"

// 계정·역할·권한 DDL만 호스트 로컬로 실행한다. 업무 CREATE/ALTER/DROP은 이 분류에 포함하지 않는다.
func localAccountStatement(sql string) bool {
	words := leadingWords(sql, 2)
	if len(words) == 0 {
		return false
	}
	if words[0] == "GRANT" || words[0] == "REVOKE" {
		return true
	}
	if len(words) < 2 {
		return false
	}
	switch words[0] {
	case "CREATE", "DROP":
		return words[1] == "USER" || words[1] == "ROLE"
	case "ALTER", "RENAME":
		return words[1] == "USER"
	}
	return false
}

// 첫 키워드 사이의 일반 주석을 건너뛰며 문자열·식별자 안의 단어는 SQL 분류로 사용하지 않는다.
func leadingWords(sql string, count int) []string {
	words := []string{}
	for len(words) < count {
		sql = strings.TrimSpace(sql)
		if sql == "" {
			break
		}
		if strings.HasPrefix(sql, "/*") {
			end := strings.Index(sql[2:], "*/")
			if end < 0 {
				break
			}
			sql = sql[end+4:]
			continue
		}
		if sql[0] == '#' || (len(sql) > 2 && sql[:2] == "--" && sql[2] <= 32) {
			end := strings.IndexByte(sql, '\n')
			if end < 0 {
				break
			}
			sql = sql[end+1:]
			continue
		}
		i := 0
		for i < len(sql) && ((sql[i] >= 'a' && sql[i] <= 'z') || (sql[i] >= 'A' && sql[i] <= 'Z') || sql[i] == '_') {
			i++
		}
		if i == 0 {
			break
		}
		words = append(words, strings.ToUpper(sql[:i]))
		sql = sql[i:]
	}
	return words
}
