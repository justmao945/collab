package store

import (
	"database/sql"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"collab/server/internal/config"
	"collab/server/internal/model"
)

func openTestStore(t *testing.T, retention int) *Store {
	t.Helper()
	st, err := Open(t.TempDir(), retention, 50, 10, 10)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = st.Close() })
	if _, err := st.StartEpoch(); err != nil {
		t.Fatal(err)
	}
	return st
}

func TestProfilesOptimisticRevisionAndArchive(t *testing.T) {
	st := openTestStore(t, 100)
	p := model.Profile{
		ID: "p1", Slug: "reviewer", Name: "Reviewer", IntendedUse: "reviews",
		Prompt: "Be careful", ModelAlias: "m1", Effort: "low",
	}
	if err := st.CreateProfile(&p); err != nil {
		t.Fatalf("create profile: %v", err)
	}
	if p.Revision != 1 || p.Archived {
		t.Fatalf("new profile = %+v", p)
	}
	dup := p
	dup.ID = "p2"
	if err := st.CreateProfile(&dup); !errors.Is(err, ErrSlugConflict) {
		t.Fatalf("duplicate slug err = %v", err)
	}
	p.Name = "Reviewer 2"
	if err := st.UpdateProfile(&p); err != nil {
		t.Fatalf("update profile: %v", err)
	}
	if p.Revision != 2 {
		t.Fatalf("revision = %d", p.Revision)
	}
	stale := p
	stale.Revision = 1
	if err := st.UpdateProfile(&stale); !errors.Is(err, ErrRevisionConflict) {
		t.Fatalf("stale update err = %v", err)
	}
	got, err := st.GetProfile("p1")
	if err != nil || got.Name != "Reviewer 2" || got.Revision != 2 {
		t.Fatalf("get profile = %+v, %v", got, err)
	}
	rev1 := 1
	if _, err := st.ArchiveProfile("p1", &rev1); !errors.Is(err, ErrRevisionConflict) {
		t.Fatalf("stale archive err = %v", err)
	}
	rev2 := 2
	archived, err := st.ArchiveProfile("p1", &rev2)
	if err != nil || !archived.Archived || archived.Revision != 3 {
		t.Fatalf("archive = %+v, %v", archived, err)
	}
	if err := st.UpdateProfile(&archived); !errors.Is(err, ErrArchived) {
		t.Fatalf("update archived err = %v", err)
	}
	again, err := st.ArchiveProfile("p1", nil)
	if err != nil || !again.Archived || again.Revision != 3 {
		t.Fatalf("idempotent archive = %+v, %v", again, err)
	}
	list, err := st.ListProfiles()
	if err != nil || len(list) != 1 || !list[0].Archived {
		t.Fatalf("list = %+v, %v", list, err)
	}
}

func TestIdempotencyPersistentAndConflictData(t *testing.T) {
	st := openTestStore(t, 100)
	rec, exists, err := st.BeginIdempotency("req-1", "worker.create", "hash-a")
	if err != nil || exists || rec.Completed {
		t.Fatalf("begin = %+v exists=%v err=%v", rec, exists, err)
	}
	rec2, exists, err := st.BeginIdempotency("req-1", "worker.create", "hash-a")
	if err != nil || !exists || rec2.Completed {
		t.Fatalf("second begin = %+v exists=%v err=%v", rec2, exists, err)
	}
	if err := st.CompleteIdempotency("req-1", 201, []byte(`{"ok":true}`)); err != nil {
		t.Fatal(err)
	}
	rec3, err := st.GetIdempotency("req-1")
	if err != nil || !rec3.Completed || rec3.StatusCode != 201 || string(rec3.Response) != `{"ok":true}` {
		t.Fatalf("completed rec = %+v, %v", rec3, err)
	}
	// Reopening the store preserves the completed record (durable idempotency).
	rec4, exists, err := st.BeginIdempotency("req-1", "worker.create", "hash-a")
	if err != nil || !exists || rec4.StatusCode != rec3.StatusCode || string(rec4.Response) != string(rec3.Response) {
		t.Fatalf("replay = %+v exists=%v err=%v", rec4, exists, err)
	}
	// A conflicting reuse returns the existing record so callers reject it.
	conflict, exists, err := st.BeginIdempotency("req-1", "worker.steer", "hash-b")
	if err != nil || !exists || conflict.Action != "worker.create" || conflict.RequestHash != "hash-a" {
		t.Fatalf("conflict = %+v exists=%v err=%v", conflict, exists, err)
	}
	if _, _, err := st.BeginIdempotency("req-2", "test", "hash"); err != nil {
		t.Fatal(err)
	}
	if err := st.DeleteIdempotency("req-2"); err != nil {
		t.Fatal(err)
	}
	if _, err := st.GetIdempotency("req-2"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("deleted idempotency err = %v", err)
	}
}

func TestPendingIdempotencyRecoveredOnReopen(t *testing.T) {
	dir := t.TempDir()
	open := func() *Store {
		st, err := Open(dir, 100, 50, 10, 10)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := st.StartEpoch(); err != nil {
			_ = st.Close()
			t.Fatal(err)
		}
		return st
	}
	st := open()
	for _, id := range []string{"pending-create", "pending-steer", "pending-abort"} {
		if _, exists, err := st.BeginIdempotency(id, "worker.create", "hash-"+id); err != nil || exists {
			t.Fatalf("begin %s = exists %v err %v", id, exists, err)
		}
	}
	if _, exists, err := st.BeginIdempotency("completed-abort", "worker.abort:w1", "hash-done"); err != nil || exists {
		t.Fatalf("begin completed = exists %v err %v", exists, err)
	}
	if err := st.CompleteIdempotency("completed-abort", 200, []byte(`{"status":"cancelled"}`)); err != nil {
		t.Fatal(err)
	}
	if err := st.Close(); err != nil {
		t.Fatal(err)
	}

	st2 := open()
	defer st2.Close()
	for _, id := range []string{"pending-create", "pending-steer", "pending-abort"} {
		if _, err := st2.GetIdempotency(id); !errors.Is(err, ErrNotFound) {
			t.Fatalf("pending %s survived startup: %v", id, err)
		}
		if _, exists, err := st2.BeginIdempotency(id, "worker.create", "fresh-"+id); err != nil || exists {
			t.Fatalf("pending %s still wedged: exists=%v err=%v", id, exists, err)
		}
	}
	done, err := st2.GetIdempotency("completed-abort")
	if err != nil || !done.Completed || done.StatusCode != 200 || string(done.Response) != `{"status":"cancelled"}` {
		t.Fatalf("completed idempotency after reopen = %+v err=%v", done, err)
	}
}

