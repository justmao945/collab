package api

import (
	"encoding/json"
	"testing"
)

func TestLogsEndpointNewestFirst(t *testing.T) {
	env := newTestEnv(t)
	token := env.pairDevice("logs-phone")
	env.st.AddLog("info", "test", "ordered-oldest")
	env.st.AddLog("info", "test", "ordered-middle")
	env.st.AddLog("info", "test", "ordered-newest")

	status, raw := env.authedReq(token, "GET", "/v1/logs?limit=2", nil)
	if status != 200 {
		t.Fatalf("GET /v1/logs = %d %s", status, raw)
	}
	var resp struct {
		Logs []struct {
			ID      int64  `json:"id"`
			Message string `json:"message"`
		} `json:"logs"`
	}
	if err := json.Unmarshal(raw, &resp); err != nil {
		t.Fatal(err)
	}
	if len(resp.Logs) != 2 || resp.Logs[0].Message != "ordered-newest" || resp.Logs[1].Message != "ordered-middle" ||
		resp.Logs[0].ID <= resp.Logs[1].ID {
		t.Fatalf("GET /v1/logs?limit=2 = %+v", resp.Logs)
	}

	status, raw = env.authedReq(token, "GET", "/v1/logs?limit=100", nil)
	if status != 200 {
		t.Fatalf("GET /v1/logs full = %d %s", status, raw)
	}
	if err := json.Unmarshal(raw, &resp); err != nil {
		t.Fatal(err)
	}
	idxNewest, idxMiddle, idxOldest := -1, -1, -1
	for i, entry := range resp.Logs {
		switch entry.Message {
		case "ordered-newest":
			idxNewest = i
		case "ordered-middle":
			idxMiddle = i
		case "ordered-oldest":
			idxOldest = i
		}
	}
	if idxNewest < 0 || idxMiddle < 0 || idxOldest < 0 || !(idxNewest < idxMiddle && idxMiddle < idxOldest) {
		t.Fatalf("logs are not newest-first: %+v", resp.Logs)
	}
}
