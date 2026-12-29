package replication

import (
	"context"
	"strings"
	"testing"
)

func TestTransitionRejectsUnmanagedServicePrivileges(t *testing.T) {
	_, source, _ := sourceFixture(t)
	request := transitionRequest{Source: source, DatabaseName: "orders", ServiceUsername: "orders_app"}
	if err := validateServiceAccounts(context.Background(), request); err != nil {
		t.Fatalf("관리 프로필의 기본 서비스 권한 거부: %v", err)
	}
	if err := rootSQL(context.Background(), source.RuntimeID, strings.NewReader("GRANT CREATE ON orders.* TO 'orders_app'@'%';")); err != nil {
		t.Fatal(err)
	}
	if err := validateServiceAccounts(context.Background(), request); err == nil {
		t.Fatal("승격 후 재현할 수 없는 서비스 계정 권한 변경을 허용")
	}
}

func TestConfiguredReadAccountSurvivesSecondTransition(t *testing.T) {
	_, source, _ := sourceFixture(t)
	if err := rootSQL(context.Background(), source.RuntimeID, strings.NewReader("CREATE USER 'orders_reader'@'%' IDENTIFIED BY 'reader-test-password'; GRANT SELECT ON orders.* TO 'orders_reader'@'%';")); err != nil {
		t.Fatal(err)
	}
	request := transitionRequest{Source: source, DatabaseName: "orders", ServiceUsername: "orders_app", ReadUsername: "orders_reader"}
	if err := validateServiceAccounts(context.Background(), request); err != nil {
		t.Fatalf("등록된 읽기 계정 때문에 재전환을 차단함: %v", err)
	}
	if err := rootSQL(context.Background(), source.RuntimeID, strings.NewReader("GRANT INSERT ON orders.* TO 'orders_reader'@'%';")); err != nil {
		t.Fatal(err)
	}
	if err := validateServiceAccounts(context.Background(), request); err == nil {
		t.Fatal("읽기 계정의 미관리 쓰기 권한을 허용")
	}
}

func TestPromotedPrimaryCanCreateTheNextSeed(t *testing.T) {
	_, target, password := sourceFixture(t)
	// 읽기 사본의 내부 계정은 Primary보다 권한이 작다.
	if err := rootSQL(context.Background(), target.RuntimeID, strings.NewReader("REVOKE ALL PRIVILEGES, GRANT OPTION FROM 'fleetops_admin'@'%'; GRANT SELECT, PROCESS, REPLICATION CLIENT ON *.* TO 'fleetops_admin'@'%';")); err != nil {
		t.Fatal(err)
	}
	request := transitionRequest{Target: target, DatabaseName: "orders", ServiceUsername: "orders_app", ServicePassword: "replica-service-test"}
	if err := prepareServiceAccount(context.Background(), request); err != nil {
		t.Fatal(err)
	}
	admin, err := openDatabase("fleetops-db-"+target.InstanceID, "fleetops_admin", password)
	if err != nil {
		t.Fatal(err)
	}
	defer admin.Close()
	if err := WithWritePause(context.Background(), admin, func(context.Context) error { return nil }); err != nil {
		t.Fatalf("승격 뒤 다음 seed를 만들 관리 권한이 없음: %v", err)
	}
}

func TestPromotionRemovesStoppedUpstreamWithoutResettingGTID(t *testing.T) {
	db, target, _ := sourceFixture(t)
	var before string
	if err := db.QueryRow("SELECT @@GLOBAL.gtid_executed").Scan(&before); err != nil {
		t.Fatal(err)
	}
	if err := rootSQL(context.Background(), target.RuntimeID, strings.NewReader("CHANGE REPLICATION SOURCE TO SOURCE_HOST='127.0.0.1',SOURCE_PORT=1,SOURCE_USER='replication-test',SOURCE_AUTO_POSITION=1;")); err != nil {
		t.Fatal(err)
	}
	if err := detachReplication(context.Background(), target.RuntimeID); err != nil {
		t.Fatal(err)
	}
	rows, err := db.Query("SHOW REPLICA STATUS")
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	if rows.Next() {
		t.Fatal("승격 후 이전 원본 복제 채널이 남아 새 seed 출처로 사용 불가")
	}
	if err := rows.Err(); err != nil {
		t.Fatal(err)
	}
	var after string
	if err := db.QueryRow("SELECT @@GLOBAL.gtid_executed").Scan(&after); err != nil {
		t.Fatal(err)
	}
	if before == "" || before != after {
		t.Fatal("승격 준비 중 기존 GTID가 초기화됨")
	}
}