func TestStartWorkerAndCancelQueuedAreConditional(t *testing.T) {
	st := openTestStore(t, 100)
	project := config.ProjectConfig{ID: "p1", Name: "P1", Root: t.TempDir(), MaxWorkers: 4, Revision: 1}
	if err := st.CreateProject(&project); err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC().Format(time.RFC3339Nano)
	newRec := func(id string) *model.WorkerRecord {
		return &model.WorkerRecord{
			Worker: model.Worker{
				ID: id, ProjectID: "p1", ProfileID: "profile", ProfileRevision: 1,
				Name: "Worker", ModelAlias: "m1", ModelName: "Model", Effort: "high",
				Brief: "brief", Status: "queued", CreatedAt: now, UpdatedAt: now,
				ChangedPaths: []string{}, TestEvidence: []string{},
			},
			ProfilePrompt: "prompt", SessionID: "session-" + id,
			Provider: "opencode-go", ModelID: "deepseek-v4.1-flash",
		}
	}

	cancelled := newRec("cancelled-1")
	if _, err := st.CreateWorker(cancelled); err != nil {
		t.Fatal(err)
	}
	if _, applied, err := st.CancelQueuedWorker(cancelled.ID); err != nil || !applied {
		t.Fatalf("conditional cancel = applied %v err %v", applied, err)
	}
	stale := *cancelled
	stale.CurrentActivity = "Thinking"
	stale.Turn = 1
	if ev, started, err := st.StartWorker(&stale); err != nil || started || ev.Type != "" {
		t.Fatalf("stale queued start = started %v event %+v err %v", started, ev, err)
	}
	got, err := st.GetWorker(cancelled.ID)
	if err != nil || got.Status != "cancelled" || got.Turn != 0 || got.CurrentActivity != "" {
		t.Fatalf("worker after stale start = %+v err=%v", got.Worker, err)
	}
	if _, applied, err := st.CancelQueuedWorker(cancelled.ID); err != nil || applied {
		t.Fatalf("second conditional cancel = applied %v err %v", applied, err)
	}

	startable := newRec("started-1")
	if _, err := st.CreateWorker(startable); err != nil {
		t.Fatal(err)
	}
	startable.CurrentActivity = "Thinking"
	startable.Turn = 1
	if ev, started, err := st.StartWorker(startable); err != nil || !started || ev.Type != "worker.updated" || startable.Status != "running" {
		t.Fatalf("queued start = started %v event %+v rec %+v err %v", started, ev, startable.Worker, err)
	}
	got, err = st.GetWorker(startable.ID)
	if err != nil || got.Status != "running" || got.Turn != 1 || got.CurrentActivity != "Thinking" {
		t.Fatalf("started worker = %+v err=%v", got.Worker, err)
	}
	if ev, started, err := st.StartWorker(startable); err != nil || started || ev.Type != "" {
		t.Fatalf("duplicate start = started %v event %+v err %v", started, ev, err)
	}
	if _, applied, err := st.CancelQueuedWorker(startable.ID); err != nil || applied {
		t.Fatalf("cancel running = applied %v err %v", applied, err)
	}
	got, err = st.GetWorker(startable.ID)
	if err != nil || got.Status != "running" {
		t.Fatalf("running worker after cancel attempt = %+v err=%v", got.Worker, err)
	}
}

