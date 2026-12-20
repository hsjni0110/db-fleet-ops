package replication

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"strings"
)

// 행 수·AUTO_INCREMENT 현재값은 제외하고 실제 서비스 스키마 정의만 고정한다.
const schemaDefinitionQuery = `
SELECT JSON_ARRAY(schema_name, default_character_set_name, default_collation_name)
FROM information_schema.schemata WHERE schema_name NOT IN ('mysql','sys','information_schema','performance_schema') ORDER BY schema_name;
SELECT JSON_ARRAY(table_schema,table_name,table_type,engine,table_collation,create_options)
FROM information_schema.tables WHERE table_schema NOT IN ('mysql','sys','information_schema','performance_schema') ORDER BY table_schema,table_name;
SELECT JSON_ARRAY(table_schema,table_name,ordinal_position,column_name,column_type,is_nullable,column_default,extra,generation_expression,character_set_name,collation_name)
FROM information_schema.columns WHERE table_schema NOT IN ('mysql','sys','information_schema','performance_schema') ORDER BY table_schema,table_name,ordinal_position;
SELECT JSON_ARRAY(table_schema,table_name,index_name,seq_in_index,non_unique,column_name,collation,sub_part,index_type,is_visible,expression)
FROM information_schema.statistics WHERE table_schema NOT IN ('mysql','sys','information_schema','performance_schema') ORDER BY table_schema,table_name,index_name,seq_in_index;
SELECT JSON_ARRAY(constraint_schema,table_name,constraint_name,constraint_type,enforced)
FROM information_schema.table_constraints WHERE constraint_schema NOT IN ('mysql','sys','information_schema','performance_schema') ORDER BY constraint_schema,table_name,constraint_name;
SELECT JSON_ARRAY(constraint_schema,table_name,constraint_name,ordinal_position,column_name,referenced_table_schema,referenced_table_name,referenced_column_name)
FROM information_schema.key_column_usage WHERE constraint_schema NOT IN ('mysql','sys','information_schema','performance_schema') ORDER BY constraint_schema,table_name,constraint_name,ordinal_position;
SELECT JSON_ARRAY(constraint_schema,constraint_name,table_name,referenced_table_name,match_option,update_rule,delete_rule)
FROM information_schema.referential_constraints WHERE constraint_schema NOT IN ('mysql','sys','information_schema','performance_schema') ORDER BY constraint_schema,table_name,constraint_name;
SELECT JSON_ARRAY(constraint_schema,constraint_name,check_clause)
FROM information_schema.check_constraints WHERE constraint_schema NOT IN ('mysql','sys','information_schema','performance_schema') ORDER BY constraint_schema,constraint_name;
`

func schemaFingerprint(ctx context.Context, container string) (string, error) {
	command := rootCommand(ctx, container, "mysql", "--batch", "--raw", "--skip-column-names", "--skip-reconnect")
	command.Stdin = strings.NewReader(schemaDefinitionQuery)
	digest := sha256.New()
	command.Stdout = digest
	if err := command.Run(); err != nil {
		return "", fmt.Errorf("전체 서비스 스키마 정의 조회 실패")
	}
	return hex.EncodeToString(digest.Sum(nil)), nil
}
