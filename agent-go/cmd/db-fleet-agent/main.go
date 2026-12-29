package main

import (
	"context"
	agentmysql "db-fleetops-agent/internal/infra/mysql"
	"db-fleetops-agent/internal/infra/recovery"
	"db-fleetops-agent/internal/infra/replication"
	"db-fleetops-agent/internal/infra/routing"
	runtimeadapter "db-fleetops-agent/internal/infra/runtime"
	"db-fleetops-agent/internal/infra/sqleditor"
	"db-fleetops-agent/internal/infra/workload"
	"log"
	"os"
	"os/signal"
	"syscall"
	"time"

	"db-fleetops-agent/internal/application"
	"db-fleetops-agent/internal/config"
	agenthttp "db-fleetops-agent/internal/infra/http"
	agentlinux "db-fleetops-agent/internal/infra/linux"
	agentstate "db-fleetops-agent/internal/infra/state"
	"db-fleetops-agent/internal/infra/telemetry"
	"db-fleetops-agent/internal/port"
	"db-fleetops-agent/internal/task"
)

func main() {
	ctx, stop :=
		signal.NotifyContext(
			context.Background(),
			os.Interrupt,
			syscall.SIGTERM,
		)

	defer stop()

	if len(os.Args) > 1 && os.Args[1] == "workload-config" {
		if len(os.Args) != 3 || workload.WriteConfig(os.Args[2], os.Stdin) != nil {
			os.Exit(2)
		}
		return
	}
	if len(os.Args) > 1 && os.Args[1] == "workload-runner" {
		if len(os.Args) != 3 {
			os.Exit(2)
		}
		if workload.RunFile(ctx, os.Args[2]) != nil {
			os.Exit(1)
		}
		// tmpfs 최종 결과를 Agent가 회수할 제한 시간을 둔다.
		select {
		case <-ctx.Done():
		case <-time.After(30 * time.Second):
		}
		return
	}
	cfg := config.Load()

	controlPlaneClient :=
		agenthttp.NewControlPlaneClient(
			cfg.ControlPlaneURL,
		)

	stateStore :=
		agentstate.NewFileAgentStateStore(
			cfg.AgentStateFile,
		)

	linuxInfoCollector :=
		agentlinux.NewLinuxInfoCollector(
			cfg.AgentName,
			cfg.AgentVersion,
		)

	linuxStatusCollector :=
		agentlinux.NewLinuxStatusCollector()

	bootstrapHandler := &agentmysql.Bootstrap{}
	replicaHandler := &replication.Handler{}
	transitionHandler := &replication.TransitionHandler{}
	recoveryHandler := task.NewMySQLRecoveryHandler(cfg.BackupDirectory)
	verifyHandler := task.NewMySQLRestoreVerifyHandler()
	retirementHandler := &task.ArtifactRetirementHandler{}
	dispatcher :=
		task.NewDispatcher(
			[]task.Handler{
				task.NewLinuxStatusHandler(
					linuxStatusCollector,
				),
				task.NewMySQLBackupHandler(
					cfg.BackupDirectory,
					cfg.BackupCaptureBinlogPosition,
				),
				verifyHandler,
				retirementHandler,
				recoveryHandler,
				bootstrapHandler,
				replicaHandler,
				transitionHandler,
			},
		)

	managedExecutor := &application.ManagedOperationExecutor{Directory: cfg.AgentStateFile + ".commands", Next: dispatcher}
	service :=
		application.NewAgentService(
			controlPlaneClient,
			controlPlaneClient,
			controlPlaneClient,
			linuxInfoCollector,
			managedExecutor,
			stateStore,
			controlPlaneClient,
		)

	if err := service.RegisterIfNeeded(ctx); err != nil {
		log.Fatalf(
			"failed to prepare agent identity: %v",
			err,
		)
	}

	hostID, dockerAvailable, err := prepareHost(ctx, runtimeadapter.DaemonIdentity, controlPlaneClient.BindHost)
	if err != nil {
		log.Fatalf("호스트 식별 등록 실패: %v", err)
	}
	runtime := &runtimeadapter.Docker{ManagedNetwork: os.Getenv("MANAGED_DOCKER_NETWORK")}
	if dockerAvailable {
		runtime.HostID = hostID
	} else {
		log.Print("Docker 식별 미확인 · PITR 생성 차단, 관측·일반 작업 계속")
	}
	bootstrapHandler.Runtime = runtime
	bootstrapHandler.HostID = hostID
	bootstrapHandler.Network = os.Getenv("MANAGED_DOCKER_NETWORK")
	replicaHandler.Builder = replication.SeedBuilder{Runtime: runtime, HostID: hostID, Network: os.Getenv("MANAGED_DOCKER_NETWORK"), Directory: cfg.BackupDirectory}
	if replicaHandler.Builder.Network == "" {
		replicaHandler.Builder.Network = "fleetops-managed"
	}
	router := &routing.HAProxy{HostID: hostID, Network: replicaHandler.Builder.Network, ControlPlaneURL: cfg.ControlPlaneURL, StateDirectory: cfg.AgentStateFile + ".routes"}
	replicaHandler.Router = router
	transitionHandler.Runtime = runtime
	transitionHandler.Router = router
	transitionHandler.HostID = hostID
	transitionHandler.Directory = cfg.BackupDirectory
	transitionHandler.Authorize = controlPlaneClient.AuthorizeTransition
	managedExecutor.Runtime = runtime
	managedExecutor.HostID = hostID
	recoveryHandler.ConfigureRuntime(cfg.BackupDirectory, runtime, hostID)
	verifyHandler.ConfigureIsolation(cfg.BackupDirectory, runtime, hostID)
	retirementHandler.Runner = recovery.Runner{BackupDirectory: cfg.BackupDirectory, HostID: hostID}
	managedExecutor.Reconcile = func(ctx context.Context, t port.Task) (string, bool) {
		if t.TaskType == "MYSQL_TRANSITION" {
			return transitionHandler.Reconcile(ctx, t)
		}
		return retirementHandler.Reconcile(ctx, t)
	}
	log.Printf("managed_host_ready hostId=%s", hostID)
	telemetryCollector := telemetry.New(hostID)
	telemetryMonitor := &application.TelemetryMonitor{Targets: controlPlaneClient.TelemetryTargets, Probe: telemetryCollector.Probe, Report: controlPlaneClient.ReportTelemetry}
	go telemetryMonitor.Run(ctx)
	service.Monitor = &application.InstanceMonitor{Source: controlPlaneClient, Probe: agentmysql.InstanceProbe{}, Interval: 5 * time.Second, Timeout: 3 * time.Second}
	service.HAMonitor = &application.HAMonitor{
		Targets: controlPlaneClient.HATargets,
		Report:  controlPlaneClient.ReportHA,
		Probe: func(ctx context.Context, target port.HAObservationTarget) port.HAObservation {
			return replication.ManagementProbe(ctx, runtime, target)
		},
	}
	service.ReplicationMonitor = &application.ReplicationMonitor{
		Targets:       controlPlaneClient.ReplicationTargets,
		Report:        controlPlaneClient.ReportReplication,
		Apply:         router.Apply,
		RoutingReport: controlPlaneClient.ReportRouting,
		Probe: func(ctx context.Context, target port.ReplicationTarget) port.ReplicationObservation {
			return replication.Probe(ctx, target.SourceInstanceID, target.InstanceID, target.Username, target.Password)
		},
	}
	service.ProtectionLoop = func(ctx context.Context) {
		collector := recovery.Runner{BackupDirectory: cfg.BackupDirectory, Runtime: runtime, HostID: hostID}
		collector.CollectLoop(ctx, controlPlaneClient.ProtectionTargets, controlPlaneClient.ReportProtection)
	}
	if dockerAvailable {
		sqlMonitor := &sqleditor.Monitor{Client: controlPlaneClient, Runtime: &sqleditor.Docker{HostID: hostID}, Directory: cfg.AgentStateFile + ".sql-editor"}
		go sqlMonitor.Run(ctx)
		workloadDirectory := cfg.AgentStateFile + ".workloads"
		workloadRuntime := &workload.Docker{HostID: hostID, Image: os.Getenv("WORKLOAD_RUNNER_IMAGE"), Network: replicaHandler.Builder.Network, Directory: workloadDirectory}
		workloadMonitor := &workload.Monitor{Client: controlPlaneClient, Runtime: workloadRuntime, Directory: workloadDirectory}
		go workloadMonitor.Run(ctx)
	}
	log.Print("agent_runtime_started")

	if err := service.Run(
		ctx,
		cfg.HeartbeatInterval(),
		cfg.PollInterval(),
		cfg.LeaseRenewalInterval(),
		cfg.TaskLeaseDuration(),
	); err != nil {
		log.Fatalf(
			"agent runtime failed: %v",
			err,
		)
	}

	log.Print("agent_runtime_exited")
}

// Docker 조회 실패가 일반 작업의 등록 컨텍스트를 소진하지 않도록 분리한다.
func prepareHost(ctx context.Context, probe func(context.Context) (string, error), bind func(context.Context, string) (string, error)) (string, bool, error) {
	probeCtx, stop := context.WithTimeout(ctx, 3*time.Second)
	daemon, probeErr := probe(probeCtx)
	stop()
	if probeErr != nil {
		daemon = ""
	}
	bindCtx, finish := context.WithTimeout(ctx, 5*time.Second)
	defer finish()
	host, err := bind(bindCtx, daemon)
	return host, probeErr == nil && daemon != "", err
}
