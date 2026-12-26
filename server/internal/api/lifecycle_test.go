package api

import (
	"encoding/json"
	"net/http"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"

	"collab/server/internal/model"
)

type eventsResp struct {
	Epoch    string          `json:"epoch"`
	HeadSeq  int64           `json:"headSeq"`
	Reset    bool            `json:"reset"`
	Snapshot *model.Snapshot `json:"snapshot"`
	Events   []model.Event   `json:"events"`
}

func TestWorkerLifecycleSteerAbortAndEvents(t *testing.T) {
	env := newTestEnv(t)
	token := env.pairDevice("phone")
	profile := env.createProfile(token, map[string]any{
		"name": "Reviewer", "slug": "reviewer", "intendedUse": "reviews", "prompt": "Use careful review.",
		"modelAlias": "m1", "effort": "low",
	})
	profileID := profile["id"].(string)

	create := func(reqID, brief string) (int, model.Worker) {
		status, raw := env.do("POST", "/v1/workers", map[string]any{
			"requestId": reqID, "projectId": "demo", "profileId": profileID, "brief": brief,
		}, withBearer(token))
		var wk model.Worker
		if status == 201 || status == 200 {
			if err := json.Unmarshal(raw, &wk); err != nil {
				t.Fatalf("decode worker %s: %v", raw, err)
			}
		}
		return status, wk
	}
	getWorker := func(id string) model.Worker {
		status, raw := env.do("GET", "/v1/workers/"+id, nil, withBearer(token))
		if status != 200 {
			t.Fatalf("get worker %s = %d %s", id, status, raw)
		}
		return decodeJSON[model.Worker](t, raw)
	}
	waitStatus := func(id string, want ...string) model.Worker {
		var last model.Worker
		waitFor(t, 8*time.Second, "worker "+id+" status", func() bool {
			last = getWorker(id)
			for _, w := range want {
				if last.Status == w {
					return true
				}
			}
			return false
		})
		return last
	}

	// Normal creation is persistent-idempotent and snapshots the profile.
	req1 := map[string]any{
		"requestId": "w-normal", "projectId": "demo", "profileId": profileID,
		"brief": "WRITE:src/new.txt Normal task",
	}
	status1, raw1 := env.do("POST", "/v1/workers", req1, withBearer(token))
	if status1 != 201 {
		t.Fatalf("create normal = %d %s", status1, raw1)
	}
	w1 := decodeJSON[model.Worker](t, raw1)
	if w1.Status != "queued" || w1.ProjectID != "demo" || w1.ProfileID != profileID || w1.ProfileRevision != 1 ||
		w1.ModelAlias != "m1" || w1.ModelName != "Model One" || w1.Effort != "low" ||
		w1.Result != "" || w1.Error != "" || len(w1.ChangedPaths) != 0 || len(w1.TestEvidence) != 0 {
		t.Fatalf("created worker = %+v", w1)
	}
	status2, raw2 := env.do("POST", "/v1/workers", req1, withBearer(token))
	if status2 != status1 || string(raw2) != string(raw1) {
		t.Fatalf("idempotent replay mismatch: %d %s vs %d %s", status1, raw1, status2, raw2)
	}
	conflict := map[string]any{
		"requestId": "w-normal", "projectId": "demo", "profileId": profileID, "brief": "different brief",
	}
	if status, raw := env.do("POST", "/v1/workers", conflict, withBearer(token)); status != 409 || !strings.Contains(string(raw), `"code":"request_id_conflict"`) {
		t.Fatalf("requestId conflict = %d %s", status, raw)
	}
	w1 = waitStatus(w1.ID, "idle")
	if w1.Result != "Result for: WRITE:src/new.txt Normal task" || w1.Error != "" {
		t.Fatalf("normal result = %+v", w1)
	}
	if len(w1.ChangedPaths) != 1 || w1.ChangedPaths[0] != "src/new.txt" {
		t.Fatalf("changedPaths = %+v", w1.ChangedPaths)
	}
	if w1.Turn < 1 || w1.CurrentActivity != "" {
		t.Fatalf("turn/activity = %+v", w1)
	}
	// Steer on a non-running worker is rejected honestly.
	if status, raw := env.do("POST", "/v1/workers/"+w1.ID+"/steer", map[string]any{
		"requestId": "steer-idle", "message": "too late",
	}, withBearer(token)); status != 409 || !strings.Contains(string(raw), `"code":"worker_not_running"`) {
		t.Fatalf("steer idle = %d %s", status, raw)
	}

	// Profile edits affect only newly created workers.
	status, raw := env.do("PUT", "/v1/profiles/"+profileID, map[string]any{
		"name": "Reviewer Edited", "slug": "reviewer", "intendedUse": "reviews", "prompt": "Changed prompt.",
		"modelAlias": "m1", "effort": "high", "revision": 1,
	}, withBearer(token))
	if status != 200 || !strings.Contains(string(raw), `"revision":2`) {
		t.Fatalf("profile edit = %d %s", status, raw)
	}
	if got := getWorker(w1.ID); got.ProfileRevision != 1 || got.Effort != "low" {
		t.Fatalf("old worker snapshot changed: %+v", got)
	}
	_, wAfter := create("w-after-edit", "After edit task")
	wAfter = waitStatus(wAfter.ID, "idle")
	if wAfter.ProfileRevision != 2 || wAfter.Effort != "high" {
		t.Fatalf("new worker snapshot = %+v", wAfter)
	}

	// Native steer: accepted while running, then applied at a safe model boundary.
	_, wSteer := create("w-steer", "WAIT_STEER please")
	wSteer = waitStatus(wSteer.ID, "running")
	epoch, headBeforeSteer, _, err := env.st.Meta()
	if err != nil {
		t.Fatal(err)
	}
	steerBody := map[string]any{"requestId": "steer-1", "message": "use approach B"}
	status, raw = env.do("POST", "/v1/workers/"+wSteer.ID+"/steer", steerBody, withBearer(token))
	if status != 200 {
		t.Fatalf("steer = %d %s", status, raw)
	}
	var steerResp model.Worker
	if err := json.Unmarshal(raw, &steerResp); err != nil || steerResp.ID != wSteer.ID {
		t.Fatalf("steer response = %s, %v", raw, err)
	}
	// Replay and conflict on idempotent request id.
	if status2, raw2 := env.do("POST", "/v1/workers/"+wSteer.ID+"/steer", steerBody, withBearer(token)); status2 != 200 || string(raw2) != string(raw) {
		t.Fatalf("steer replay = %d %s", status2, raw2)
	}
	if status, raw := env.do("POST", "/v1/workers/"+wSteer.ID+"/steer", map[string]any{
		"requestId": "steer-1", "message": "different",
	}, withBearer(token)); status != 409 || !strings.Contains(string(raw), `"code":"request_id_conflict"`) {
		t.Fatalf("steer request conflict = %d %s", status, raw)
	}
	wSteer = waitStatus(wSteer.ID, "idle")
	if wSteer.Result != "done: use approach B" || wSteer.Error != "" {
		t.Fatalf("steer result = %+v", wSteer)
	}
	// Admin detail exposes accepted and applied honestly.
	status, raw = env.adminReq("GET", "/admin/api/workers/"+wSteer.ID, nil)
	if status != 200 {
		t.Fatalf("admin worker detail = %d %s", status, raw)
	}
	var detail struct {
		Steers []model.WorkerSteer `json:"steers"`
	}
	if err := json.Unmarshal(raw, &detail); err != nil || len(detail.Steers) != 1 ||
		detail.Steers[0].AcceptedAt == "" || detail.Steers[0].AppliedAt == "" || detail.Steers[0].Message != "use approach B" {
		t.Fatalf("admin steers = %s, %v", raw, err)
	}
	status, raw = env.do("GET", "/v1/events?after="+itoa(headBeforeSteer)+"&epoch="+epoch+"&limit=50", nil, withBearer(token))
	if status != 200 {
		t.Fatalf("events after steer = %d %s", status, raw)
	}
	evs := decodeJSON[eventsResp](t, raw)
	if evs.Reset {
		t.Fatalf("unexpected reset in steer events: %s", raw)
	}
	acceptedIdx, appliedIdx := -1, -1
	lastSeq := headBeforeSteer
	for i, ev := range evs.Events {
		if ev.Epoch != epoch || ev.Seq <= lastSeq {
			t.Fatalf("event ordering broken: %+v last=%d", ev, lastSeq)
		}
		lastSeq = ev.Seq
		if ev.Type == "worker.steer_accepted" && ev.WorkerID == wSteer.ID {
			if acceptedIdx >= 0 {
				t.Fatalf("duplicate accepted event: %+v", evs.Events)
			}
			acceptedIdx = i
		}
		if ev.Type == "worker.steer_applied" && ev.WorkerID == wSteer.ID {
			if appliedIdx >= 0 {
				t.Fatalf("duplicate applied event: %+v", evs.Events)
			}
			appliedIdx = i
		}
	}
	if acceptedIdx < 0 || appliedIdx < 0 || acceptedIdx >= appliedIdx {
		t.Fatalf("steer events missing/out of order: accepted=%d applied=%d events=%+v", acceptedIdx, appliedIdx, evs.Events)
	}

	// Abort stops a running worker; aborting an idle worker is a no-op.
	_, wAbort := create("w-abort", "WAIT_ABORT forever")
	wAbort = waitStatus(wAbort.ID, "running")
	abortBody := map[string]any{"requestId": "abort-1"}
	status, raw = env.do("POST", "/v1/workers/"+wAbort.ID+"/abort", abortBody, withBearer(token))
	if status != 200 {
		t.Fatalf("abort = %d %s", status, raw)
	}
	aborted := decodeJSON[model.Worker](t, raw)
	if aborted.Status != "cancelled" || aborted.Result != "" || aborted.Error != "" {
		t.Fatalf("abort response = %+v", aborted)
	}
	if status2, raw2 := env.do("POST", "/v1/workers/"+wAbort.ID+"/abort", abortBody, withBearer(token)); status2 != 200 || string(raw2) != string(raw) {
		t.Fatalf("abort replay = %d %s", status2, raw2)
	}
	status, raw = env.do("POST", "/v1/workers/"+w1.ID+"/abort", map[string]any{"requestId": "abort-idle"}, withBearer(token))
	if status != 200 || !strings.Contains(string(raw), `"status":"idle"`) {
		t.Fatalf("abort idle = %d %s", status, raw)
	}

	// Failure and missing-auth failures are visible, not silently substituted.
	_, wFail := create("w-fail", "FAIL now")
	wFail = waitStatus(wFail.ID, "failed")
	if !strings.Contains(wFail.Error, "fake provider failure") || wFail.Result != "" {
		t.Fatalf("failed worker = %+v", wFail)
	}

	// Project active worker limit (maxWorkers=2).
	_, lim1 := create("lim-1", "WAIT_ABORT one")
	_, lim2 := create("lim-2", "WAIT_ABORT two")
	if status, _ := create("lim-3", "over limit"); status != 409 {
		t.Fatalf("limit third = %d", status)
	}
	if status, raw := env.do("POST", "/v1/workers/"+lim1.ID+"/abort", map[string]any{"requestId": "a-lim-1"}, withBearer(token)); status != 200 {
		t.Fatalf("abort lim1 = %d %s", status, raw)
	}
	if status, raw := env.do("POST", "/v1/workers/"+lim2.ID+"/abort", map[string]any{"requestId": "a-lim-2"}, withBearer(token)); status != 200 {
		t.Fatalf("abort lim2 = %d %s", status, raw)
	}
	_, lim3 := create("lim-3", "Normal after abort")
	waitStatus(lim3.ID, "idle")

	// WebSocket: snapshot, incremental replay, epoch mismatch, gap reset.
	_, wWS := create("w-ws", "Normal ws event task")
	wsURL := "ws" + strings.TrimPrefix(env.ts.URL, "http") + "/v1/ws"
	dial := func(query string) *websocket.Conn {
		d := websocket.Dialer{}
		h := http.Header{}
		h.Set("Authorization", "Bearer "+token)
		conn, _, err := d.Dial(wsURL+query, h)
		if err != nil {
			t.Fatalf("ws dial: %v", err)
		}
		return conn
	}
	conn := dial("")
	_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
	var first struct {
		Type     string         `json:"type"`
		Epoch    string         `json:"epoch"`
		HeadSeq  int64          `json:"headSeq"`
		Reset    bool           `json:"reset"`
		Snapshot model.Snapshot `json:"snapshot"`
	}
	if err := conn.ReadJSON(&first); err != nil || first.Type != "snapshot" || !first.Reset || first.Snapshot.Epoch == "" ||
		len(first.Snapshot.Workers) == 0 || len(first.Snapshot.Projects) != 2 || len(first.Snapshot.Models) != 4 || len(first.Snapshot.Profiles) == 0 {
		t.Fatalf("ws first = %+v err=%v", first, err)
	}
	_ = conn.Close()

	// Incremental cursor: ready first, then live events with seq > after.
	conn = dial("?after=" + itoa(first.HeadSeq) + "&epoch=" + first.Snapshot.Epoch)
	_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
	var ready struct {
		Type    string `json:"type"`
		Epoch   string `json:"epoch"`
		HeadSeq int64  `json:"headSeq"`
		Reset   bool   `json:"reset"`
	}
	if err := conn.ReadJSON(&ready); err != nil || ready.Type != "ready" || ready.Reset || ready.Epoch != first.Snapshot.Epoch {
		t.Fatalf("ws ready = %+v err=%v", ready, err)
	}
	_, wWS2 := create("w-ws2", "Normal ws live task")
	foundLive := false
	for i := 0; i < 30; i++ {
		var msg struct {
			Type  string      `json:"type"`
			Event model.Event `json:"event"`
		}
		if err := conn.ReadJSON(&msg); err != nil {
			t.Fatalf("ws live read: %v", err)
		}
		if msg.Type == "event" && msg.Event.WorkerID == wWS2.ID && msg.Event.Seq > first.HeadSeq {
			foundLive = true
			break
		}
	}
	_ = conn.Close()
	if !foundLive {
		t.Fatal("did not receive live worker event after ready")
	}
	waitStatus(wWS.ID, "idle")
	waitStatus(wWS2.ID, "idle")

	conn = dial("?after=0&epoch=wrong-epoch")
	_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
	first = struct {
		Type     string         `json:"type"`
		Epoch    string         `json:"epoch"`
		HeadSeq  int64          `json:"headSeq"`
		Reset    bool           `json:"reset"`
		Snapshot model.Snapshot `json:"snapshot"`
	}{}
	if err := conn.ReadJSON(&first); err != nil || first.Type != "snapshot" || !first.Reset || first.Epoch == "wrong-epoch" {
		t.Fatalf("ws epoch mismatch = %+v err=%v", first, err)
	}
	_ = conn.Close()

	// Gap detection via HTTP fallback: emit more than eventRetention (50).
	for i := 0; i < 60; i++ {
		if _, err := env.st.EmitEvent("worker.updated", "gap-test", map[string]int{"i": i}); err != nil {
			t.Fatal(err)
		}
	}
	epoch, head, oldest, err := env.st.Meta()
	if err != nil {
		t.Fatal(err)
	}
	if head-oldest+1 != 50 {
		t.Fatalf("retention not bounded: head=%d oldest=%d", head, oldest)
	}
	status, raw = env.do("GET", "/v1/events?after=0&epoch="+epoch+"&limit=50", nil, withBearer(token))
	if status != 200 {
		t.Fatalf("gap events = %d %s", status, raw)
	}
	gap := decodeJSON[eventsResp](t, raw)
	if !gap.Reset || gap.Snapshot == nil || gap.Snapshot.HeadSeq != head || len(gap.Events) != 0 {
		t.Fatalf("gap response = %s", raw)
	}
	// Valid cursor at oldest-1 replays in order up to limit, without duplicates.
	status, raw = env.do("GET", "/v1/events?after="+itoa(oldest-1)+"&epoch="+epoch+"&limit=10", nil, withBearer(token))
	if status != 200 {
		t.Fatalf("replay events = %d %s", status, raw)
	}
	replay := decodeJSON[eventsResp](t, raw)
	if replay.Reset || replay.Snapshot != nil || len(replay.Events) != 10 || replay.Events[0].Seq != oldest {
		t.Fatalf("replay response = %s", raw)
	}
	for i := 1; i < len(replay.Events); i++ {
		if replay.Events[i].Seq != replay.Events[i-1].Seq+1 {
			t.Fatalf("replay sequence gap/duplicate: %+v", replay.Events)
		}
	}

	// Missing server provider credentials are a visible Worker failure and
	// never expose a key or silently substitute another model.
	noAuthEnv := newTestEnvWithoutCredentials(t)
	noAuthToken := noAuthEnv.pairDevice("noauth-phone")
	_, noAuthProfileRaw := noAuthEnv.do("POST", "/v1/profiles", map[string]any{
		"name": "No Auth", "slug": "no-auth", "modelAlias": "m1", "effort": "low",
	}, withBearer(noAuthToken))
	noAuthProfile := decodeJSON[model.Profile](t, noAuthProfileRaw)
	status, raw = noAuthEnv.do("POST", "/v1/workers", map[string]any{
		"requestId": "w-noauth", "projectId": "demo", "profileId": noAuthProfile.ID, "brief": "hello",
	}, withBearer(noAuthToken))
	if status != 201 {
		t.Fatalf("create noauth = %d %s", status, raw)
	}
	noAuth := decodeJSON[model.Worker](t, raw)
	waitFor(t, 8*time.Second, "noauth worker failed", func() bool {
		got, err := noAuthEnv.st.GetWorker(noAuth.ID)
		return err == nil && got.Status == "failed"
	})
	noAuthRec, err := noAuthEnv.st.GetWorker(noAuth.ID)
	if err != nil || !strings.Contains(noAuthRec.Error, "credentials") || noAuthRec.Result != "" || strings.Contains(noAuthRec.Error, "secret") {
		t.Fatalf("missing auth failure = %+v err=%v", noAuthRec.Worker, err)
	}
}

