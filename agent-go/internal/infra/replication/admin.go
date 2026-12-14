package replication

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"fmt"
	"strings"
)

func StartReplication(ctx context.Context, r CreateReplica, seed SeedResult) error {
	if !seed.Verified || seed.RuntimeID == "" || seed.Manifest.SourceUUID != r.SourceUUID || seed.ServerUUID == r.SourceUUID {
		return fmt.Errorf("검증되지 않은 seed의 복제를 시작할 수 없습니다")
	}
	username := "repl_" + strings.ReplaceAll(r.InstanceID, "-", "")[:24]
	secret := make([]byte, 24)
	if _, err := rand.Read(secret); err != nil {
		return err
	}
	password := base64.RawURLEncoding.EncodeToString(secret)
	// 복제 전용 계정은 32자 암호와 REPLICATION SLAVE 권한만 사용한다.
	// 원본 로컬 관리 계정이므로 업무 GTID에 추가하거나 Replica로 전파하지 않는다.
	account := "SET SESSION sql_log_bin=0; SET SESSION sql_mode='NO_BACKSLASH_ESCAPES'; CREATE USER " + sqlLiteral(username) + "@'%' IDENTIFIED BY " + sqlLiteral(password) + "; GRANT REPLICATION SLAVE ON *.* TO " + sqlLiteral(username) + "@'%';"
	if err := rootSQL(ctx, r.Source.RuntimeID, strings.NewReader(account)); err != nil {
		return err
	}
	query := "SET SESSION sql_mode='NO_BACKSLASH_ESCAPES'; CHANGE REPLICATION SOURCE TO SOURCE_HOST=" + sqlLiteral("fleetops-db-"+r.Source.InstanceID) + ",SOURCE_PORT=3306,SOURCE_USER=" + sqlLiteral(username) + ",SOURCE_PASSWORD=" + sqlLiteral(password) + ",SOURCE_AUTO_POSITION=1,GET_SOURCE_PUBLIC_KEY=1; START REPLICA;"
	return rootSQL(ctx, seed.RuntimeID, strings.NewReader(query))
}
