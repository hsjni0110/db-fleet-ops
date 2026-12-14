package port

import "context"

// InstanceRuntime은 소유 자원의 실행만 담당하며 복원 SQL과 업무 판단은 포함하지 않는다.
type InstanceRuntime interface {
	Ensure(context.Context, InstanceSpec) (RuntimeInstance, error)
	Inspect(context.Context, InstanceRef) (RuntimeInstance, error)
	Stop(context.Context, InstanceRef) error
	Remove(context.Context, InstanceRef) error
}
type InstanceSpec struct {
	ProfileID, RootPassword                                            string
	CommandID, HostID, InstanceID, VolumeID, ImageDigest, DatabaseName string
	CPU                                                                string
	MemoryBytes                                                        int64
	NetworkMode                                                        string
	InternalOnly                                                       bool
	ServerID                                                           uint32
}
type InstanceRef struct{ HostID, InstanceID, RuntimeID, VolumeID, CommandID string }
type RuntimeInstance struct {
	PublishedPort              int
	RuntimeID, VolumeID, State string
	Created                    bool
}

// 검증용 임시 인스턴스의 볼륨 정리는 컨테이너 제거와 별도 명령이다.
type VolumeRemover interface {
	RemoveVolume(context.Context, InstanceRef) error
}
