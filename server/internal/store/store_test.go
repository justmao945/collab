package store

import (
	"errors"
	"testing"
	"time"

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
		Prompt: "Be careful", ModelAlias: "m1", Effort: "low", ToolPolicy: "read_only", DefaultProjectID: "demo",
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

func TestEventsReplayRetentionGapAndEpoch(t *testing.T) {
	st := openTestStore(t, 3)
	epoch, err := st.StartEpoch()
	if err != nil {
		t.Fatal(err)
	}
	var sink []model.Event
	st.SetEventSink(func(ev model.Event) { sink = append(sink, ev) })
	p := model.Profile{ID: "p1", Slug: "p1", Name: "P1", ModelAlias: "m1", ToolPolicy: "read_only"}
	if err := st.CreateProfile(&p); err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC().Format(time.RFC3339Nano)
	rec := model.WorkerRecord{
		Worker: model.Worker{
			ID: "w1", ProjectID: "demo", ProfileID: "p1", ProfileRevision: 1, Name: "w", ModelAlias: "m1",
			ModelName: "M", ToolPolicy: "read_only", Brief: "b", Status: "queued", CreatedAt: now, UpdatedAt: now,
			ChangedPaths: []string{}, TestEvidence: []string{},
		},
		SessionID: "session-1", SessionDir: "/tmp/s1", Provider: "fake", ModelID: "m1",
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

func TestWorkerReconcileAndSteers(t *testing.T) {
	st := openTestStore(t, 100)
	now := time.Now().UTC().Format(time.RFC3339Nano)
	rec := model.WorkerRecord{
		Worker: model.Worker{
			ID: "w1", ProjectID: "demo", ProfileID: "p1", ProfileRevision: 1, Name: "w", ModelAlias: "m1",
			ModelName: "M", ToolPolicy: "read_only", Brief: "b", Status: "running", CreatedAt: now, UpdatedAt: now,
			ChangedPaths: []string{}, TestEvidence: []string{},
		},
		SessionID: "sess", SessionDir: "/tmp/sess", Provider: "fake", ModelID: "m1",
	}
	if _, err := st.CreateWorker(&rec); err != nil {
		t.Fatal(err)
	}
	active, err := st.CountActiveWorkers("demo")
	if err != nil || active != 1 {
		t.Fatalf("active=%d err=%v", active, err)
	}
	changed, err := st.ReconcileWorkers(time.Now())
	if err != nil || len(changed) != 1 || changed[0].Status != "interrupted" || changed[0].Error == "" {
		t.Fatalf("reconcile = %+v, %v", changed, err)
	}
	active, _ = st.CountActiveWorkers("demo")
	if active != 0 {
		t.Fatalf("active after reconcile = %d", active)
	}
	if err := st.AddWorkerSteer("s1", "w1", "fix tests"); err != nil {
		t.Fatal(err)
	}
	pending, err := st.ListPendingSteers("w1")
	if err != nil || len(pending) != 1 || pending[0].AppliedAt != "" {
		t.Fatalf("pending = %+v, %v", pending, err)
	}
	applied, err := st.MarkWorkerSteerApplied("s1")
	if err != nil || applied.AppliedAt == "" || applied.Message != "fix tests" {
		t.Fatalf("applied = %+v, %v", applied, err)
	}
	all, err := st.ListWorkerSteers("w1")
	if err != nil || len(all) != 1 || all[0].AppliedAt == "" {
		t.Fatalf("all = %+v, %v", all, err)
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
	p := model.Profile{ID: "p1", Slug: "p1", Name: "P1", ModelAlias: "m1", ToolPolicy: "read_only"}
	if err := st.CreateProfile(&p); err != nil {
		t.Fatal(err)
	}
	p2 := model.Profile{ID: "p2", Slug: "p2", Name: "P2", ModelAlias: "m1", ToolPolicy: "read_only"}
	if err := st.CreateProfile(&p2); !errors.Is(err, ErrLimit) {
		t.Fatalf("profile limit err = %v", err)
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
				ModelAlias: "m1", ModelName: "M", ToolPolicy: "read_only", Brief: "b",
				Status: status, CreatedAt: createdAt, UpdatedAt: createdAt,
				ChangedPaths: []string{}, TestEvidence: []string{},
			},
			SessionID: "sess-" + id, SessionDir: "/tmp/" + id, Provider: "fake", ModelID: "m1",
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