func TestEventsReplayRetentionGapAndEpoch(t *testing.T) {
	st := openTestStore(t, 3)
	epoch, err := st.StartEpoch()
	if err != nil {
		t.Fatal(err)
	}
	var sink []model.Event
	st.SetEventSink(func(ev model.Event) { sink = append(sink, ev) })
	p := model.Profile{ID: "p1", Slug: "p1", Name: "P1", ModelAlias: "m1"}
	if err := st.CreateProfile(&p); err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC().Format(time.RFC3339Nano)
	rec := model.WorkerRecord{
		Worker: model.Worker{
			ID: "w1", ProjectID: "demo", ProfileID: "p1", ProfileRevision: 1, Name: "w", ModelAlias: "m1",
			ModelName: "M", Brief: "b", Status: "queued", CreatedAt: now, UpdatedAt: now,
			ChangedPaths: []string{}, TestEvidence: []string{},
		},
		SessionID: "session-1", Provider: "fake", ModelID: "m1",
	}
	if _, err := st.CreateWorker(&rec); err != nil {
		t.Fatal(err)
	}
	for i := 0; i < 4; i++ {
		if _, err := st.EmitEvent("worker.updated", "w1", map[string]string{"i": string(rune('0' + i))}); err != nil {
			t.Fatal(err)
		}
	}
	_, head, oldest, err := st.Meta()
	if err != nil {
		t.Fatal(err)
	}
	if head != 5 || oldest != 3 {
		t.Fatalf("head=%d oldest=%d", head, oldest)
	}
	if len(sink) != 5 {
		t.Fatalf("sink events = %d", len(sink))
	}
	for i, ev := range sink {
		if ev.Seq != int64(i+1) || ev.Epoch != epoch {
			t.Fatalf("sink[%d] = %+v", i, ev)
		}
	}
	// Cursor at oldest-1 is still contiguous and replays retained events in order.
	batch, err := st.ReadEvents(2, epoch, true, true, 0)
	if err != nil || batch.Reset || len(batch.Events) != 3 || batch.Events[0].Seq != 3 || batch.Events[2].Seq != 5 {
		t.Fatalf("valid replay = %+v, %v", batch, err)
	}
	// Cursor before retained window is a gap and must reset with a snapshot.
	batch, err = st.ReadEvents(1, epoch, true, true, 0)
	if err != nil || !batch.Reset || len(batch.Events) != 0 || len(batch.Workers) != 1 || len(batch.Profiles) != 1 || batch.HeadSeq != 5 {
		t.Fatalf("gap replay = %+v, %v", batch, err)
	}
	// Epoch mismatch resets.
	batch, err = st.ReadEvents(5, "other-epoch", true, true, 0)
	if err != nil || !batch.Reset || batch.Epoch != epoch {
		t.Fatalf("epoch mismatch = %+v, %v", batch, err)
	}
	// Cursor at head is valid with no events; cursor ahead resets.
	batch, err = st.ReadEvents(5, epoch, true, true, 0)
	if err != nil || batch.Reset || len(batch.Events) != 0 {
		t.Fatalf("at head = %+v, %v", batch, err)
	}
	batch, err = st.ReadEvents(99, epoch, true, true, 0)
	if err != nil || !batch.Reset {
		t.Fatalf("ahead = %+v, %v", batch, err)
	}
	// Limit trims replay.
	batch, err = st.ReadEvents(2, epoch, true, true, 1)
	if err != nil || batch.Reset || len(batch.Events) != 1 || batch.Events[0].Seq != 3 {
		t.Fatalf("limited = %+v, %v", batch, err)
	}
	// New epoch clears events and resets head; snapshot still has worker.
	epoch2, err := st.StartEpoch()
	if err != nil || epoch2 == epoch {
		t.Fatalf("new epoch = %q, %v", epoch2, err)
	}
	batch, err = st.ReadEvents(0, epoch2, true, true, 0)
	if err != nil || batch.Reset || batch.HeadSeq != 0 || len(batch.Events) != 0 {
		t.Fatalf("fresh epoch = %+v, %v", batch, err)
	}
	batch, err = st.ReadEvents(0, epoch, true, true, 0)
	if err != nil || !batch.Reset || len(batch.Workers) != 1 {
		t.Fatalf("old epoch reset = %+v, %v", batch, err)
	}
}

func TestAtomicWorkerCreateAndSteerIdempotency(t *testing.T) {
	st := openTestStore(t, 100)
	now := time.Now().UTC().Format(time.RFC3339Nano)
	if _, exists, err := st.BeginIdempotency("create-1", "worker.create", "hash-create"); err != nil || exists {
		t.Fatalf("begin create idempotency = exists:%v err=%v", exists, err)
	}
	rec := model.WorkerRecord{
		Worker: model.Worker{
			ID: "w-atomic", ProjectID: "demo", ProfileID: "p1", ProfileRevision: 1, Name: "w",
			ModelAlias: "m1", ModelName: "M", Brief: "b", Status: "running", CreatedAt: now, UpdatedAt: now,
			ChangedPaths: []string{}, TestEvidence: []string{},
		},
		SessionID: "sess", Provider: "fake", ModelID: "m1",
	}
	response := []byte(`{"id":"w-atomic","status":"queued"}`)
	if _, err := st.CreateWorkerIdempotent(&rec, "create-1", 201, response); err != nil {
		t.Fatal(err)
	}
	idem, err := st.GetIdempotency("create-1")
	if err != nil || !idem.Completed || idem.StatusCode != 201 || string(idem.Response) != string(response) {
		t.Fatalf("completed create idempotency = %+v err=%v", idem, err)
	}
	if got, err := st.GetWorker("w-atomic"); err != nil || got.Status != "running" {
		t.Fatalf("atomic worker = %+v err=%v", got, err)
	}
	if _, exists, err := st.BeginIdempotency("steer-1", "worker.steer:w-atomic", "hash-steer"); err != nil || exists {
		t.Fatalf("begin steer idempotency = exists:%v err=%v", exists, err)
	}
	worker, steerResponse, err := st.AcceptWorkerSteerIdempotent("steer-1", "w-atomic", "next step")
	if err != nil || worker.ID != "w-atomic" || len(steerResponse) == 0 {
		t.Fatalf("idempotent steer = %+v response=%s err=%v", worker, steerResponse, err)
	}
	idem, err = st.GetIdempotency("steer-1")
	if err != nil || !idem.Completed || idem.StatusCode != 200 || string(idem.Response) != string(steerResponse) {
		t.Fatalf("completed steer idempotency = %+v err=%v", idem, err)
	}
	pending, err := st.ListPendingSteers("w-atomic")
	if err != nil || len(pending) != 1 || pending[0].Message != "next step" {
		t.Fatalf("pending steers = %+v err=%v", pending, err)
	}
}

