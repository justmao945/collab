package store

import (
	"database/sql"
	"fmt"
	"path/filepath"
)

// currentSchemaVersion is the exact PRAGMA user_version marker for the current
// schema. Existing databases without this exact marker are rejected unsupported.
const currentSchemaVersion = 3

func unsupportedSchema(format string, args ...any) error {
	return fmt.Errorf("unsupported database schema (start with a fresh dataDir): "+format, args...)
}

// validateExistingSchema checks the current-version marker and current schema
// through a read-only connection before Open applies PRAGMAs, creates tables,
// or otherwise writes anything to an existing database.
func validateExistingSchema(dbPath string) error {
	// immutable=1 keeps SQLite from creating -shm/-wal sidecars while reading
	// an existing database whose header persisted WAL journal mode. Fresh
	// initialization checkpoints the marker and schema into the main file first,
	// so validation does not need the WAL; normal Open still opens WAL read-write
	// and recovers any crash-left frames.
	dsn := "file:" + filepath.ToSlash(dbPath) + "?mode=ro&immutable=1&_pragma=busy_timeout(5000)"
	db, err := sql.Open("sqlite", dsn)
	if err != nil {
		return unsupportedSchema("open read-only: %v", err)
	}
	defer db.Close()
	db.SetMaxOpenConns(1)
	db.SetMaxIdleConns(1)
	if err := db.Ping(); err != nil {
		return unsupportedSchema("open read-only: %v", err)
	}
	var version int
	if err := db.QueryRow(`PRAGMA user_version`).Scan(&version); err != nil {
		return unsupportedSchema("read schema version: %v", err)
	}
	if version != currentSchemaVersion {
		return unsupportedSchema("schema version %d is not current version %d", version, currentSchemaVersion)
	}
	for _, probe := range schemaProbes {
		rows, err := db.Query(probe)
		if err != nil {
			return unsupportedSchema("verify schema: %v", err)
		}
		if err := rows.Close(); err != nil {
			return unsupportedSchema("verify schema: %v", err)
		}
	}
	return nil
}

