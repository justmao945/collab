package store

import (
	"bytes"
	"database/sql"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"testing"
)

func createRawDatabase(t *testing.T, dir string, statements []string, userVersion int) string {
	t.Helper()
	path := filepath.Join(dir, "collab.db")
	db, err := sql.Open("sqlite", "file:"+filepath.ToSlash(path))
	if err != nil {
		t.Fatal(err)
	}
	for _, stmt := range statements {
		if _, err := db.Exec(stmt); err != nil {
			_ = db.Close()
			t.Fatalf("create raw schema statement: %v", err)
		}
	}
	if userVersion != 0 {
		if _, err := db.Exec(fmt.Sprintf("PRAGMA user_version = %d", userVersion)); err != nil {
			_ = db.Close()
			t.Fatal(err)
		}
	}
	if err := db.Close(); err != nil {
		t.Fatal(err)
	}
	return path
}

func readRawUserVersion(t *testing.T, path string) int {
	t.Helper()
	db, err := sql.Open("sqlite", "file:"+filepath.ToSlash(path)+"?mode=ro")
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	var version int
	if err := db.QueryRow(`PRAGMA user_version`).Scan(&version); err != nil {
		t.Fatal(err)
	}
	return version
}

func rawTableExists(t *testing.T, path, table string) bool {
	t.Helper()
	db, err := sql.Open("sqlite", "file:"+filepath.ToSlash(path)+"?mode=ro")
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	var count int
	if err := db.QueryRow(`SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?`, table).Scan(&count); err != nil {
		t.Fatal(err)
	}
	return count > 0
}

func rawColumnNames(t *testing.T, path, table string) map[string]bool {
	t.Helper()
	db, err := sql.Open("sqlite", "file:"+filepath.ToSlash(path)+"?mode=ro")
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	rows, err := db.Query(`PRAGMA table_info(` + table + `)`)
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	cols := map[string]bool{}
	for rows.Next() {
		var cid, notNull, pk int
		var name, typ string
		var dflt any
		if err := rows.Scan(&cid, &name, &typ, &notNull, &dflt, &pk); err != nil {
			t.Fatal(err)
		}
		cols[name] = true
	}
	if err := rows.Err(); err != nil {
		t.Fatal(err)
	}
	return cols
}

func directoryEntryNames(t *testing.T, dir string) []string {
	t.Helper()
	entries, err := os.ReadDir(dir)
	if err != nil {
		t.Fatal(err)
	}
	names := make([]string, 0, len(entries))
	for _, entry := range entries {
		names = append(names, entry.Name())
	}
	sort.Strings(names)
	return names
}

func assertRejectedOpenDidNotModifyDatabase(t *testing.T, dir, path string, beforeBytes []byte, beforeEntries []string) {
	t.Helper()
	afterBytes, err := os.ReadFile(path)
	if err != nil {
		t.Fatalf("read rejected database after Open: %v", err)
	}
	if !bytes.Equal(beforeBytes, afterBytes) {
		t.Fatal("rejected Open modified database bytes")
	}
	afterEntries := directoryEntryNames(t, dir)
	if strings.Join(afterEntries, "\n") != strings.Join(beforeEntries, "\n") {
		t.Fatalf("rejected Open modified data directory entries: before=%v after=%v", beforeEntries, afterEntries)
	}
}

