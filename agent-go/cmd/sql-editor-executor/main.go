package main

import (
	"context"
	"db-fleetops-agent/internal/infra/sqleditor"
	"encoding/json"
	"fmt"
	"io"
	"os"
)

func main() {
	c, err := decodeCommand(os.Stdin)
	if err != nil {
		os.Exit(1)
	}
	r := sqleditor.Execute(context.Background(), c)
	if json.NewEncoder(os.Stdout).Encode(r) != nil {
		os.Exit(1)
	}
}

// JSON은 SQL의 각 바이트가 최대 6바이트로 확장될 수 있어 원문 제한과 별도 상한을 둔다.
func decodeCommand(input io.Reader) (sqleditor.Command, error) {
	const maximumEnvelope = 512 << 10
	var c sqleditor.Command
	data, err := io.ReadAll(io.LimitReader(input, maximumEnvelope+1))
	if err != nil {
		return c, err
	}
	if len(data) > maximumEnvelope {
		return c, fmt.Errorf("명령 JSON 크기 제한")
	}
	if err = json.Unmarshal(data, &c); err != nil {
		return c, err
	}
	if err = sqleditor.ValidateSQL(c.SQL); err != nil {
		return c, err
	}
	return c, nil
}