var schemaStatements = []string{
	`CREATE TABLE IF NOT EXISTS meta (
			key TEXT PRIMARY KEY,
			value TEXT NOT NULL
		)`,
	`CREATE TABLE IF NOT EXISTS devices (
			id TEXT PRIMARY KEY,
			name TEXT NOT NULL,
			token_hash TEXT NOT NULL UNIQUE,
			created_at TEXT NOT NULL,
			last_seen_at TEXT NOT NULL,
			revoked_at TEXT NOT NULL DEFAULT ''
		)`,
	`CREATE TABLE IF NOT EXISTS profiles (
			id TEXT PRIMARY KEY,
			slug TEXT NOT NULL UNIQUE,
			name TEXT NOT NULL,
			intended_use TEXT NOT NULL DEFAULT '',
			prompt TEXT NOT NULL DEFAULT '',
			model_alias TEXT NOT NULL,
			effort TEXT NOT NULL DEFAULT '',
			revision INTEGER NOT NULL,
			archived INTEGER NOT NULL DEFAULT 0,
			created_at TEXT NOT NULL,
			updated_at TEXT NOT NULL
		)`,
	`CREATE TABLE IF NOT EXISTS workers (
			id TEXT PRIMARY KEY,
			project_id TEXT NOT NULL,
			profile_id TEXT NOT NULL,
			profile_revision INTEGER NOT NULL,
			profile_prompt TEXT NOT NULL DEFAULT '',
			name TEXT NOT NULL,
			model_alias TEXT NOT NULL,
			model_name TEXT NOT NULL,
			effort TEXT NOT NULL DEFAULT '',
			brief TEXT NOT NULL,
			status TEXT NOT NULL,
			current_activity TEXT NOT NULL DEFAULT '',
			turn INTEGER NOT NULL DEFAULT 0,
			created_at TEXT NOT NULL,
			updated_at TEXT NOT NULL,
			result TEXT NOT NULL DEFAULT '',
			error TEXT NOT NULL DEFAULT '',
			changed_paths TEXT NOT NULL DEFAULT '[]',
			test_evidence TEXT NOT NULL DEFAULT '[]',
			session_id TEXT NOT NULL,
			model_provider TEXT NOT NULL DEFAULT '',
			model_id TEXT NOT NULL DEFAULT '',
			context_window INTEGER NOT NULL DEFAULT 0,
			started_at TEXT NOT NULL DEFAULT '',
			finished_at TEXT NOT NULL DEFAULT '',
			usage_json TEXT NOT NULL DEFAULT '{}'
		)`,
	`CREATE TABLE IF NOT EXISTS worker_contexts (
			worker_id TEXT PRIMARY KEY,
			last_prompt_tokens INTEGER NOT NULL DEFAULT 0,
			awaiting_model INTEGER NOT NULL DEFAULT 0 CHECK (awaiting_model IN (0, 1)),
			updated_at TEXT NOT NULL
		)`,
	`CREATE TABLE IF NOT EXISTS worker_messages (
			worker_id TEXT NOT NULL,
			ordinal INTEGER NOT NULL,
			message_json TEXT NOT NULL,
			created_at TEXT NOT NULL,
			PRIMARY KEY (worker_id, ordinal)
		)`,
	`CREATE TABLE IF NOT EXISTS worker_tool_calls (
			worker_id TEXT NOT NULL,
			assistant_ordinal INTEGER NOT NULL,
			call_index INTEGER NOT NULL,
			call_id TEXT NOT NULL,
			tool_name TEXT NOT NULL,
			state TEXT NOT NULL CHECK (state IN ('pending','running','done','unknown')),
			result_ordinal INTEGER NOT NULL DEFAULT -1,
			started_at TEXT NOT NULL DEFAULT '',
			completed_at TEXT NOT NULL DEFAULT '',
			error TEXT NOT NULL DEFAULT '',
			PRIMARY KEY (worker_id, assistant_ordinal, call_index)
		)`,
	`CREATE INDEX IF NOT EXISTS idx_worker_tool_calls_state ON worker_tool_calls(worker_id, state)`,
	`CREATE TABLE IF NOT EXISTS events (
			seq INTEGER PRIMARY KEY,
			epoch TEXT NOT NULL,
			type TEXT NOT NULL,
			worker_id TEXT NOT NULL DEFAULT '',
			occurred_at TEXT NOT NULL,
			data TEXT NOT NULL
		)`,
	`CREATE INDEX IF NOT EXISTS idx_events_epoch ON events(epoch)`,
	`CREATE TABLE IF NOT EXISTS idempotency (
			request_id TEXT PRIMARY KEY,
			action TEXT NOT NULL,
			request_hash TEXT NOT NULL,
			status_code INTEGER NOT NULL DEFAULT 0,
			response TEXT NOT NULL DEFAULT '',
			created_at TEXT NOT NULL,
			completed_at TEXT NOT NULL DEFAULT ''
		)`,
	`CREATE TABLE IF NOT EXISTS worker_steers (
			request_id TEXT PRIMARY KEY,
			worker_id TEXT NOT NULL,
			message TEXT NOT NULL,
			accepted_at TEXT NOT NULL,
			applied_at TEXT NOT NULL DEFAULT ''
		)`,
	`CREATE INDEX IF NOT EXISTS idx_worker_steers_worker ON worker_steers(worker_id)`,
	`CREATE TABLE IF NOT EXISTS logs (
			id INTEGER PRIMARY KEY AUTOINCREMENT,
			ts TEXT NOT NULL,
			level TEXT NOT NULL,
			source TEXT NOT NULL,
			message TEXT NOT NULL
		)`,
	`CREATE INDEX IF NOT EXISTS idx_workers_project_status ON workers(project_id, status)`,
	`CREATE TABLE IF NOT EXISTS settings (
			id INTEGER PRIMARY KEY CHECK (id = 1),
			name TEXT NOT NULL,
			public_origin TEXT NOT NULL,
			limits TEXT NOT NULL,
			revision INTEGER NOT NULL,
			updated_at TEXT NOT NULL
		)`,
	`CREATE TABLE IF NOT EXISTS projects (
			id TEXT PRIMARY KEY,
			name TEXT NOT NULL COLLATE NOCASE UNIQUE,
			root TEXT NOT NULL,
			max_workers INTEGER NOT NULL,
			revision INTEGER NOT NULL,
			created_at TEXT NOT NULL,
			updated_at TEXT NOT NULL
		)`,
	`CREATE TABLE IF NOT EXISTS models (
			alias TEXT PRIMARY KEY,
			name TEXT NOT NULL,
			provider TEXT NOT NULL,
			model_id TEXT NOT NULL,
			efforts TEXT NOT NULL DEFAULT '[]',
			default_effort TEXT NOT NULL DEFAULT '',
			revision INTEGER NOT NULL,
			created_at TEXT NOT NULL,
			updated_at TEXT NOT NULL
		)`,
	// Provider API keys are encrypted at rest with AES-GCM using the
	// separate dataDir/credentials.key runtime secret. Backing up or
	// copying collab.db requires credentials.key alongside it to restore
	// credentials; without the matching key, saved keys cannot be decrypted.
	`CREATE TABLE IF NOT EXISTS provider_credentials (
		provider_id TEXT PRIMARY KEY,
		nonce BLOB NOT NULL,
		ciphertext BLOB NOT NULL,
		updated_at TEXT NOT NULL
	)`,
}