func TestFreshDatabaseInitializesWithCurrentVersionMarker(t *testing.T) {
	dir := t.TempDir()
	st, err := Open(dir, 100, 50, 10, 10)
	if err != nil {
		t.Fatal(err)
	}
	if err := st.Close(); err != nil {
		t.Fatal(err)
	}
	dbPath := filepath.Join(dir, "collab.db")
	if got := readRawUserVersion(t, dbPath); got != currentSchemaVersion {
		t.Fatalf("fresh user_version = %d, want %d", got, currentSchemaVersion)
	}
	for _, table := range []string{
		"meta", "devices", "profiles", "workers", "events", "idempotency",
		"worker_steers", "logs", "settings", "projects", "models", "provider_credentials",
		"worker_contexts", "worker_messages", "worker_tool_calls",
	} {
		if !rawTableExists(t, dbPath, table) {
			t.Fatalf("fresh database missing table %q", table)
		}
	}
	// The current marker and schema reopen through the normal current-only path.
	st2, err := Open(dir, 100, 50, 10, 10)
	if err != nil {
		t.Fatalf("reopen current database: %v", err)
	}
	if err := st2.Close(); err != nil {
		t.Fatal(err)
	}

	// A zero-byte file is also a fresh empty database.
	emptyDir := t.TempDir()
	emptyPath := filepath.Join(emptyDir, "collab.db")
	if err := os.WriteFile(emptyPath, nil, 0o600); err != nil {
		t.Fatal(err)
	}
	st3, err := Open(emptyDir, 100, 50, 10, 10)
	if err != nil {
		t.Fatalf("open empty database file: %v", err)
	}
	if err := st3.Close(); err != nil {
		t.Fatal(err)
	}
	if got := readRawUserVersion(t, emptyPath); got != currentSchemaVersion {
		t.Fatalf("empty database marker = %d, want %d", got, currentSchemaVersion)
	}
}

