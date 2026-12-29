package mysql

import (
	"regexp"
	"strings"
)

var serviceGrantSchemaPattern = regexp.MustCompile(`^[a-z][a-z0-9_]{0,63}$`)
var serviceGrantUserPattern = regexp.MustCompile(`^[a-z][a-z0-9_]{0,31}$`)

// ServiceGrantsCompatible은 기본 DML과 동일 스키마 테이블의 TRIGGER만 재현 가능한 권한으로 인정한다.
func ServiceGrantsCompatible(grants []string, schema, user string) bool {
	if !serviceGrantSchemaPattern.MatchString(schema) || !serviceGrantUserPattern.MatchString(user) {
		return false
	}
	account := "`" + user + "`@`%`"
	usage := "GRANT USAGE ON *.* TO " + account
	base := "GRANT SELECT, INSERT, UPDATE, DELETE ON `" + strings.ReplaceAll(schema, "_", `\_`) + "`.* TO " + account
	foundUsage, foundBase := false, false
	seen := map[string]bool{}
	for _, g := range grants {
		if seen[g] {
			return false
		}
		seen[g] = true
		switch g {
		case usage:
			foundUsage = true
		case base:
			foundBase = true
		default:
			prefix := "GRANT TRIGGER ON `" + schema + "`."
			suffix := " TO " + account
			if !strings.HasPrefix(g, prefix) || !strings.HasSuffix(g, suffix) {
				return false
			}
			table := strings.TrimSuffix(strings.TrimPrefix(g, prefix), suffix)
			if len(table) < 3 || table[0] != '`' || table[len(table)-1] != '`' || strings.ContainsAny(table[1:len(table)-1], "`\\\x00") {
				return false
			}
		}
	}
	return foundUsage && foundBase
}