func TestWorkerReconcileAndSteers(t *testing.T) {
	st := openTestStore(t, 100)
	var events []model.Event
	st.SetEventSink(func(ev model.Event) { events = append(events, ev) })
	now := time.Now().UTC().Format(time.RFC3339Nano)
	rec := model.WorkerRecord{
		Worker: model.Worker{
			ID: "w1", ProjectID: "demo", ProfileID: "p1", ProfileRevision: 1, Name: "w", ModelAlias: "m1",
			ModelName: "M", Brief: "b", Status: "running", CreatedAt: now, UpdatedAt: now,
			ChangedPaths: []string{}, TestEvidence: []string{},
		},
		SessionID: "sess", Provider: "fake", ModelID: "m1",
	}
	if _, err := st.CreateWorker(&rec); err != nil {
		t.Fatal(err)
	}
	active, err := st.CountActiveWorkers("demo")
	if err != nil || active != 1 {
		t.Fatalf("active=%d err=%v", active, err)
	}
	if _, err := st.AcceptWorkerSteer("s1", "w1", "fix tests"); err != nil {
		t.Fatal(err)
	}
	pending, err := st.ListPendingSteers("w1")
	if err != nil || len(pending) != 1 || pending[0].AppliedAt != "" {
		t.Fatalf("pending = %+v, %v", pending, err)
	}
	applied, err := st.ApplyWorkerSteers("w1", []string{"s1"})
	if err != nil || len(applied) != 1 || applied[0].AppliedAt == "" || applied[0].Message != "fix tests" {
		t.Fatalf("applied = %+v, %v", applied, err)
	}
	all, err := st.ListWorkerSteers("w1")
	if err != nil || len(all) != 1 || all[0].AppliedAt == "" {
		t.Fatalf("all = %+v, %v", all, err)
	}
	foundAccepted, foundApplied := false, false
	for _, ev := range events {
		if ev.Type == "worker.steer_accepted" {
			foundAccepted = true
		}
		if ev.Type == "worker.steer_applied" {
			foundApplied = true
		}
	}
	if !foundAccepted || !foundApplied {
		t.Fatalf("steer events missing: %+v", events)
	}
	changed, err := st.ReconcileWorkers(time.Now())
	if err != nil || len(changed) != 1 || changed[0].Status != "interrupted" || changed[0].Error == "" {
		t.Fatalf("reconcile = %+v, %v", changed, err)
	}
	active, _ = st.CountActiveWorkers("demo")
	if active != 0 {
		t.Fatalf("active after reconcile = %d", active)
	}
	if _, err := st.AcceptWorkerSteer("s2", "w1", "too late"); !errors.Is(err, ErrNotRunning) {
		t.Fatalf("accept after interrupt err = %v", err)
	}
}

func TestDevicesAndLimits(t *testing.T) {
	st, err := Open(t.TempDir(), 100, 50, 1, 1)
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	if _, err := st.StartEpoch(); err != nil {
		t.Fatal(err)
	}
	d, err := st.CreateDevice("phone", "hash-1")
	if err != nil || d.ID == "" || d.RevokedAt != "" {
		t.Fatalf("create device = %+v, %v", d, err)
	}
	if _, err := st.CreateDevice("phone2", "hash-2"); !errors.Is(err, ErrLimit) {
		t.Fatalf("device limit err = %v", err)
	}
	found, err := st.FindActiveDeviceByTokenHash("hash-1")
	if err != nil || found.ID != d.ID {
		t.Fatalf("find active = %+v, %v", found, err)
	}
	rev, err := st.RevokeDevice(d.ID)
	if err != nil || rev.RevokedAt == "" {
		t.Fatalf("revoke = %+v, %v", rev, err)
	}
	if _, err := st.FindActiveDeviceByTokenHash("hash-1"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("revoked lookup err = %v", err)
	}
	// Profile limit is 1.
	p := model.Profile{ID: "p1", Slug: "p1", Name: "P1", ModelAlias: "m1"}
	if err := st.CreateProfile(&p); err != nil {
		t.Fatal(err)
	}
	p2 := model.Profile{ID: "p2", Slug: "p2", Name: "P2", ModelAlias: "m1"}
	if err := st.CreateProfile(&p2); !errors.Is(err, ErrLimit) {
		t.Fatalf("profile limit err = %v", err)
	}
}

func TestSettingsPersistenceRevisionAndLimits(t *testing.T) {
	dir := t.TempDir()
	st, err := Open(dir, 100, 50, 10, 10)
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	if _, found, err := st.GetSettings(); err != nil || found {
		t.Fatalf("fresh GetSettings found=%v err=%v", found, err)
	}
	settings := config.Settings{
		Name: "server one", PublicOrigin: "https://192.168.1.5:7443",
		Limits: config.DefaultLimits(),
	}
	settings.Limits.EventRetention = 123
	if err := st.CreateSettings(&settings); err != nil {
		t.Fatal(err)
	}
	if settings.Revision != 1 {
		t.Fatalf("created revision = %d", settings.Revision)
	}
	if err := st.CreateSettings(&settings); !errors.Is(err, ErrExists) {
		t.Fatalf("duplicate settings create err = %v", err)
	}
	got, found, err := st.GetSettings()
	if err != nil || !found || got.Name != "server one" || got.Limits.EventRetention != 123 || got.Revision != 1 {
		t.Fatalf("get settings = %+v found=%v err=%v", got, found, err)
	}
	stale := got
	stale.Revision = 0
	if err := st.UpdateSettings(&stale); !errors.Is(err, ErrRevisionConflict) {
		t.Fatalf("stale settings update err = %v", err)
	}
	got.Name = "server two"
	got.Limits.EventReplayLimit = 77
	if err := st.UpdateSettings(&got); err != nil {
		t.Fatal(err)
	}
	if got.Revision != 2 {
		t.Fatalf("updated revision = %d", got.Revision)
	}
	if err := st.Close(); err != nil {
		t.Fatal(err)
	}
	st2, err := Open(dir, 100, 50, 10, 10)
	if err != nil {
		t.Fatal(err)
	}
	defer st2.Close()
	persisted, found, err := st2.GetSettings()
	if err != nil || !found || persisted.Name != "server two" ||
		persisted.Limits.EventReplayLimit != 77 || persisted.Revision != 2 {
		t.Fatalf("persisted settings = %+v found=%v err=%v", persisted, found, err)
	}
	st2.ApplyLimits(config.LimitsConfig{EventRetention: 10, LogRetention: 20, MaxProfiles: 3, MaxDevices: 4})
	if st2.eventRetention != 10 || st2.logRetention != 20 || st2.maxProfiles != 3 || st2.maxDevices != 4 {
		t.Fatalf("limits not applied: %+v", st2)
	}
}

