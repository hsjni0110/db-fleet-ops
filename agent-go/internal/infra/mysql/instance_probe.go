package mysql

import (
	"context"
	"database/sql"
	"db-fleetops-agent/internal/port"
	"fmt"
	driver "github.com/go-sql-driver/mysql"
	"time"
)

type InstanceProbe struct{}

func (InstanceProbe) Probe(ctx context.Context, t port.ObservationTarget) (string, error) {
	cfg := driver.NewConfig()
	cfg.User = t.Username
	cfg.Passwd = t.Password
	cfg.Net = "tcp"
	cfg.Addr = fmt.Sprintf("%s:%d", t.Host, t.Port)
	cfg.DBName = t.DatabaseName
	cfg.Timeout = 2 * time.Second
	cfg.ReadTimeout = 2 * time.Second
	cfg.WriteTimeout = 2 * time.Second
	db, err := sql.Open("mysql", cfg.FormatDSN())
	if err != nil {
		return "", err
	}
	defer db.Close()
	db.SetMaxOpenConns(1)
	db.SetMaxIdleConns(0)
	var uuid string
	err = db.QueryRowContext(ctx, "SELECT @@server_uuid").Scan(&uuid)
	return uuid, err
}
