package store

import (
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"collab/node/internal/idgen"
	"collab/node/internal/model"

	_ "modernc.org/sqlite"
)

var (
	ErrNotFound         = errors.New("not found")
	ErrRevisionConflict = errors.New("revision conflict")
	ErrSlugConflict     = errors.New("slug conflict")
	ErrLimit            = errors.New("limit reached")
	ErrArchived         = errors.New("archived")
	ErrExists           = errors.New("already exists")
	ErrNameConflict     = errors.New("name conflict")
	ErrInUse            = errors.New("in use")
	ErrNotRunning       = errors.New("not running")
	ErrContextState     = errors.New("worker context state is inconsistent")
	ErrContextTooLarge  = errors.New("worker context exceeds persisted size limit")
)

// Store is the SQLite persistence layer. Writes are serialized through a
// single connection and mutex so state updates and events are durably ordered.
type Store struct {
	mu             sync.Mutex
	db             *sql.DB
	dataDir        string
	eventRetention int
	logRetention   int
	maxProfiles    int
	maxDevices     int
	epoch          string
	eventSink      func(model.Event)
}

// Open opens the SQLite database under dataDir, initializing only a fresh
// empty database with the current schema marker. Existing databases must
// already carry the exact current marker and schema.
func Open(dataDir string, eventRetention, logRetention, maxProfiles, maxDevices int) (*Store, error) {
	dbPath := filepath.Join(dataDir, "collab.db")
	fresh := true
	if info, err := os.Stat(dbPath); err == nil {
		if !info.Mode().IsRegular() {
			return nil, unsupportedSchema("database path is not a regular file")
		}
		if info.Size() > 0 {
			fresh = false
			if err := validateExistingSchema(dbPath); err != nil {
				return nil, err
			}
		}
	} else if !errors.Is(err, os.ErrNotExist) {
		return nil, fmt.Errorf("stat database: %w", err)
	}
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		return nil, fmt.Errorf("create data dir: %w", err)
	}
	dsn := "file:" + filepath.ToSlash(dbPath) + "?_pragma=busy_timeout(5000)&_pragma=journal_mode(WAL)&_pragma=foreign_keys(1)&_pragma=synchronous(NORMAL)"
	db, err := sql.Open("sqlite", dsn)
	if err != nil {
		return nil, fmt.Errorf("open sqlite: %w", err)
	}
	db.SetMaxOpenConns(1)
	db.SetMaxIdleConns(1)
	if err := db.Ping(); err != nil {
		db.Close()
		return nil, fmt.Errorf("ping sqlite: %w", err)
	}
	s := &Store{
		db:             db,
		dataDir:        dataDir,
		eventRetention: eventRetention,
		logRetention:   logRetention,
		maxProfiles:    maxProfiles,
		maxDevices:     maxDevices,
	}
	if err := s.ensureSchema(fresh); err != nil {
		db.Close()
		return nil, err
	}
	_ = os.Chmod(dbPath, 0o600)
	// No HTTP request can still be in flight during Store.Open. Pending
	// idempotency rows are remnants of a crash between BeginIdempotency and
	// response completion; delete only them, preserving completed responses.
	if _, err := s.RecoverPendingIdempotency(); err != nil {
		db.Close()
		return nil, fmt.Errorf("recover pending idempotency: %w", err)
	}
	var epoch string
	if err := db.QueryRow(`SELECT value FROM meta WHERE key = 'epoch'`).Scan(&epoch); err == nil {
		s.epoch = epoch
	}
	return s, nil
}

func (s *Store) Close() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.db.Close()
}

// SetEventSink registers a callback invoked with each committed event, in
// sequence order, while the write lock is held.
func (s *Store) SetEventSink(fn func(model.Event)) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.eventSink = fn
}

// StartEpoch starts a fresh event epoch and clears retained events. Snapshot
// state (profiles/workers/devices) persists across restarts.
func (s *Store) StartEpoch() (string, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	epoch := idgen.Epoch()
	tx, err := s.db.Begin()
	if err != nil {
		return "", err
	}
	defer tx.Rollback()
	if _, err := tx.Exec(`DELETE FROM events`); err != nil {
		return "", err
	}
	if _, err := tx.Exec(`INSERT INTO meta(key, value) VALUES('epoch', ?) ON CONFLICT(key) DO UPDATE SET value=excluded.value`, epoch); err != nil {
		return "", err
	}
	if _, err := tx.Exec(`INSERT INTO meta(key, value) VALUES('head_seq', '0') ON CONFLICT(key) DO UPDATE SET value='0'`); err != nil {
		return "", err
	}
	if err := tx.Commit(); err != nil {
		return "", err
	}
	s.epoch = epoch
	return epoch, nil
}

func nowUTC() string {
	return time.Now().UTC().Format(time.RFC3339Nano)
}

func nowUTCAt(t time.Time) string {
	return t.UTC().Format(time.RFC3339Nano)
}