func TestProjectsCRUDRevisionPersistenceAndDeleteInUse(t *testing.T) {
	base := t.TempDir()
	rootA := filepath.Join(base, "a")
	rootB := filepath.Join(base, "b")
	for _, dir := range []string{rootA, rootB} {
		if err := os.MkdirAll(dir, 0o755); err != nil {
			t.Fatal(err)
		}
	}
	dir := filepath.Join(base, "data")
	st, err := Open(dir, 100, 50, 10, 10)
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	p1 := config.ProjectConfig{ID: "one", Name: "One", Root: rootA, MaxWorkers: 2}
	if err := st.CreateProject(&p1); err != nil {
		t.Fatal(err)
	}
	if p1.Revision != 1 {
		t.Fatalf("project revision = %d", p1.Revision)
	}
	dupID := p1
	if err := st.CreateProject(&dupID); !errors.Is(err, ErrExists) {
		t.Fatalf("duplicate project id err = %v", err)
	}
	dupName := config.ProjectConfig{ID: "other", Name: "ONE", Root: rootB}
	if err := st.CreateProject(&dupName); !errors.Is(err, ErrNameConflict) {
		t.Fatalf("duplicate project name err = %v", err)
	}
	p2 := config.ProjectConfig{ID: "two", Name: "Two", Root: rootB}
	if err := st.CreateProject(&p2); err != nil {
		t.Fatal(err)
	}

	stale := p1
	stale.Revision = 0
	stale.Root = rootB
	if err := st.UpdateProject(&stale); !errors.Is(err, ErrRevisionConflict) {
		t.Fatalf("stale project update err = %v", err)
	}
	p1.Name = "One Edited"
	p1.Root = rootB
	if err := st.UpdateProject(&p1); err != nil {
		t.Fatal(err)
	}
	if p1.Revision != 2 {
		t.Fatalf("updated project revision = %d", p1.Revision)
	}
	got, err := st.GetProject("one")
	if err != nil || got.Name != "One Edited" || got.Root != rootB || got.Revision != 2 {
		t.Fatalf("get project = %+v, %v", got, err)
	}

	// A project referenced by Worker history cannot be deleted.
	now := time.Now().UTC().Format(time.RFC3339Nano)
	rec := model.WorkerRecord{
		Worker: model.Worker{
			ID: "w1", ProjectID: "one", ProfileID: "p1", ProfileRevision: 1, Name: "w",
			ModelAlias: "m1", ModelName: "M", Brief: "b",
			Status: "idle", CreatedAt: now, UpdatedAt: now,
			ChangedPaths: []string{}, TestEvidence: []string{},
		},
		SessionID: "s", Provider: "fake", ModelID: "m1",
	}
	if _, err := st.CreateWorker(&rec); err != nil {
		t.Fatal(err)
	}
	if err := st.DeleteProject("one", nil); !errors.Is(err, ErrInUse) {
		t.Fatalf("delete in-use project err = %v", err)
	}

	// Unreferenced project deletion checks revision and persists.
	staleRev := 0
	if err := st.DeleteProject("two", &staleRev); !errors.Is(err, ErrRevisionConflict) {
		t.Fatalf("stale project delete err = %v", err)
	}
	rev1 := 1
	if err := st.DeleteProject("two", &rev1); err != nil {
		t.Fatalf("delete project two: %v", err)
	}
	if _, err := st.GetProject("two"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("deleted project still present: %v", err)
	}
	if err := st.Close(); err != nil {
		t.Fatal(err)
	}
	st2, err := Open(dir, 100, 50, 10, 10)
	if err != nil {
		t.Fatal(err)
	}
	defer st2.Close()
	persisted, err := st2.GetProject("one")
	if err != nil || persisted.Name != "One Edited" || persisted.Root != rootB || persisted.Revision != 2 {
		t.Fatalf("persisted project = %+v, %v", persisted, err)
	}
}

func TestModelsCRUDRevisionPersistenceAndDeleteInUse(t *testing.T) {
	dir := t.TempDir()
	st, err := Open(dir, 100, 50, 10, 10)
	if err != nil {
		t.Fatal(err)
	}
	m1 := config.ModelConfig{
		Alias: "m1", Name: "Model One", Provider: "acme", ModelID: "m1-pro",
		Efforts: []string{"low", "high"}, DefaultEffort: "low",
	}
	if err := st.CreateModel(&m1); err != nil {
		t.Fatal(err)
	}
	if m1.Revision != 1 {
		t.Fatalf("model revision = %d", m1.Revision)
	}
	dup := m1
	if err := st.CreateModel(&dup); !errors.Is(err, ErrExists) {
		t.Fatalf("duplicate model alias err = %v", err)
	}
	stale := m1
	stale.Revision = 0
	stale.Name = "Stale"
	if err := st.UpdateModel(&stale); !errors.Is(err, ErrRevisionConflict) {
		t.Fatalf("stale model update err = %v", err)
	}
	m1.Name = "Model One Edited"
	m1.Efforts = []string{"medium"}
	m1.DefaultEffort = "medium"
	if err := st.UpdateModel(&m1); err != nil {
		t.Fatal(err)
	}
	if m1.Revision != 2 {
		t.Fatalf("updated model revision = %d", m1.Revision)
	}
	got, err := st.GetModel("m1")
	if err != nil || got.Name != "Model One Edited" || len(got.Efforts) != 1 || got.Efforts[0] != "medium" || got.Revision != 2 {
		t.Fatalf("get model = %+v, %v", got, err)
	}
	m2 := config.ModelConfig{
		Alias: "m2", Name: "Model Two", Provider: "acme", ModelID: "m2-pro",
	}
	if err := st.CreateModel(&m2); err != nil {
		t.Fatal(err)
	}
	// A model referenced by a Profile cannot be deleted.
	profile := model.Profile{ID: "p1", Slug: "p1", Name: "P1", ModelAlias: "m1"}
	if err := st.CreateProfile(&profile); err != nil {
		t.Fatal(err)
	}
	if err := st.DeleteModel("m1", nil); !errors.Is(err, ErrInUse) {
		t.Fatalf("delete in-use model err = %v", err)
	}
	staleRev := 0
	if err := st.DeleteModel("m2", &staleRev); !errors.Is(err, ErrRevisionConflict) {
		t.Fatalf("stale model delete err = %v", err)
	}
	rev1 := 1
	if err := st.DeleteModel("m2", &rev1); err != nil {
		t.Fatalf("delete model m2: %v", err)
	}
	if _, err := st.GetModel("m2"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("deleted model still present: %v", err)
	}
	if err := st.Close(); err != nil {
		t.Fatal(err)
	}
	st2, err := Open(dir, 100, 50, 10, 10)
	if err != nil {
		t.Fatal(err)
	}
	defer st2.Close()
	persisted, err := st2.GetModel("m1")
	if err != nil || persisted.Name != "Model One Edited" || persisted.Revision != 2 || len(persisted.Efforts) != 1 {
		t.Fatalf("persisted model = %+v, %v", persisted, err)
	}
}