func TestExistingDatabaseWithoutCurrentMarkerIsRejectedNonDestructively(t *testing.T) {
	t.Run("old database missing provider_credentials and with legacy columns", func(t *testing.T) {
		dir := t.TempDir()
		path := createRawDatabase(t, dir, []string{
			`CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)`,
			`INSERT INTO meta(key, value) VALUES('builtin_defaults_v1', '1')`,
			`CREATE TABLE profiles (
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
				updated_at TEXT NOT NULL,
				tool_policy TEXT NOT NULL DEFAULT '{}'
			)`,
			`CREATE TABLE projects (
				id TEXT PRIMARY KEY,
				name TEXT NOT NULL,
				root TEXT NOT NULL,
				max_workers INTEGER NOT NULL,
				revision INTEGER NOT NULL,
				created_at TEXT NOT NULL,
				updated_at TEXT NOT NULL,
				allow_write INTEGER NOT NULL DEFAULT 0
			)`,
			`CREATE TABLE models (
				alias TEXT PRIMARY KEY,
				name TEXT NOT NULL,
				provider TEXT NOT NULL,
				model_id TEXT NOT NULL,
				efforts TEXT NOT NULL DEFAULT '[]',
				default_effort TEXT NOT NULL DEFAULT '',
				revision INTEGER NOT NULL,
				created_at TEXT NOT NULL,
				updated_at TEXT NOT NULL,
				max_tool_policy TEXT NOT NULL DEFAULT ''
			)`,
		}, 0)
		beforeBytes, err := os.ReadFile(path)
		if err != nil {
			t.Fatal(err)
		}
		beforeEntries := directoryEntryNames(t, dir)
		if _, err := Open(dir, 100, 50, 10, 10); err == nil || !strings.Contains(err.Error(), "unsupported database schema") {
			t.Fatalf("old database without marker Open err = %v", err)
		}
		assertRejectedOpenDidNotModifyDatabase(t, dir, path, beforeBytes, beforeEntries)
		if got := readRawUserVersion(t, path); got != 0 {
			t.Fatalf("old database user_version changed to %d", got)
		}
		if rawTableExists(t, path, "provider_credentials") {
			t.Fatal("rejected old database gained a provider_credentials table")
		}
		if !rawColumnNames(t, path, "profiles")["tool_policy"] ||
			!rawColumnNames(t, path, "projects")["allow_write"] ||
			!rawColumnNames(t, path, "models")["max_tool_policy"] {
			t.Fatal("rejected old database lost legacy columns")
		}
	})

	t.Run("old WAL-mode database without marker", func(t *testing.T) {
		dir := t.TempDir()
		path := createRawDatabase(t, dir, []string{
			`PRAGMA journal_mode=WAL`,
			`CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)`,
			`INSERT INTO meta(key, value) VALUES('legacy', '1')`,
		}, 0)
		beforeBytes, err := os.ReadFile(path)
		if err != nil {
			t.Fatal(err)
		}
		beforeEntries := directoryEntryNames(t, dir)
		if _, err := Open(dir, 100, 50, 10, 10); err == nil || !strings.Contains(err.Error(), "unsupported database schema") {
			t.Fatalf("old WAL database Open err = %v", err)
		}
		assertRejectedOpenDidNotModifyDatabase(t, dir, path, beforeBytes, beforeEntries)
		if got := readRawUserVersion(t, path); got != 0 {
			t.Fatalf("old WAL database user_version changed to %d", got)
		}
	})

	t.Run("matching current columns and legacy extra columns without marker", func(t *testing.T) {
		dir := t.TempDir()
		statements := append([]string{}, schemaStatements...)
		statements = append(statements,
			`ALTER TABLE profiles ADD COLUMN tool_policy TEXT NOT NULL DEFAULT '{}'`,
			`ALTER TABLE models ADD COLUMN max_tool_policy TEXT NOT NULL DEFAULT ''`,
		)
		path := createRawDatabase(t, dir, statements, 0)
		beforeBytes, err := os.ReadFile(path)
		if err != nil {
			t.Fatal(err)
		}
		beforeEntries := directoryEntryNames(t, dir)
		if _, err := Open(dir, 100, 50, 10, 10); err == nil || !strings.Contains(err.Error(), "unsupported database schema") {
			t.Fatalf("unmarked matching-column database Open err = %v", err)
		}
		assertRejectedOpenDidNotModifyDatabase(t, dir, path, beforeBytes, beforeEntries)
		if got := readRawUserVersion(t, path); got != 0 {
			t.Fatalf("unmarked database user_version changed to %d", got)
		}
		if !rawColumnNames(t, path, "profiles")["tool_policy"] || !rawColumnNames(t, path, "models")["max_tool_policy"] {
			t.Fatal("rejected unmarked database lost legacy columns")
		}
	})

	t.Run("different schema version marker", func(t *testing.T) {
		dir := t.TempDir()
		path := createRawDatabase(t, dir, schemaStatements, currentSchemaVersion+1)
		beforeBytes, err := os.ReadFile(path)
		if err != nil {
			t.Fatal(err)
		}
		beforeEntries := directoryEntryNames(t, dir)
		_, err = Open(dir, 100, 50, 10, 10)
		if err == nil || !strings.Contains(err.Error(), "unsupported database schema") {
			t.Fatalf("different-version Open err = %v", err)
		}
		assertRejectedOpenDidNotModifyDatabase(t, dir, path, beforeBytes, beforeEntries)
		if got := readRawUserVersion(t, path); got != currentSchemaVersion+1 {
			t.Fatalf("different user_version changed to %d", got)
		}
	})

	t.Run("current marker but missing provider_credentials", func(t *testing.T) {
		dir := t.TempDir()
		statements := append([]string{}, schemaStatements...)
		statements = append(statements, `DROP TABLE provider_credentials`)
		path := createRawDatabase(t, dir, statements, currentSchemaVersion)
		beforeBytes, err := os.ReadFile(path)
		if err != nil {
			t.Fatal(err)
		}
		beforeEntries := directoryEntryNames(t, dir)
		if _, err := Open(dir, 100, 50, 10, 10); err == nil || !strings.Contains(err.Error(), "unsupported database schema") {
			t.Fatalf("current-marker missing-table Open err = %v", err)
		}
		assertRejectedOpenDidNotModifyDatabase(t, dir, path, beforeBytes, beforeEntries)
		if rawTableExists(t, path, "provider_credentials") {
			t.Fatal("rejected current-marker database gained provider_credentials")
		}
	})
}
