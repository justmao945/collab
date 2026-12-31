// Package config owns the desktop-authored Node configuration, fixed built-in
// Agents/Models, and immutable safe defaults shared by the Node runtime.
package config

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"syscall"
	"time"
	"unicode/utf8"

	"collab/node/internal/idgen"
	"collab/node/internal/provider"
)

const (
	NodeConfigVersion   = 1
	DefaultDeviceListen = "0.0.0.0:7443"
	DefaultMaxDevices   = 200
	// ContextCompactionPercent is the fixed proactive compaction threshold as a
	// percentage of the allowlisted model's context window. It is advertised
	// on GET /v1/agents/{id} and is not user-configurable.
	ContextCompactionPercent = 50
	PairingTTL               = 5 * time.Minute
	LogRetentionDays         = 7
	MaxConfigBytes           = 1 << 20
)

var (
	idPattern  = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$`)
	regexpHost = regexp.MustCompile(`^[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?$`)
)

// ProjectConfig is one configured Workspace. Its display name is derived from
// the canonical root basename; it is not stored separately in config.json.
type ProjectConfig struct {
	ID   string `json:"id"`
	Root string `json:"root"`
}

func (p ProjectConfig) Name() string {
	base := filepath.Base(filepath.Clean(p.Root))
	if base == "." || base == string(filepath.Separator) || base == "" {
		return p.Root
	}
	return base
}

// NodeConfig is the exact schema of <dataDir>/config.json.
type NodeConfig struct {
	Version      int               `json:"version"`
	NodeID       string            `json:"nodeId"`
	NodeName     string            `json:"nodeName"`
	Listen       string            `json:"listen"`
	Projects     []ProjectConfig   `json:"projects"`
	ProviderKeys map[string]string `json:"providerKeys"`
	Agents       *AgentsConfig     `json:"agents,omitempty"`
	Omp          *OmpConfig        `json:"omp,omitempty"`
	Relay        *RelayConfig      `json:"relay,omitempty"`
}

// Settings holds the immutable runtime values needed by the Worker runtime.
type Settings struct {
	Name   string
	Limits LimitsConfig
	Agents *AgentsConfig
	Omp    *OmpConfig
	Relay  *RelayConfig
}

// LimitsConfig is a fixed internal default set. It is not user-editable.
type LimitsConfig struct {
	MaxActiveWorkers      int
	MaxRequestBytes       int64
	MaxBriefBytes         int64
	MaxMessageBytes       int64
	MaxReadBytes          int64
	MaxReadLines          int
	MaxReadFileBytes      int64
	MaxDirectoryEntries   int
	PairingCodeTTLSeconds int
	ToolTimeoutSeconds    int
	AbortGraceSeconds     int
	MaxDevices            int
}

func DefaultLimits() LimitsConfig {
	return LimitsConfig{
		MaxActiveWorkers:      16,
		MaxRequestBytes:       1 << 20,
		MaxBriefBytes:         64 << 10,
		MaxMessageBytes:       16 << 10,
		MaxReadBytes:          256 << 10,
		MaxReadLines:          2000,
		MaxReadFileBytes:      4 << 20,
		MaxDirectoryEntries:   1000,
		PairingCodeTTLSeconds: 300,
		ToolTimeoutSeconds:    120,
		AbortGraceSeconds:     5,
		MaxDevices:            DefaultMaxDevices,
	}
}

func (l LimitsConfig) PairingCodeTTL() time.Duration {
	if l.PairingCodeTTLSeconds > 0 {
		return time.Duration(l.PairingCodeTTLSeconds) * time.Second
	}
	return PairingTTL
}

func (l LimitsConfig) AbortGrace() time.Duration {
	if l.AbortGraceSeconds > 0 {
		return time.Duration(l.AbortGraceSeconds) * time.Second
	}
	return 5 * time.Second
}

// DefaultDataDir locates config.json when -dataDir is omitted.
func DefaultDataDir() string {
	if dir := strings.TrimSpace(os.Getenv("XDG_DATA_HOME")); dir != "" {
		return filepath.Join(dir, "collab")
	}
	home, err := os.UserHomeDir()
	if err != nil || strings.TrimSpace(home) == "" {
		return ""
	}
	return filepath.Join(home, ".local", "share", "collab")
}

func DefaultNodeName() string {
	if h, err := os.Hostname(); err == nil && strings.TrimSpace(h) != "" {
		return strings.TrimSpace(h)
	}
	return "collab-node"
}

// PathContains reports whether child is parent or lies beneath it. Both paths
// must already be absolute and canonical.
func PathContains(parent, child string) bool {
	rel, err := filepath.Rel(parent, child)
	if err != nil || filepath.IsAbs(rel) {
		return false
	}
	return rel == "." || (rel != ".." && !strings.HasPrefix(rel, ".."+string(filepath.Separator)))
}

// PathsOverlap reports equal/ancestor/descendant relationships.
func PathsOverlap(a, b string) bool {
	return PathContains(a, b) || PathContains(b, a)
}

func canonicalExistingDir(raw, what string) (string, error) {
	raw = strings.TrimSpace(raw)
	if raw == "" || !filepath.IsAbs(raw) {
		return "", fmt.Errorf("%s must be an absolute path", what)
	}
	root := filepath.Clean(raw)
	info, err := os.Stat(root)
	if err != nil {
		return "", fmt.Errorf("%s: %w", what, err)
	}
	if !info.IsDir() {
		return "", fmt.Errorf("%s is not a directory", what)
	}
	resolved, err := filepath.EvalSymlinks(root)
	if err != nil {
		return "", fmt.Errorf("%s: %w", what, err)
	}
	return filepath.Clean(resolved), nil
}

// ValidateNodeConfig verifies all configuration fields and enforces that every
// Project root is canonical, unique, and disjoint from dataDir.
func ValidateNodeConfig(c *NodeConfig, dataDir string) error {
	if c == nil {
		return errors.New("config is missing")
	}
	if c.Version != NodeConfigVersion {
		return fmt.Errorf("config version must be %d", NodeConfigVersion)
	}
	if !idPattern.MatchString(c.NodeID) {
		return errors.New("config nodeId is invalid")
	}
	c.NodeName = strings.TrimSpace(c.NodeName)
	if c.NodeName == "" || utf8.RuneCountInString(c.NodeName) > 100 {
		return errors.New("nodeName must be 1-100 characters")
	}
	c.Listen = strings.TrimSpace(c.Listen)
	if err := ValidateDeviceListen(c.Listen); err != nil {
		return err
	}
	canonData, err := canonicalExistingDir(dataDir, "dataDir")
	if err != nil {
		return err
	}
	if c.Projects == nil {
		c.Projects = []ProjectConfig{}
	}
	seenID := map[string]bool{}
	seenRoot := map[string]bool{}
	for i := range c.Projects {
		p := &c.Projects[i]
		p.ID = strings.TrimSpace(p.ID)
		if !idPattern.MatchString(p.ID) {
			return fmt.Errorf("project id %q is invalid", p.ID)
		}
		if seenID[p.ID] {
			return fmt.Errorf("duplicate project id %q", p.ID)
		}
		seenID[p.ID] = true
		root, err := canonicalExistingDir(p.Root, fmt.Sprintf("project %q root", p.ID))
		if err != nil {
			return err
		}
		p.Root = root
		if PathsOverlap(root, canonData) {
			return fmt.Errorf("project %q root %q must be disjoint from dataDir %q", p.ID, root, canonData)
		}
		if seenRoot[root] {
			return fmt.Errorf("project %q root duplicates another project", p.ID)
		}
		seenRoot[root] = true
	}
	if c.ProviderKeys == nil {
		c.ProviderKeys = map[string]string{}
	}
	keys := make(map[string]string, len(c.ProviderKeys))
	for id, key := range c.ProviderKeys {
		if _, ok := provider.LookupProvider(id); !ok {
			return fmt.Errorf("providerKeys contains unsupported provider %q", id)
		}
		for i := 0; i < len(key); i++ {
			if key[i] < 0x20 || key[i] == 0x7f {
				return fmt.Errorf("providerKeys[%s] contains invalid characters", id)
			}
		}
		key = strings.TrimSpace(key)
		if key == "" {
			continue
		}
		if len(key) > provider.MaxProviderKeyBytes {
			return fmt.Errorf("providerKeys[%s] must be at most %d bytes", id, provider.MaxProviderKeyBytes)
		}
		keys[id] = key
	}
	c.ProviderKeys = keys
	if err := validateAgentsConfig(c.Agents); err != nil {
		return err
	}
	if err := validateOmpConfig(c.Omp); err != nil {
		return err
	}
	if err := validateRelayConfig(c.Relay); err != nil {
		return err
	}
	return nil
}

// LoadNodeConfig reads and strictly validates config.json without modifying it.
func LoadNodeConfig(dataDir string) (*NodeConfig, error) {
	path := filepath.Join(dataDir, "config.json")
	info, err := os.Lstat(path)
	if err != nil {
		return nil, fmt.Errorf("config.json: %w", err)
	}
	if info.Mode()&os.ModeSymlink != 0 || !info.Mode().IsRegular() {
		return nil, errors.New("config.json must be a regular file, not a symlink")
	}
	if info.Mode().Perm()&0o077 != 0 {
		return nil, errors.New("config.json must have 0600 permissions (no group/other access)")
	}
	f, err := os.Open(path)
	if err != nil {
		return nil, fmt.Errorf("config.json: %w", err)
	}
	defer f.Close()
	raw, err := io.ReadAll(io.LimitReader(f, MaxConfigBytes+1))
	if err != nil {
		return nil, fmt.Errorf("read config.json: %w", err)
	}
	if len(raw) > MaxConfigBytes {
		return nil, errors.New("config.json is too large")
	}
	var cfg NodeConfig
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&cfg); err != nil {
		return nil, fmt.Errorf("decode config.json: %w", err)
	}
	var extra any
	if err := dec.Decode(&extra); !errors.Is(err, io.EOF) {
		return nil, errors.New("config.json has trailing data")
	}
	if err := ValidateNodeConfig(&cfg, dataDir); err != nil {
		return nil, err
	}
	return &cfg, nil
}

// LoadOrBootstrap returns config.json, creating safe first-run defaults only in
// a truly fresh dataDir. Existing config is never rewritten.
func LoadOrBootstrap(dataDir string) (*NodeConfig, bool, error) {
	cfg, err := LoadNodeConfig(dataDir)
	if err == nil {
		return cfg, false, nil
	}
	path := filepath.Join(dataDir, "config.json")
	if _, statErr := os.Lstat(path); statErr == nil || !errors.Is(statErr, os.ErrNotExist) {
		return nil, false, err
	}
	if authoritativeStatePresent(dataDir) {
		return nil, false, errors.New("config.json is missing but authoritative Node state exists; refusing to create a new config")
	}
	cfg = &NodeConfig{
		Version:      NodeConfigVersion,
		NodeID:       idgen.UUID(),
		NodeName:     DefaultNodeName(),
		Listen:       DefaultDeviceListen,
		Projects:     []ProjectConfig{},
		ProviderKeys: map[string]string{},
	}
	if p, ok := tryDefaultWorkspace(dataDir); ok {
		cfg.Projects = append(cfg.Projects, p)
	}
	if err := ValidateNodeConfig(cfg, dataDir); err != nil {
		return nil, false, fmt.Errorf("generated default config: %w", err)
	}
	raw, err := json.MarshalIndent(cfg, "", "  ")
	if err != nil {
		return nil, false, err
	}
	raw = append(raw, '\n')
	if err := atomicCreateFile(filepath.Dir(path), path, raw, 0o600); err != nil {
		return nil, false, err
	}
	return cfg, true, nil
}

func authoritativeStatePresent(dataDir string) bool {
	if _, err := os.Lstat(filepath.Join(dataDir, "devices.json")); err == nil {
		return true
	}
	entries, err := os.ReadDir(filepath.Join(dataDir, "tasks"))
	if err != nil {
		return false
	}
	for _, e := range entries {
		if strings.HasSuffix(e.Name(), ".jsonl") {
			return true
		}
	}
	return false
}

func atomicCreateFile(dir, path string, data []byte, mode os.FileMode) error {
	tmp, err := os.CreateTemp(dir, ".config.tmp-*")
	if err != nil {
		return fmt.Errorf("create temp config: %w", err)
	}
	tmpPath := tmp.Name()
	defer os.Remove(tmpPath)
	if err := tmp.Chmod(mode); err != nil {
		tmp.Close()
		return err
	}
	if _, err := tmp.Write(data); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Sync(); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	// Link refuses to overwrite an existing config.json created concurrently.
	if err := os.Link(tmpPath, path); err != nil {
		if errors.Is(err, os.ErrExist) {
			return errors.New("config.json appeared during bootstrap; refusing to overwrite")
		}
		return err
	}
	return syncDir(dir)
}

func syncDir(dir string) error {
	d, err := os.Open(dir)
	if err != nil {
		return err
	}
	defer d.Close()
	return d.Sync()
}

func tryDefaultWorkspace(dataDir string) (ProjectConfig, bool) {
	home, err := os.UserHomeDir()
	if err != nil || strings.TrimSpace(home) == "" {
		return ProjectConfig{}, false
	}
	home = filepath.Clean(home)
	root := filepath.Join(home, "Collab")
	if root == "/" || root == home || PathsOverlap(root, dataDir) {
		return ProjectConfig{}, false
	}
	info, err := os.Lstat(root)
	if errors.Is(err, os.ErrNotExist) {
		if err := os.Mkdir(root, 0o700); err != nil {
			return ProjectConfig{}, false
		}
		info, err = os.Lstat(root)
	}
	if err != nil || info.Mode()&os.ModeSymlink != 0 || !info.IsDir() {
		return ProjectConfig{}, false
	}
	if !ownedByCurrentUser(info) {
		return ProjectConfig{}, false
	}
	resolved, err := filepath.EvalSymlinks(root)
	if err != nil {
		return ProjectConfig{}, false
	}
	resolved = filepath.Clean(resolved)
	if resolved == "/" || resolved == home || PathsOverlap(resolved, filepath.Clean(dataDir)) {
		return ProjectConfig{}, false
	}
	return ProjectConfig{ID: "default", Root: resolved}, true
}

// ValidateDeviceListen validates the plaintext HTTP listen address.
func ValidateDeviceListen(listen string) error {
	host, portStr, err := net.SplitHostPort(listen)
	if err != nil {
		return fmt.Errorf("listen must be host:port: %w", err)
	}
	if host != "" && net.ParseIP(host) == nil && !regexp.MustCompile(`^[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?$`).MatchString(host) && !strings.EqualFold(host, "localhost") {
		return fmt.Errorf("listen host %q is invalid", host)
	}
	port, err := net.LookupPort("tcp", portStr)
	if err != nil || port < 1 || port > 65535 {
		return fmt.Errorf("listen port %q is invalid", portStr)
	}
	return nil
}

func ownedByCurrentUser(info os.FileInfo) bool {
	st, ok := info.Sys().(*syscall.Stat_t)
	return ok && int(st.Uid) == os.Geteuid()
}