func TestSeedBuiltinDefaultsOneTimeAndPreservesEdits(t *testing.T) {
	dir := t.TempDir()
	st, err := Open(dir, 100, 50, 10, 10)
	if err != nil {
		t.Fatal(err)
	}
	if err := st.SeedBuiltinDefaults(); err != nil {
		t.Fatalf("seed builtins: %v", err)
	}
	models, err := st.ListModels()
	if err != nil {
		t.Fatal(err)
	}
	byAlias := map[string]config.ModelConfig{}
	for _, m := range models {
		byAlias[m.Alias] = m
	}
	ds, ok := byAlias["deepseek-v4.1-flash"]
	if !ok || ds.Name != "DeepSeek V4.1 Flash" || ds.Provider != "opencode-go" || ds.ModelID != "deepseek-v4.1-flash" ||
		len(ds.Efforts) != 3 || strings.Join(ds.Efforts, ",") != "low,high,max" || ds.DefaultEffort != "" {
		t.Fatalf("deepseek builtin = %+v ok=%v", ds, ok)
	}
	kimi, ok := byAlias["k3.1-pro"]
	if !ok || kimi.Name != "Kimi K3.1 Pro" || kimi.Provider != "kimi-code" || kimi.ModelID != "k3.1-pro" ||
		len(kimi.Efforts) != 3 || strings.Join(kimi.Efforts, ",") != "low,high,max" || kimi.DefaultEffort != "high" {
		t.Fatalf("kimi builtin = %+v ok=%v", kimi, ok)
	}

	task, err := st.GetProfile("task")
	if err != nil || task.Slug != "task" || task.Name != "General Worker" || task.ModelAlias != "deepseek-v4.1-flash" ||
		task.Effort != "" || task.Archived {
		t.Fatalf("task builtin = %+v err=%v", task, err)
	}
	if !strings.Contains(strings.ToLower(task.Prompt), "do not commit") {
		t.Fatalf("task prompt missing commit rule: %q", task.Prompt)
	}
	if strings.Contains(strings.ToLower(task.Prompt), "delegate") {
		t.Fatalf("task prompt still restricts nested delegation: %q", task.Prompt)
	}
	designer, err := st.GetProfile("designer")
	if err != nil || designer.Slug != "designer" || designer.Name != "Designer" || designer.ModelAlias != "k3.1-pro" ||
		designer.Effort != "high" || designer.Archived {
		t.Fatalf("designer builtin = %+v err=%v", designer, err)
	}
	lowerPrompt := strings.ToLower(designer.Prompt)
	for _, want := range []string{"48dp", "dark/light", "chinese/english", "empty", "loading", "error", "offline"} {
		if !strings.Contains(lowerPrompt, want) {
			t.Fatalf("designer prompt missing %q: %q", want, designer.Prompt)
		}
	}
	if strings.Contains(lowerPrompt, "delegate") {
		t.Fatalf("designer prompt still restricts nested delegation: %q", designer.Prompt)
	}

	// Later user edits and archives must survive a second seed/restart.
	task.Name = "My Task"
	task.Prompt = "Custom task prompt"
	if err := st.UpdateProfile(&task); err != nil {
		t.Fatal(err)
	}
	if _, err := st.ArchiveProfile("designer", nil); err != nil {
		t.Fatal(err)
	}
	kimi.Name = "My Kimi"
	if err := st.UpdateModel(&kimi); err != nil {
		t.Fatal(err)
	}
	if err := st.Close(); err != nil {
		t.Fatal(err)
	}

	st2, err := Open(dir, 100, 50, 10, 10)
	if err != nil {
		t.Fatal(err)
	}
	defer st2.Close()
	if err := st2.SeedBuiltinDefaults(); err != nil {
		t.Fatal(err)
	}
	task2, err := st2.GetProfile("task")
	if err != nil || task2.Name != "My Task" || task2.Prompt != "Custom task prompt" || task2.Revision != 2 {
		t.Fatalf("task edit overwritten: %+v err=%v", task2, err)
	}
	designer2, err := st2.GetProfile("designer")
	if err != nil || !designer2.Archived || designer2.Name != "Designer" {
		t.Fatalf("designer archive recreated/reset: %+v err=%v", designer2, err)
	}
	kimi2, err := st2.GetModel("k3.1-pro")
	if err != nil || kimi2.Name != "My Kimi" || kimi2.Revision != 2 {
		t.Fatalf("model edit overwritten: %+v err=%v", kimi2, err)
	}
}

func TestSeedBuiltinDefaultsSkipsExistingRows(t *testing.T) {
	st := openTestStore(t, 100)
	customModel := config.ModelConfig{
		Alias: "deepseek-v4.1-flash", Name: "Custom DeepSeek", Provider: "custom",
		ModelID: "custom-model", Efforts: []string{"low"}, DefaultEffort: "low",
	}
	if err := st.CreateModel(&customModel); err != nil {
		t.Fatal(err)
	}
	customProfile := model.Profile{
		ID: "task", Slug: "task", Name: "Custom Task", IntendedUse: "custom",
		Prompt: "custom prompt", ModelAlias: "deepseek-v4.1-flash",
	}
	if err := st.CreateProfile(&customProfile); err != nil {
		t.Fatal(err)
	}
	if err := st.SeedBuiltinDefaults(); err != nil {
		t.Fatal(err)
	}
	gotModel, err := st.GetModel("deepseek-v4.1-flash")
	if err != nil || gotModel.Name != "Custom DeepSeek" || gotModel.Provider != "custom" || gotModel.Revision != 1 {
		t.Fatalf("existing model overwritten: %+v err=%v", gotModel, err)
	}
	gotProfile, err := st.GetProfile("task")
	if err != nil || gotProfile.Name != "Custom Task" || gotProfile.Prompt != "custom prompt" || gotProfile.Revision != 1 {
		t.Fatalf("existing profile overwritten: %+v err=%v", gotProfile, err)
	}
	if _, err := st.GetModel("k3.1-pro"); err != nil {
		t.Fatalf("missing builtin model not seeded: %v", err)
	}
	if _, err := st.GetProfile("designer"); err != nil {
		t.Fatalf("missing builtin profile not seeded: %v", err)
	}
}