var schemaProbes = []string{
	`SELECT key, value FROM meta LIMIT 0`,
	`SELECT id, name, token_hash, created_at, last_seen_at, revoked_at FROM devices LIMIT 0`,
	`SELECT id, slug, name, intended_use, prompt, model_alias, effort, revision, archived, created_at, updated_at FROM profiles LIMIT 0`,
	`SELECT id, project_id, profile_id, profile_revision, profile_prompt, name, model_alias, model_name, effort, brief, status, current_activity, turn, created_at, updated_at, result, error, changed_paths, test_evidence, session_id, model_provider, model_id, context_window, started_at, finished_at, usage_json FROM workers LIMIT 0`,
	`SELECT worker_id, last_prompt_tokens, awaiting_model, updated_at FROM worker_contexts LIMIT 0`,
	`SELECT worker_id, ordinal, message_json, created_at FROM worker_messages LIMIT 0`,
	`SELECT worker_id, assistant_ordinal, call_index, call_id, tool_name, state, result_ordinal, started_at, completed_at, error FROM worker_tool_calls LIMIT 0`,
	`SELECT seq, epoch, type, worker_id, occurred_at, data FROM events LIMIT 0`,
	`SELECT request_id, action, request_hash, status_code, response, created_at, completed_at FROM idempotency LIMIT 0`,
	`SELECT request_id, worker_id, message, accepted_at, applied_at FROM worker_steers LIMIT 0`,
	`SELECT id, ts, level, source, message FROM logs LIMIT 0`,
	`SELECT id, name, public_origin, limits, revision, updated_at FROM settings LIMIT 0`,
	`SELECT id, name, root, max_workers, revision, created_at, updated_at FROM projects LIMIT 0`,
	`SELECT alias, name, provider, model_id, efforts, default_effort, revision, created_at, updated_at FROM models LIMIT 0`,
	`SELECT provider_id, nonce, ciphertext, updated_at FROM provider_credentials LIMIT 0`,
}

func (s *Store) ensureSchema(fresh bool) error {
	if fresh {
		tx, err := s.db.Begin()
		if err != nil {
			return fmt.Errorf("schema: %w", err)
		}
		defer tx.Rollback()
		for _, stmt := range schemaStatements {
			if _, err := tx.Exec(stmt); err != nil {
				return fmt.Errorf("schema: %w", err)
			}
		}
		if _, err := tx.Exec(fmt.Sprintf("PRAGMA user_version = %d", currentSchemaVersion)); err != nil {
			return fmt.Errorf("schema: mark current version: %w", err)
		}
		if err := tx.Commit(); err != nil {
			return fmt.Errorf("schema: commit: %w", err)
		}
		if _, err := s.db.Exec(`PRAGMA wal_checkpoint(TRUNCATE)`); err != nil {
			return fmt.Errorf("schema: checkpoint fresh database: %w", err)
		}
	}
	// Only the current schema is supported. Older databases are rejected by the
	// read-only marker/schema validation before any CREATE/write; never migrate
	// or backfill them.
	for _, probe := range schemaProbes {
		rows, err := s.db.Query(probe)
		if err != nil {
			return unsupportedSchema("verify schema: %v", err)
		}
		if err := rows.Close(); err != nil {
			return err
		}
	}
	var version int
	if err := s.db.QueryRow(`PRAGMA user_version`).Scan(&version); err != nil {
		return unsupportedSchema("read schema version: %v", err)
	}
	if version != currentSchemaVersion {
		return unsupportedSchema("schema version %d is not current version %d", version, currentSchemaVersion)
	}
	return nil
}
