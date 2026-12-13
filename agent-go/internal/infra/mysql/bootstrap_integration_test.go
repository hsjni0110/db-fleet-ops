package mysql

import (
	"context"
	runtimeadapter "db-fleetops-agent/internal/infra/runtime"
	"db-fleetops-agent/internal/port"
	"encoding/json"
	"fmt"
	"os"
	"os/exec"
	"testing"
	"time"
)

func TestRunningButUninitializedIsNotAvailable(t *testing.T) {
	if os.Getenv("FOUNDATION_DOCKER") != "true" {
		t.Skip("플랫폼 Docker 수용 테스트 전용")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer cancel()
	id := fmt.Sprintf("%08x-1234-1234-1234-123456789abc", uint32(time.Now().UnixNano()))
	d := &runtimeadapter.Docker{HostID: "bootstrap-test", ManagedNetwork: os.Getenv("FOUNDATION_NETWORK")}
	r := ProvisionRequest{InstanceID: id, VolumeID: id, HostID: d.HostID, CommandID: "test", ProfileID: "mysql-8.4.13", DatabaseName: "orders_test", Username: "fleetops_admin", Password: "test-internal-password", ServiceUsername: "orders_app", ServicePassword: `test-service-\'quote-password`}
	defer func() {
		exec.Command("docker", "rm", "-f", "fleetops-db-"+id).Run()
		exec.Command("docker", "volume", "rm", "fleetops-volume-"+id).Run()
	}()
	resource, err := d.Ensure(ctx, port.InstanceSpec{ProfileID: r.ProfileID, CommandID: r.CommandID, HostID: r.HostID, InstanceID: id, VolumeID: id, ImageDigest: runtimeadapter.ManagedImage, DatabaseName: r.DatabaseName, CPU: "1", MemoryBytes: 1 << 30, NetworkMode: os.Getenv("FOUNDATION_NETWORK"), RootPassword: r.Password})
	if err != nil {
		t.Fatal(err)
	}
	ref := port.InstanceRef{HostID: r.HostID, InstanceID: id, RuntimeID: resource.RuntimeID, VolumeID: id, CommandID: r.CommandID}
	if actual, e := d.Inspect(ctx, ref); e != nil || actual.State != "running" {
		t.Fatalf("컨테이너 실행 실패: %v %v", actual, e)
	}
	if _, err = VerifyManaged(ctx, "fleetops-db-"+id, 3306, r); err == nil {
		t.Fatal("초기화 없는 컨테이너를 AVAILABLE로 판정")
	}
	bootstrap := &Bootstrap{Runtime: d, HostID: d.HostID, Network: os.Getenv("FOUNDATION_NETWORK")}
	if err = bootstrap.initialize(ctx, resource.RuntimeID, r); err != nil {
		t.Fatal(err)
	}
	if err = rootSQL(ctx, resource.RuntimeID, "SET GLOBAL sync_binlog=0;"); err != nil {
		t.Fatal(err)
	}
	if _, err = VerifyManaged(ctx, "fleetops-db-"+id, 3306, r); err == nil {
		t.Fatal("내구성 설정이 다른 서버를 AVAILABLE로 판정")
	}
	if err = rootSQL(ctx, resource.RuntimeID, "SET GLOBAL sync_binlog=1;"); err != nil {
		t.Fatal(err)
	}
	uuid, err := VerifyManaged(ctx, "fleetops-db-"+id, 3306, r)
	if err != nil || uuid == "" {
		t.Fatalf("검증 실패: %s %v", uuid, err)
	}
	if err = rootSQL(ctx, resource.RuntimeID, "CREATE DATABASE ordersXtest; CREATE TABLE ordersXtest.private_data(id INT); INSERT INTO ordersXtest.private_data VALUES(1);"); err != nil {
		t.Fatal(err)
	}
	service, err := openManaged(ctx, "fleetops-db-"+id, 3306, r.ServiceUsername, r.ServicePassword, r.DatabaseName)
	if err != nil {
		t.Fatal(err)
	}
	defer service.Close()
	if rows, e := service.QueryContext(ctx, "SELECT * FROM ordersXtest.private_data"); e == nil {
		rows.Close()
		t.Fatal("밑줄을 와일드카드로 해석해 다른 스키마 접근 허용")
	}
	t.Log("running-only=DENIED wrong-config=DENIED verified-sql=AVAILABLE")
}

// 컨테이너 생성 응답 직후 취소를 주입해 초기화 미완료 자원 기록을 확인한다.
type cancelAfterCreation struct {
	port.InstanceRuntime
	cancel context.CancelFunc
}

func (r cancelAfterCreation) Ensure(ctx context.Context, s port.InstanceSpec) (port.RuntimeInstance, error) {
	resource, err := r.InstanceRuntime.Ensure(ctx, s)
	if err == nil {
		r.cancel()
	}
	return resource, err
}
func TestFailedBootstrapRetainsOwnedEvidence(t *testing.T) {
	if os.Getenv("FOUNDATION_DOCKER") != "true" {
		t.Skip("플랫폼 Docker 수용 테스트 전용")
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Minute)
	defer cancel()
	id := fmt.Sprintf("%08x-5678-1234-1234-123456789abc", uint32(time.Now().UnixNano()))
	d := &runtimeadapter.Docker{HostID: "bootstrap-failure", ManagedNetwork: os.Getenv("FOUNDATION_NETWORK")}
	defer func() {
		exec.Command("docker", "rm", "-f", "fleetops-db-"+id).Run()
		exec.Command("docker", "volume", "rm", "fleetops-volume-"+id).Run()
	}()
	request := ProvisionRequest{InstanceID: id, VolumeID: id, HostID: d.HostID, CommandID: "failure-test", ProfileID: "mysql-8.4.13", DatabaseName: "orders", Username: "fleetops_admin", Password: "internal-test-password", ServiceUsername: "orders_app", ServicePassword: "service-test-password"}
	raw, _ := json.Marshal(request)
	bootstrap := &Bootstrap{Runtime: cancelAfterCreation{d, cancel}, HostID: d.HostID, Network: d.ManagedNetwork}
	payload, err := bootstrap.Handle(ctx, port.Task{TaskType: "MYSQL_INSTANCE_PROVISION", ParametersJSON: string(raw)})
	if err != nil {
		t.Fatal(err)
	}
	var result struct {
		Verified                               bool
		RuntimeID, InstanceID, VolumeID, Error string
	}
	if err = json.Unmarshal([]byte(payload), &result); err != nil {
		t.Fatal(err)
	}
	if result.Verified || result.RuntimeID == "" || result.InstanceID != id || result.VolumeID != id || result.Error == "" {
		t.Fatalf("실패 자원 기록 누락: %s", payload)
	}
	inspected, err := d.Inspect(context.Background(), port.InstanceRef{HostID: d.HostID, InstanceID: id, VolumeID: id, CommandID: "failure-test", RuntimeID: result.RuntimeID})
	if err != nil || inspected.VolumeID != id {
		t.Fatalf("소유 자원이 보존되지 않음: %v", err)
	}
	t.Log("cancel-after-create=UNVERIFIED owned-runtime=retained owned-volume=retained")
}