func (s *Store) metaValueTx(tx *sql.Tx, key string) (string, error) {
	var val string
	err := tx.QueryRow(`SELECT value FROM meta WHERE key = ?`, key).Scan(&val)
	if errors.Is(err, sql.ErrNoRows) {
		return "", nil
	}
	return val, err
}

func (s *Store) headSeqTx(tx *sql.Tx) (int64, error) {
	val, err := s.metaValueTx(tx, "head_seq")
	if err != nil {
		return 0, err
	}
	var seq int64
	if val != "" {
		if _, err := fmt.Sscanf(val, "%d", &seq); err != nil {
			return 0, err
		}
	}
	return seq, nil
}

func marshalData(data any) ([]byte, error) {
	if raw, ok := data.(json.RawMessage); ok {
		if len(raw) == 0 {
			return []byte("null"), nil
		}
		return raw, nil
	}
	if b, ok := data.([]byte); ok {
		return b, nil
	}
	return json.Marshal(data)
}

func (s *Store) appendEventTx(tx *sql.Tx, eventType, workerID string, data any) (model.Event, error) {
	head, err := s.headSeqTx(tx)
	if err != nil {
		return model.Event{}, err
	}
	seq := head + 1
	raw, err := marshalData(data)
	if err != nil {
		return model.Event{}, err
	}
	occurred := nowUTC()
	if _, err := tx.Exec(`INSERT INTO events(seq, epoch, type, worker_id, occurred_at, data) VALUES(?,?,?,?,?,?)`,
		seq, s.epoch, eventType, workerID, occurred, string(raw)); err != nil {
		return model.Event{}, err
	}
	if _, err := tx.Exec(`INSERT INTO meta(key, value) VALUES('head_seq', ?) ON CONFLICT(key) DO UPDATE SET value=excluded.value`, fmt.Sprintf("%d", seq)); err != nil {
		return model.Event{}, err
	}
	if s.eventRetention > 0 && seq > int64(s.eventRetention) {
		if _, err := tx.Exec(`DELETE FROM events WHERE seq <= ?`, seq-int64(s.eventRetention)); err != nil {
			return model.Event{}, err
		}
	}
	return model.Event{
		Epoch:      s.epoch,
		Seq:        seq,
		Type:       eventType,
		WorkerID:   workerID,
		OccurredAt: occurred,
		Data:       append(json.RawMessage(nil), raw...),
	}, nil
}

func (s *Store) emit(ev model.Event) {
	if s.eventSink != nil {
		s.eventSink(ev)
	}
}

// EmitEvent persists a standalone event and broadcasts it.
func (s *Store) EmitEvent(eventType, workerID string, data any) (model.Event, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	tx, err := s.db.Begin()
	if err != nil {
		return model.Event{}, err
	}
	defer tx.Rollback()
	ev, err := s.appendEventTx(tx, eventType, workerID, data)
	if err != nil {
		return model.Event{}, err
	}
	if err := tx.Commit(); err != nil {
		return model.Event{}, err
	}
	s.emit(ev)
	return ev, nil
}

// EventBatch is a consistent view of events and (on reset) snapshot state.
type EventBatch struct {
	Epoch     string
	HeadSeq   int64
	OldestSeq int64
	Reset     bool
	Events    []model.Event
	Profiles  []model.Profile
	Workers   []model.Worker
}

// ReadEvents reads replay events or signals that a snapshot reset is needed.
// When reset is true, Profiles and Workers are populated for the snapshot.
func (s *Store) ReadEvents(after int64, epoch string, hasAfter, hasEpoch bool, limit int) (EventBatch, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	batch := EventBatch{Epoch: s.epoch, Events: []model.Event{}}
	var headVal string
	if err := s.db.QueryRow(`SELECT COALESCE((SELECT value FROM meta WHERE key='head_seq'), '0')`).Scan(&headVal); err != nil {
		return batch, err
	}
	var head int64
	if _, err := fmt.Sscanf(headVal, "%d", &head); err != nil {
		return batch, err
	}
	batch.HeadSeq = head
	oldest := head + 1
	var minSeq sql.NullInt64
	if err := s.db.QueryRow(`SELECT MIN(seq) FROM events`).Scan(&minSeq); err != nil {
		return batch, err
	}
	if minSeq.Valid {
		oldest = minSeq.Int64
	}
	batch.OldestSeq = oldest
	reset := !hasAfter || !hasEpoch || epoch != s.epoch || after < 0 || after > head
	if !reset && oldest <= head && after < oldest-1 {
		reset = true
	}
	batch.Reset = reset
	if reset {
		profiles, err := s.listProfilesLocked()
		if err != nil {
			return batch, err
		}
		workers, err := s.listWorkersLocked()
		if err != nil {
			return batch, err
		}
		batch.Profiles = profiles
		batch.Workers = workers
		return batch, nil
	}
	query := `SELECT seq, epoch, type, worker_id, occurred_at, data FROM events WHERE seq > ? ORDER BY seq ASC`
	args := []any{after}
	if limit > 0 {
		query += ` LIMIT ?`
		args = append(args, limit)
	}
	rows, err := s.db.Query(query, args...)
	if err != nil {
		return batch, err
	}
	defer rows.Close()
	for rows.Next() {
		var ev model.Event
		var data string
		if err := rows.Scan(&ev.Seq, &ev.Epoch, &ev.Type, &ev.WorkerID, &ev.OccurredAt, &data); err != nil {
			return batch, err
		}
		ev.Data = json.RawMessage(data)
		batch.Events = append(batch.Events, ev)
	}
	if err := rows.Err(); err != nil {
		return batch, err
	}
	return batch, nil
}

