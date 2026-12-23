package port

import "context"

// InstanceRuntime은 소유 자원의 실행만 담당한다. 복원 SQL과 업무 검증은 호출자가 수행한다.
// 모든 메서드는 전달한 컨텍스트의 취소·기한을 사용하며 외부 소유 자원을 변경하지 않는다.
type InstanceRuntime interface {
	// Ensure는 지정한 컨테이너와 볼륨을 생성한다. 기존 동일 이름의 자원은 재사용하지 않고 오류로 반환한다.
	// 실패해도 일부 자원이 남을 수 있으므로 반환된 식별자·상태를 확인한 후 재시도 여부를 결정해야 한다.
	Ensure(context.Context, InstanceSpec) (RuntimeInstance, error)

	// Inspect는 소유권과 볼륨 연결을 대조한 실제 실행 상태를 반환한다. 자원을 변경하지 않는다.
	Inspect(context.Context, InstanceRef) (RuntimeInstance, error)

	// Stop은 소유 컨테이너를 중지한다. 컨테이너와 데이터 볼륨은 보존한다.
	Stop(context.Context, InstanceRef) error

	// Remove는 실행 중이지 않은 소유 컨테이너만 제거한다. 데이터 볼륨은 삭제하지 않는다.
	// 소유권이 다르거나 상태를 확인할 수 없으면 오류로 반환한다.
	Remove(context.Context, InstanceRef) error
}

// InstanceSpec은 생성할 자원의 식별자와 실행 제한이다. CPU는 Docker가 받는 코어 수 문자열,
// MemoryBytes는 바이트 단위이며 RootPassword는 로그나 결과에 포함하면 안 되는 비밀이다.
type InstanceSpec struct {
	ProfileID    string
	RootPassword string
	CommandID    string
	HostID       string
	InstanceID   string
	VolumeID     string
	ImageDigest  string
	DatabaseName string
	CPU          string
	MemoryBytes  int64
	NetworkMode  string
	InternalOnly bool
	ServerID     uint32
}

// InstanceRef는 명령 대상을 소유권 기록과 대조하기 위한 식별자 묶음이다.
type InstanceRef struct {
	HostID     string
	InstanceID string
	RuntimeID  string
	VolumeID   string
	CommandID  string
}

// RuntimeInstance는 실행 기반의 결과다. Created나 running만으로 SQL·업무 검증 성공을 뜻하지 않는다.
type RuntimeInstance struct {
	PublishedPort int
	RuntimeID     string
	VolumeID      string
	State         string
	Created       bool
}

// VolumeRemover는 컨테이너 제거와 별도로 승인된 검증용 임시 볼륨 정리 경계다.
type VolumeRemover interface {
	// RemoveVolume은 호스트·생성 명령·볼륨 소유권을 대조하고 참조 컨테이너가 없을 때만 삭제한다.
	// 소유 근거나 참조 해제를 확인할 수 없으면 데이터를 보존하고 오류로 반환한다.
	RemoveVolume(context.Context, InstanceRef) error
}