func TestMigrationDropsObsoletePolicyAndRoutingColumnsPreservingHistory(t *testing.T) {
	dir := t.TempDir()
	dbPath := filepath.Join(dir, "collab.db")
	db, err := sql.Open("sqlite", "file:"+filepath.ToSlash(dbPath))
	if err != nil {
		t.Fatal(err)
	}
	oldSchema := []string{
		`CREATE TABLE profiles (
			id TEXT PRIMARY KEY, slug TEXT NOT NULL UNIQUE, name TEXT NOT NULL,
			intended_use TEXT NOT NULL DEFAULT '', prompt TEXT NOT NULL DEFAULT '',
			model_alias TEXT NOT NULL, effort TEXT NOT NULL DEFAULT '',
			tool_policy TEXT NOT NULL, default_project_id TEXT NOT NULL DEFAULT '',
			revision INTEGER NOT NULL, archived INTEGER NOT NULL DEFAULT 0,
			created_at TEXT NOT NULL, updated_at TEXT NOT NULL
		)`,
		`CREATE TABLE workers (
			id TEXT PRIMARY KEY, project_id TEXT NOT NULL, profile_id TEXT NOT NULL,
			profile_revision INTEGER NOT NULL, profile_prompt TEXT NOT NULL DEFAULT '',
			name TEXT NOT NULL, model_alias TEXT NOT NULL, model_name TEXT NOT NULL,
			effort TEXT NOT NULL DEFAULT '', tool_policy TEXT NOT NULL, brief TEXT NOT NULL,
			status TEXT NOT NULL, current_activity TEXT NOT NULL DEFAULT '', turn INTEGER NOT NULL DEFAULT 0,
			created_at TEXT NOT NULL, updated_at TEXT NOT NULL, result TEXT NOT NULL DEFAULT '',
			error TEXT NOT NULL DEFAULT '', changed_paths TEXT NOT NULL DEFAULT '[]',
			test_evidence TEXT NOT NULL DEFAULT '[]', session_id TEXT NOT NULL,
			session_dir TEXT NOT NULL, model_provider TEXT NOT NULL DEFAULT '',
			model_id TEXT NOT NULL DEFAULT ''
		)`,
		`CREATE TABLE projects (
			id TEXT PRIMARY KEY, name TEXT NOT NULL COLLATE NOCASE UNIQUE, root TEXT NOT NULL,
			allow_write INTEGER NOT NULL DEFAULT 0, max_workers INTEGER NOT NULL,
			default_profile_id TEXT NOT NULL DEFAULT '', revision INTEGER NOT NULL,
			created_at TEXT NOT NULL, updated_at TEXT NOT NULL
		)`,
		`CREATE TABLE models (
			alias TEXT PRIMARY KEY, name TEXT NOT NULL, provider TEXT NOT NULL, model_id TEXT NOT NULL,
			efforts TEXT NOT NULL DEFAULT '[]', default_effort TEXT NOT NULL DEFAULT '',
			max_tool_policy TEXT NOT NULL DEFAULT 'read_only', revision INTEGER NOT NULL,
			created_at TEXT NOT NULL, updated_at TEXT NOT NULL
		)`,
		`CREATE TABLE settings (
			id INTEGER PRIMARY KEY CHECK (id = 1), name TEXT NOT NULL, public_origin TEXT NOT NULL,
			omp_path TEXT NOT NULL, limits TEXT NOT NULL, revision INTEGER NOT NULL, updated_at TEXT NOT NULL
		)`,
	}
	for _, stmt := range oldSchema {
		if _, err := db.Exec(stmt); err != nil {
			t.Fatal(err)
		}
	}
	now := time.Now().UTC().Format(time.RFC3339Nano)
	stmts := []struct {
		q    string
		args []any
	}{
		{`INSERT INTO profiles(id, slug, name, intended_use, prompt, model_alias, effort, tool_policy, default_project_id, revision, archived, created_at, updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)`,
			[]any{"p-old", "old", "Old Profile", "legacy", "Legacy prompt", "m-old", "low", "read_only", "proj-old", 3, 0, now, now}},
		{`INSERT INTO workers(id, project_id, profile_id, profile_revision, profile_prompt, name, model_alias, model_name, effort, tool_policy, brief, status, current_activity, turn, created_at, updated_at, result, error, changed_paths, test_evidence, session_id, session_dir, model_provider, model_id) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)`,
			[]any{"w-old", "proj-old", "p-old", 3, "Legacy prompt", "Old Worker", "m-old", "Old Model", "low", "read_only", "legacy brief", "idle", "", 2, now, now, "legacy result", "", `["a.txt"]`, `[]`, "sess-old", "/tmp/sess-old", "legacy", "legacy-model"}},
		{`INSERT INTO projects(id, name, root, allow_write, max_workers, default_profile_id, revision, created_at, updated_at) VALUES(?,?,?,?,?,?,?,?,?)`,
			[]any{"proj-old", "Old Project", "/tmp/old-project", 1, 4, "p-old", 2, now, now}},
		{`INSERT INTO models(alias, name, provider, model_id, efforts, default_effort, max_tool_policy, revision, created_at, updated_at) VALUES(?,?,?,?,?,?,?,?,?,?)`,
			[]any{"m-old", "Old Model", "legacy", "legacy-model", `["low","high"]`, "low", "read_write", 2, now, now}},
		{`INSERT INTO settings(id, name, public_origin, omp_path, limits, revision, updated_at) VALUES(1,?,?,?,?,?,?)`,
			[]any{"Old Settings", "http://192.168.1.20:7443", "/usr/bin/omp", `{"eventRetention":123,"abortGraceSeconds":9}`, 3, now}},
	}
	for _, ins := range stmts {
		if _, err := db.Exec(ins.q, ins.args...); err != nil {
			t.Fatal(err)
		}
	}
	if err := db.Close(); err != nil {
		t.Fatal(err)
	}

	st, err := Open(dir, 100, 50, 10, 10)
	if err != nil {
		t.Fatalf("Open/migrate old schema: %v", err)
	}
	defer st.Close()
	for _, col := range []struct{ table, column string }{
		{"profiles", "tool_policy"}, {"profiles", "default_project_id"}, {"workers", "tool_policy"},
		{"projects", "allow_write"}, {"projects", "default_profile_id"}, {"models", "max_tool_policy"},
		{"workers", "session_dir"}, {"settings", "omp_path"},
	} {
		rows, err := st.db.Query(`PRAGMA table_info(` + col.table + `)`)
		if err != nil {
			t.Fatal(err)
		}
		found := false
		for rows.Next() {
			var cid, notnull, pk int
			var name, ctype string
			var dflt sql.NullString
			if err := rows.Scan(&cid, &name, &ctype, &notnull, &dflt, &pk); err != nil {
				rows.Close()
				t.Fatal(err)
			}
			if name == col.column {
				found = true
			}
		}
		_ = rows.Close()
		if found {
			t.Fatalf("obsolete column %s.%s still present after migration", col.table, col.column)
		}
	}
	prof, err := st.GetProfile("p-old")
	if err != nil || prof.Name != "Old Profile" || prof.Prompt != "Legacy prompt" || prof.ModelAlias != "m-old" || prof.Revision != 3 {
		t.Fatalf("profile history not preserved: %+v err=%v", prof, err)
	}
	rec, err := st.GetWorker("w-old")
	if err != nil || rec.ProjectID != "proj-old" || rec.ProfilePrompt != "Legacy prompt" ||
		rec.Status != "idle" || rec.Result != "legacy result" || len(rec.ChangedPaths) != 1 ||
		rec.Provider != "legacy" || rec.ModelID != "legacy-model" {
		t.Fatalf("worker history not preserved: %+v err=%v", rec, err)
	}
	proj, err := st.GetProject("proj-old")
	if err != nil || proj.Name != "Old Project" || proj.Root != "/tmp/old-project" || proj.MaxWorkers != 4 || proj.Revision != 2 {
		t.Fatalf("project not preserved: %+v err=%v", proj, err)
	}
	mod, err := st.GetModel("m-old")
	if err != nil || mod.Name != "Old Model" || mod.Provider != "legacy" || len(mod.Efforts) != 2 || mod.Revision != 2 {
		t.Fatalf("model not preserved: %+v err=%v", mod, err)
	}
	migratedSettings, found, err := st.GetSettings()
	if err != nil || !found || migratedSettings.Name != "Old Settings" ||
		migratedSettings.Limits.EventRetention != 123 || migratedSettings.Limits.AbortGraceSeconds != 9 ||
		migratedSettings.Limits.ToolTimeoutSeconds != config.DefaultLimits().ToolTimeoutSeconds ||
		migratedSettings.Revision != 3 {
		t.Fatalf("settings not preserved/normalized: %+v found=%v err=%v", migratedSettings, found, err)
	}
}