// BeginIdempotency checks for an existing request record or inserts a pending
// one. It returns the existing record (true) when the requestId was seen before.
func (s *Store) BeginIdempotency(requestID, action, hash string) (model.IdempotencyRecord, bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	rec, err := s.getIdempotencyLocked(requestID)
	if err == nil {
		return rec, true, nil
	}
	if !errors.Is(err, ErrNotFound) {
		return model.IdempotencyRecord{}, false, err
	}
	now := nowUTC()
	if _, err := s.db.Exec(`INSERT INTO idempotency(request_id, action, request_hash, status_code, response, created_at) VALUES(?,?,?,0,'',?)`, requestID, action, hash, now); err != nil {
		return model.IdempotencyRecord{}, false, err
	}
	return model.IdempotencyRecord{RequestID: requestID, Action: action, RequestHash: hash}, false, nil
}

func (s *Store) getIdempotencyLocked(requestID string) (model.IdempotencyRecord, error) {
	var rec model.IdempotencyRecord
	var status int
	var response string
	err := s.db.QueryRow(`SELECT request_id, action, request_hash, status_code, response FROM idempotency WHERE request_id = ?`, requestID).
		Scan(&rec.RequestID, &rec.Action, &rec.RequestHash, &status, &response)
	if errors.Is(err, sql.ErrNoRows) {
		return rec, ErrNotFound
	}
	if err != nil {
		return rec, err
	}
	rec.StatusCode = status
	rec.Response = []byte(response)
	rec.Completed = status != 0
	return rec, nil
}

// GetIdempotency fetches a request record.
func (s *Store) GetIdempotency(requestID string) (model.IdempotencyRecord, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.getIdempotencyLocked(requestID)
}

func completeIdempotencyTx(tx *sql.Tx, requestID string, status int, response []byte) error {
	res, err := tx.Exec(`UPDATE idempotency SET status_code = ?, response = ?, completed_at = ? WHERE request_id = ?`,
		status, string(response), nowUTC(), requestID)
	if err != nil {
		return err
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return ErrNotFound
	}
	return nil
}

// CompleteIdempotency stores the final HTTP status and JSON response.
func (s *Store) CompleteIdempotency(requestID string, status int, response []byte) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := nowUTC()
	res, err := s.db.Exec(`UPDATE idempotency SET status_code = ?, response = ?, completed_at = ? WHERE request_id = ?`, status, string(response), now, requestID)
	if err != nil {
		return err
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return ErrNotFound
	}
	return nil
}

// RecoverPendingIdempotency deletes unfinished (status_code=0) request records
// on startup before serving. Completed responses remain replayable.
func (s *Store) RecoverPendingIdempotency() (int64, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	res, err := s.db.Exec(`DELETE FROM idempotency WHERE status_code = 0`)
	if err != nil {
		return 0, err
	}
	return res.RowsAffected()
}

// DeleteIdempotency removes a pending record (used when creation fails before
// any side effect was committed).
func (s *Store) DeleteIdempotency(requestID string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	_, err := s.db.Exec(`DELETE FROM idempotency WHERE request_id = ?`, requestID)
	return err
}

// AddLog stores a redacted log line and prunes old entries.
func (s *Store) AddLog(level, source, message string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := nowUTC()
	if _, err := s.db.Exec(`INSERT INTO logs(ts, level, source, message) VALUES(?,?,?,?)`, now, level, source, message); err != nil {
		return
	}
	if s.logRetention > 0 {
		_, _ = s.db.Exec(`DELETE FROM logs WHERE id <= (SELECT MAX(id) FROM logs) - ?`, s.logRetention)
	}
}

// ListLogs returns up to limit recent logs in descending (newest-first) order.
func (s *Store) ListLogs(limit int) ([]model.LogEntry, error) {
	if limit <= 0 || limit > 2000 {
		limit = 200
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	rows, err := s.db.Query(`SELECT id, ts, level, source, message FROM logs ORDER BY id DESC LIMIT ?`, limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := make([]model.LogEntry, 0, limit)
	for rows.Next() {
		var e model.LogEntry
		if err := rows.Scan(&e.ID, &e.Ts, &e.Level, &e.Source, &e.Message); err != nil {
			return nil, err
		}
		out = append(out, e)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	return out, nil
}

func isUniqueConstraint(err error, needle string) bool {
	return err != nil && strings.Contains(err.Error(), needle)
}