func TestPromotedServiceGrantDoesNotExpandSchemaUnderscore(t *testing.T) {
	_, target, _ := sourceFixture(t)
	if err := rootSQL(context.Background(), target.RuntimeID, strings.NewReader("CREATE DATABASE orders_data; CREATE DATABASE ordersXdata; CREATE TABLE ordersXdata.private_rows(id INT PRIMARY KEY);")); err != nil {
		t.Fatal(err)
	}
	request := transitionRequest{Target: target, DatabaseName: "orders_data", ServiceUsername: "orders_data_app", ServicePassword: "schema-scope-test-password"}
	if err := prepareServiceAccount(context.Background(), request); err != nil {
		t.Fatal(err)
	}
	service, err := openDatabase("fleetops-db-"+target.InstanceID, request.ServiceUsername, request.ServicePassword)
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close()
	if _, err = service.Exec("SELECT * FROM ordersXdata.private_rows"); err == nil {
		t.Fatal("승격 시 스키마 밑줄이 와일드카드로 해석되어 다른 스키마 읽기 허용")
	}
}

func TestSavedTriggerGrantRestorationPolicy(t *testing.T) {
	r := transitionRequest{DatabaseName: "orders", ServiceUsername: "orders_app", ServiceGrants: []string{"GRANT USAGE ON *.* TO `orders_app`@`%`", "GRANT SELECT, INSERT, UPDATE, DELETE ON `orders`.* TO `orders_app`@`%`", "GRANT TRIGGER ON `orders`.`pause_probe` TO `orders_app`@`%`"}}
	sql, err := serviceGrantSQL(r)
	if err != nil || !strings.Contains(sql, "GRANT TRIGGER ON `orders`.`pause_probe`") {
		t.Fatalf("저장된 TRIGGER 복원 실패: %v", err)
	}
	r.ServiceGrants = append(r.ServiceGrants, "GRANT CREATE ON `orders`.* TO `orders_app`@`%`")
	if _, err = serviceGrantSQL(r); err == nil {
		t.Fatal("과도한 저장 권한 허용")
	}
}

func TestSavedTriggerGrantRestoresWithoutSource(t *testing.T) {
	_, target, _ := sourceFixture(t)
	r := transitionRequest{Target: target, DatabaseName: "orders", ServiceUsername: "orders_app", ServicePassword: "replica-service-test", ServiceGrants: []string{"GRANT USAGE ON *.* TO `orders_app`@`%`", "GRANT SELECT, INSERT, UPDATE, DELETE ON `orders`.* TO `orders_app`@`%`", "GRANT TRIGGER ON `orders`.`pause_probe` TO `orders_app`@`%`"}}
	if err := prepareServiceAccount(context.Background(), r); err != nil {
		t.Fatal(err)
	}
	actual, err := accountRows(context.Background(), target.RuntimeID, "SHOW GRANTS FOR 'orders_app'@'%'")
	if err != nil || !sameGrants(actual, r.ServiceGrants) {
		t.Fatalf("원본 없이 TRIGGER 복원 실패: %v %v", actual, err)
	}
	r.Source = target
	if err := validateServiceAccounts(context.Background(), r); err != nil {
		t.Fatal(err)
	}
}

func TestStoppedSourceCandidateMayLackSavedTriggerOnly(t *testing.T) {
	base := []string{"GRANT USAGE ON *.* TO `orders_app`@`%`", "GRANT SELECT, INSERT, UPDATE, DELETE ON `orders`.* TO `orders_app`@`%`"}
	expected := append(append([]string{}, base...), "GRANT TRIGGER ON `orders`.`pause_probe` TO `orders_app`@`%`")
	if !restorableServiceGrants(base, expected, "orders", "orders_app") {
		t.Fatal("복원 가능한 후보 기본 권한 거부")
	}
	if restorableServiceGrants(expected, base, "orders", "orders_app") {
		t.Fatal("등록되지 않은 후보 TRIGGER 허용")
	}
}