func TestWorkerListImmutableCreationOrder(t *testing.T) {
	st := openTestStore(t, 100)
	t0 := time.Date(2026, 1, 1, 0, 0, 0, 0, time.UTC).Format(time.RFC3339Nano)
	t1 := time.Date(2026, 1, 1, 0, 0, 1, 0, time.UTC).Format(time.RFC3339Nano)
	mk := func(id, createdAt, status string) model.WorkerRecord {
		return model.WorkerRecord{
			Worker: model.Worker{
				ID: id, ProjectID: "demo", ProfileID: "p1", ProfileRevision: 1, Name: id,
				ModelAlias: "m1", ModelName: "M", Brief: "b",
				Status: status, CreatedAt: createdAt, UpdatedAt: createdAt,
				ChangedPaths: []string{}, TestEvidence: []string{},
			},
			SessionID: "sess-" + id, Provider: "fake", ModelID: "m1",
		}
	}
	// Insert out of order; tie on created_at resolves by id ASC.
	recs := []model.WorkerRecord{
		mk("w-b", t0, "queued"),
		mk("w-a", t0, "queued"),
		mk("w-c", t1, "queued"),
	}
	for i := range recs {
		if _, err := st.CreateWorker(&recs[i]); err != nil {
			t.Fatal(err)
		}
	}
	wantOrder := []string{"w-a", "w-b", "w-c"}
	checkOrder := func() {
		t.Helper()
		list, err := st.ListWorkers()
		if err != nil {
			t.Fatal(err)
		}
		if len(list) != len(wantOrder) {
			t.Fatalf("workers len = %d", len(list))
		}
		for i, id := range wantOrder {
			if list[i].ID != id {
				t.Fatalf("order[%d] = %q, want %q (list=%v)", i, list[i].ID, id, list)
			}
		}
	}
	checkOrder()

	// Status/result/activity updates must not move any worker in the list.
	recs[1].Status = "idle"
	recs[1].Result = "done"
	recs[1].CurrentActivity = ""
	if _, err := st.UpdateWorker(&recs[1]); err != nil {
		t.Fatal(err)
	}
	recs[0].Status = "failed"
	recs[0].Error = "boom"
	if _, err := st.UpdateWorker(&recs[0]); err != nil {
		t.Fatal(err)
	}
	recs[2].Status = "cancelled"
	if _, err := st.UpdateWorker(&recs[2]); err != nil {
		t.Fatal(err)
	}
	checkOrder()
	list, err := st.ListWorkers()
	if err != nil || list[0].Status != "idle" || list[1].Status != "failed" || list[2].Status != "cancelled" {
		t.Fatalf("statuses after updates = %+v, %v", list, err)
	}
}
