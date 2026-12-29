package sqleditor

import "time"

type Command struct {
	ID              string    `json:"id"`
	HostID          string    `json:"hostId"`
	InstanceID      string    `json:"instanceId"`
	RuntimeID       string    `json:"runtimeId"`
	ServerUUID      string    `json:"serverUuid"`
	DatabaseName    string    `json:"databaseName"`
	ServiceUsername string    `json:"serviceUsername"`
	SQL             string    `json:"sql"`
	Deadline        time.Time `json:"deadline"`
	LastSequence    int64     `json:"lastSequence"`
}
type Column struct {
	Name string `json:"name"`
	Type string `json:"type"`
}
type Result struct {
	ExecutionStarted bool        `json:"executionStarted"`
	Columns          []Column    `json:"columns"`
	Rows             [][]*string `json:"rows"`
	AffectedRows     *string     `json:"affectedRows"`
	LastInsertID     *string     `json:"lastInsertId"`
	ElapsedMillis    int64       `json:"elapsedMillis"`
	Truncated        bool        `json:"truncated"`
	ErrorCode        string      `json:"errorCode"`
	ErrorMessage     string      `json:"errorMessage"`
	ServiceGrants    []string    `json:"serviceGrants"`
	HACompatible     bool        `json:"haCompatible"`
}
type Report struct {
	Sequence       int64  `json:"sequence"`
	State          string `json:"state"`
	RuntimeStopped bool   `json:"runtimeStopped"`
	Result         Result `json:"result"`
}

func failure(code string) Report {
	return Report{State: "FAILED", RuntimeStopped: true, Result: Result{ErrorCode: code, ErrorMessage: code, Columns: []Column{}, Rows: [][]*string{}, ServiceGrants: []string{}}}
}