func itoa(v int64) string {
	return strconv.FormatInt(v, 10)
}

func TestWorkerListImmutableCreationOrderAcrossStatusUpdates(t *testing.T) {
	env := newTestEnv(t)
	token := env.pairDevice("phone")
	status, raw := env.do("POST", "/v1/profiles", map[string]any{
		"name": "Order Profile", "slug": "order-profile", "modelAlias": "m1", "effort": "low",
	}, withBearer(token))
	if status != 201 {
		t.Fatalf("profile = %d %s", status, raw)
	}
	profile := decodeJSON[map[string]any](t, raw)
	profileID := profile["id"].(string)
	create := func(reqID, brief string) string {
		status, raw := env.do("POST", "/v1/workers", map[string]any{
			"requestId": reqID, "projectId": "demo", "profileId": profileID, "brief": brief,
		}, withBearer(token))
		if status != 201 {
			t.Fatalf("worker create = %d %s", status, raw)
		}
		wk := decodeJSON[model.Worker](t, raw)
		return wk.ID
	}
	getWorker := func(id string) model.Worker {
		status, raw := env.do("GET", "/v1/workers/"+id, nil, withBearer(token))
		if status != 200 {
			t.Fatalf("get worker = %d %s", status, raw)
		}
		return decodeJSON[model.Worker](t, raw)
	}
	waitStatus := func(id, want string) model.Worker {
		var last model.Worker
		waitFor(t, 8*time.Second, "worker "+id+" "+want, func() bool {
			last = getWorker(id)
			return last.Status == want
		})
		return last
	}
	listIDs := func(admin bool) []string {
		t.Helper()
		var raw []byte
		var status int
		if admin {
			status, raw = env.adminReq("GET", "/admin/api/workers", nil)
		} else {
			status, raw = env.do("GET", "/v1/workers", nil, withBearer(token))
		}
		if status != 200 {
			t.Fatalf("list workers admin=%v = %d %s", admin, status, raw)
		}
		var resp struct {
			Workers []model.Worker `json:"workers"`
		}
		if err := json.Unmarshal(raw, &resp); err != nil {
			t.Fatal(err)
		}
		ids := make([]string, 0, len(resp.Workers))
		for _, w := range resp.Workers {
			ids = append(ids, w.ID)
		}
		return ids
	}
	checkOrder := func(want ...string) {
		t.Helper()
		for _, admin := range []bool{false, true} {
			got := listIDs(admin)
			if len(got) != len(want) {
				t.Fatalf("admin=%v workers len = %d want %d (%v)", admin, len(got), len(want), got)
			}
			for i := range want {
				if got[i] != want[i] {
					t.Fatalf("admin=%v order[%d] = %q want %q (got=%v)", admin, i, got[i], want[i], got)
				}
			}
		}
	}

	w1 := create("order-1", "first task")
	waitStatus(w1, "idle")
	w2 := create("order-2", "WAIT_ABORT second task")
	waitStatus(w2, "running")
	w3 := create("order-3", "WAIT_ABORT third task")
	waitStatus(w3, "running")
	checkOrder(w1, w2, w3)

	// Status transitions must not reorder the list.
	status, raw = env.do("POST", "/v1/workers/"+w2+"/abort", map[string]any{"requestId": "order-abort-2"}, withBearer(token))
	if status != 200 || !strings.Contains(string(raw), `"status":"cancelled"`) {
		t.Fatalf("abort w2 = %d %s", status, raw)
	}
	checkOrder(w1, w2, w3)
	status, raw = env.do("POST", "/v1/workers/"+w3+"/abort", map[string]any{"requestId": "order-abort-3"}, withBearer(token))
	if status != 200 || !strings.Contains(string(raw), `"status":"cancelled"`) {
		t.Fatalf("abort w3 = %d %s", status, raw)
	}
	checkOrder(w1, w2, w3)
}
