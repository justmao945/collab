// Package config loads and validates the collab server JSON configuration.
package config

import (
	"crypto/tls"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strings"
	"time"
)

// Tool policies.
const (
	ToolPolicyReadOnly  = "read_only"
	ToolPolicyReadWrite = "read_write"
)

// Admin authentication modes.
const (
	AdminModeLoopback = "loopback"
	AdminModeToken    = "token"
)

// AllowedOMPEfforts are the thinking levels accepted by verified omp 19.8.14.
var AllowedOMPEfforts = []string{"off", "minimal", "low", "medium", "high", "xhigh", "max", "persistent", "auto"}

var (
	idPattern       = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$`)
	providerPattern = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$`)
)

// Config is the root server configuration document.
type Config struct {
	Name         string          `json:"name"`
	Listen       string          `json:"listen"`
	PublicOrigin string          `json:"publicOrigin"`
	DataDir      string          `json:"dataDir"`
	OMPPath      string          `json:"ompPath"`
	Admin        AdminConfig     `json:"admin"`
	TLS          TLSConfig       `json:"tls"`
	Projects     []ProjectConfig `json:"projects"`
	Models       []ModelConfig   `json:"models"`
	Limits       LimitsConfig    `json:"limits"`
}

// AdminConfig controls browser-admin authentication. Device tokens are always separate.
type AdminConfig struct {
	Mode  string `json:"mode"`
	Token string `json:"token,omitempty"`
}

// TLSConfig optionally supplies operator-provided certificate material.
// When empty, a persistent self-signed certificate is generated in dataDir/tls.
type TLSConfig struct {
	CertFile string `json:"certFile"`
	KeyFile  string `json:"keyFile"`
}

// ProjectConfig describes one workspace exposed to paired devices.
type ProjectConfig struct {
	ID               string `json:"id"`
	Name             string `json:"name"`
	Root             string `json:"root"`
	AllowWrite       bool   `json:"allowWrite"`
	MaxWorkers       int    `json:"maxWorkers"`
	DefaultProfileID string `json:"defaultProfileId"`
}

// ModelConfig is a non-secret model catalog entry. Credentials live only in the
// host omp configuration/environment.
type ModelConfig struct {
	Alias         string   `json:"alias"`
	Name          string   `json:"name"`
	Provider      string   `json:"provider"`
	ModelID       string   `json:"modelId"`
	Efforts       []string `json:"efforts"`
	DefaultEffort string   `json:"defaultEffort"`
	MaxToolPolicy string   `json:"maxToolPolicy"`
}

// LimitsConfig bounds requests, stored history, and omp process supervision.
// Durations are expressed in seconds.
type LimitsConfig struct {
	MaxActiveWorkers      int   `json:"maxActiveWorkers"`
	MaxRequestBytes       int64 `json:"maxRequestBytes"`
	MaxBriefBytes         int64 `json:"maxBriefBytes"`
	MaxMessageBytes       int64 `json:"maxMessageBytes"`
	MaxPromptBytes        int64 `json:"maxPromptBytes"`
	MaxReadBytes          int64 `json:"maxReadBytes"`
	MaxReadLines          int   `json:"maxReadLines"`
	MaxReadFileBytes      int64 `json:"maxReadFileBytes"`
	MaxDirectoryEntries   int   `json:"maxDirectoryEntries"`
	EventRetention        int   `json:"eventRetention"`
	EventReplayLimit      int   `json:"eventReplayLimit"`
	PairingCodeTTLSeconds int   `json:"pairingCodeTTLSeconds"`
	StartTimeoutSeconds   int   `json:"startTimeoutSeconds"`
	CommandTimeoutSeconds int   `json:"commandTimeoutSeconds"`
	AbortGraceSeconds     int   `json:"abortGraceSeconds"`
	ParkGraceSeconds      int   `json:"parkGraceSeconds"`
	LogRetention          int   `json:"logRetention"`
	MaxDevices            int   `json:"maxDevices"`
	MaxProfiles           int   `json:"maxProfiles"`
}

// DefaultLimits returns secure, conservative defaults.
func DefaultLimits() LimitsConfig {
	return LimitsConfig{
		MaxActiveWorkers:      16,
		MaxRequestBytes:       1 << 20,
		MaxBriefBytes:         64 << 10,
		MaxMessageBytes:       16 << 10,
		MaxPromptBytes:        64 << 10,
		MaxReadBytes:          256 << 10,
		MaxReadLines:          2000,
		MaxReadFileBytes:      4 << 20,
		MaxDirectoryEntries:   1000,
		EventRetention:        5000,
		EventReplayLimit:      1000,
		PairingCodeTTLSeconds: 300,
		StartTimeoutSeconds:   90,
		CommandTimeoutSeconds: 30,
		AbortGraceSeconds:     8,
		ParkGraceSeconds:      3,
		LogRetention:          2000,
		MaxDevices:            200,
		MaxProfiles:           200,
	}
}

func (l LimitsConfig) PairingCodeTTL() time.Duration {
	return time.Duration(l.PairingCodeTTLSeconds) * time.Second
}
func (l LimitsConfig) StartTimeout() time.Duration {
	return time.Duration(l.StartTimeoutSeconds) * time.Second
}
func (l LimitsConfig) CommandTimeout() time.Duration {
	return time.Duration(l.CommandTimeoutSeconds) * time.Second
}
func (l LimitsConfig) AbortGrace() time.Duration {
	return time.Duration(l.AbortGraceSeconds) * time.Second
}
func (l LimitsConfig) ParkGrace() time.Duration {
	return time.Duration(l.ParkGraceSeconds) * time.Second
}

// Load reads, defaults, and validates the configuration at path.
func Load(path string) (*Config, error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, fmt.Errorf("open config: %w", err)
	}
	defer f.Close()

	var cfg Config
	dec := json.NewDecoder(f)
	dec.DisallowUnknownFields()
	if err := dec.Decode(&cfg); err != nil {
		return nil, fmt.Errorf("parse config: %w", err)
	}
	if err := ensureEOF(dec); err != nil {
		return nil, fmt.Errorf("parse config: %w", err)
	}

	baseDir := filepath.Dir(path)
	if err := cfg.resolvePaths(baseDir); err != nil {
		return nil, err
	}
	cfg.applyDefaults()
	if err := cfg.Validate(); err != nil {
		return nil, err
	}
	return &cfg, nil
}

func ensureEOF(dec *json.Decoder) error {
	var extra any
	err := dec.Decode(&extra)
	if errors.Is(err, io.EOF) {
		return nil
	}
	if err == nil {
		return errors.New("unexpected trailing JSON data")
	}
	return err
}

func (c *Config) resolvePaths(baseDir string) error {
	c.DataDir = strings.TrimSpace(c.DataDir)
	if c.DataDir == "" {
		return errors.New("dataDir is required")
	}
	if !filepath.IsAbs(c.DataDir) {
		c.DataDir = filepath.Join(baseDir, c.DataDir)
	}
	abs, err := filepath.Abs(c.DataDir)
	if err != nil {
		return fmt.Errorf("dataDir: %w", err)
	}
	c.DataDir = filepath.Clean(abs)

	if c.TLS.CertFile != "" && !filepath.IsAbs(c.TLS.CertFile) {
		c.TLS.CertFile = filepath.Join(baseDir, c.TLS.CertFile)
	}
	if c.TLS.KeyFile != "" && !filepath.IsAbs(c.TLS.KeyFile) {
		c.TLS.KeyFile = filepath.Join(baseDir, c.TLS.KeyFile)
	}
	if strings.ContainsRune(c.OMPPath, os.PathSeparator) && !filepath.IsAbs(c.OMPPath) {
		c.OMPPath = filepath.Join(baseDir, c.OMPPath)
	}
	return nil
}

func (c *Config) applyDefaults() {
	c.Name = strings.TrimSpace(c.Name)
	if c.Name == "" {
		if h, err := os.Hostname(); err == nil && strings.TrimSpace(h) != "" {
			c.Name = strings.TrimSpace(h)
		} else {
			c.Name = "collab-server"
		}
	}
	c.Listen = strings.TrimSpace(c.Listen)
	if c.Listen == "" {
		c.Listen = "127.0.0.1:7443"
	}
	c.OMPPath = strings.TrimSpace(c.OMPPath)
	if c.OMPPath == "" {
		c.OMPPath = "omp"
	}
	c.PublicOrigin = strings.TrimSpace(c.PublicOrigin)
	if c.PublicOrigin == "" {
		if origin, err := deriveOrigin(c.Listen); err == nil {
			c.PublicOrigin = origin
		}
	} else {
		c.PublicOrigin = strings.TrimRight(c.PublicOrigin, "/")
	}
	c.Admin.Mode = strings.ToLower(strings.TrimSpace(c.Admin.Mode))
	if c.Admin.Mode == "" {
		c.Admin.Mode = AdminModeLoopback
	}
	if c.Admin.Token == "" {
		c.Admin.Token = strings.TrimSpace(os.Getenv("COLLAB_ADMIN_TOKEN"))
	}

	d := DefaultLimits()
	l := &c.Limits
	if l.MaxActiveWorkers == 0 {
		l.MaxActiveWorkers = d.MaxActiveWorkers
	}
	if l.MaxRequestBytes == 0 {
		l.MaxRequestBytes = d.MaxRequestBytes
	}
	if l.MaxBriefBytes == 0 {
		l.MaxBriefBytes = d.MaxBriefBytes
	}
	if l.MaxMessageBytes == 0 {
		l.MaxMessageBytes = d.MaxMessageBytes
	}
	if l.MaxPromptBytes == 0 {
		l.MaxPromptBytes = d.MaxPromptBytes
	}
	if l.MaxReadBytes == 0 {
		l.MaxReadBytes = d.MaxReadBytes
	}
	if l.MaxReadLines == 0 {
		l.MaxReadLines = d.MaxReadLines
	}
	if l.MaxReadFileBytes == 0 {
		l.MaxReadFileBytes = d.MaxReadFileBytes
	}
	if l.MaxDirectoryEntries == 0 {
		l.MaxDirectoryEntries = d.MaxDirectoryEntries
	}
	if l.EventRetention == 0 {
		l.EventRetention = d.EventRetention
	}
	if l.EventReplayLimit == 0 {
		l.EventReplayLimit = d.EventReplayLimit
	}
	if l.PairingCodeTTLSeconds == 0 {
		l.PairingCodeTTLSeconds = d.PairingCodeTTLSeconds
	}
	if l.StartTimeoutSeconds == 0 {
		l.StartTimeoutSeconds = d.StartTimeoutSeconds
	}
	if l.CommandTimeoutSeconds == 0 {
		l.CommandTimeoutSeconds = d.CommandTimeoutSeconds
	}
	if l.AbortGraceSeconds == 0 {
		l.AbortGraceSeconds = d.AbortGraceSeconds
	}
	if l.ParkGraceSeconds == 0 {
		l.ParkGraceSeconds = d.ParkGraceSeconds
	}
	if l.LogRetention == 0 {
		l.LogRetention = d.LogRetention
	}
	if l.MaxDevices == 0 {
		l.MaxDevices = d.MaxDevices
	}
	if l.MaxProfiles == 0 {
		l.MaxProfiles = d.MaxProfiles
	}
	for i := range c.Projects {
		if c.Projects[i].MaxWorkers == 0 {
			c.Projects[i].MaxWorkers = 2
		}
	}
	for i := range c.Models {
		if c.Models[i].MaxToolPolicy == "" {
			c.Models[i].MaxToolPolicy = ToolPolicyReadOnly
		}
	}
}

func deriveOrigin(listen string) (string, error) {
	host, port, err := net.SplitHostPort(listen)
	if err != nil {
		return "", err
	}
	if host == "" || host == "0.0.0.0" || host == "::" {
		return "", errors.New("publicOrigin required")
	}
	if port == "443" {
		return "https://" + formatHost(host), nil
	}
	return "https://" + net.JoinHostPort(host, port), nil
}

func formatHost(host string) string {
	if ip := net.ParseIP(host); ip != nil && ip.To4() == nil {
		return "[" + host + "]"
	}
	return host
}

// Validate checks every configured value without touching external services.
func (c *Config) Validate() error {
	if c.Name == "" || len(c.Name) > 100 {
		return errors.New("name must be 1-100 characters")
	}
	if err := validateListen(c.Listen); err != nil {
		return err
	}
	origin, err := parseOrigin(c.PublicOrigin)
	if err != nil {
		return fmt.Errorf("publicOrigin: %w", err)
	}
	c.PublicOrigin = origin

	if c.Admin.Mode != AdminModeLoopback && c.Admin.Mode != AdminModeToken {
		return fmt.Errorf("admin.mode must be %q or %q", AdminModeLoopback, AdminModeToken)
	}
	listenLoopback := isLoopbackListen(c.Listen)
	if c.Admin.Mode == AdminModeLoopback && !listenLoopback {
		return errors.New("admin.mode \"loopback\" is only allowed with a loopback listen address; configure admin.mode \"token\" for non-loopback access")
	}
	if c.Admin.Mode == AdminModeToken && len(c.Admin.Token) < 16 {
		return errors.New("admin.mode \"token\" requires admin.token (or COLLAB_ADMIN_TOKEN) of at least 16 characters")
	}

	if (c.TLS.CertFile == "") != (c.TLS.KeyFile == "") {
		return errors.New("tls.certFile and tls.keyFile must be provided together")
	}
	if c.TLS.CertFile != "" {
		if _, err := os.Stat(c.TLS.CertFile); err != nil {
			return fmt.Errorf("tls.certFile: %w", err)
		}
		if _, err := os.Stat(c.TLS.KeyFile); err != nil {
			return fmt.Errorf("tls.keyFile: %w", err)
		}
	}
	if c.DataDir == "" || !filepath.IsAbs(c.DataDir) {
		return errors.New("dataDir must be an absolute path")
	}

	if c.OMPPath == "" {
		return errors.New("ompPath must not be empty")
	}
	if strings.ContainsRune(c.OMPPath, os.PathSeparator) {
		if _, err := os.Stat(c.OMPPath); err != nil {
			return fmt.Errorf("ompPath: %w", err)
		}
	} else if _, err := exec.LookPath(c.OMPPath); err != nil {
		return fmt.Errorf("ompPath %q not found in PATH: %w", c.OMPPath, err)
	}

	if err := validateLimits(c.Limits); err != nil {
		return err
	}
	if err := validateProjects(c); err != nil {
		return err
	}
	if err := validateModels(c.Models); err != nil {
		return err
	}
	return nil
}

func validateListen(listen string) error {
	host, portStr, err := net.SplitHostPort(listen)
	if err != nil {
		return fmt.Errorf("listen must be host:port: %w", err)
	}
	if host != "" && net.ParseIP(host) == nil && !regexp.MustCompile(`^[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?$`).MatchString(host) && host != "localhost" {
		return fmt.Errorf("listen host %q is invalid", host)
	}
	port, err := net.LookupPort("tcp", portStr)
	if err != nil || port < 1 || port > 65535 {
		return fmt.Errorf("listen port %q is invalid", portStr)
	}
	return nil
}

func isLoopbackListen(listen string) bool {
	host, _, err := net.SplitHostPort(listen)
	if err != nil {
		return false
	}
	if strings.EqualFold(host, "localhost") {
		return true
	}
	ip := net.ParseIP(host)
	return ip != nil && ip.IsLoopback()
}

func parseOrigin(raw string) (string, error) {
	u, err := url.Parse(raw)
	if err != nil {
		return "", err
	}
	if u.Scheme != "https" {
		return "", errors.New("must use https")
	}
	if u.User != nil {
		return "", errors.New("must not contain userinfo")
	}
	if u.Host == "" {
		return "", errors.New("host is required")
	}
	if u.Path != "" && u.Path != "/" {
		return "", errors.New("must not contain a path")
	}
	if u.RawQuery != "" || u.Fragment != "" {
		return "", errors.New("must not contain query or fragment")
	}
	if _, _, err := net.SplitHostPort(u.Host); err != nil {
		if strings.Contains(u.Host, ":") && !strings.HasPrefix(u.Host, "[") {
			return "", errors.New("invalid host/port")
		}
	}
	host := strings.ToLower(u.Hostname())
	if host == "" {
		return "", errors.New("host is required")
	}
	port := u.Port()
	if port != "" {
		p, err := net.LookupPort("tcp", port)
		if err != nil || p < 1 || p > 65535 {
			return "", errors.New("invalid port")
		}
	}
	origin := "https://" + formatHost(host)
	if port != "" {
		origin = "https://" + net.JoinHostPort(host, port)
	}
	return origin, nil
}

func validateLimits(l LimitsConfig) error {
	if l.MaxActiveWorkers < 1 || l.MaxActiveWorkers > 256 {
		return errors.New("limits.maxActiveWorkers must be 1-256")
	}
	if l.MaxRequestBytes < 1024 || l.MaxRequestBytes > 64<<20 {
		return errors.New("limits.maxRequestBytes must be 1024-67108864")
	}
	if l.MaxBriefBytes < 64 || l.MaxBriefBytes > 4<<20 {
		return errors.New("limits.maxBriefBytes must be 64-4194304")
	}
	if l.MaxMessageBytes < 16 || l.MaxMessageBytes > 1<<20 {
		return errors.New("limits.maxMessageBytes must be 16-1048576")
	}
	if l.MaxPromptBytes < 64 || l.MaxPromptBytes > 4<<20 {
		return errors.New("limits.maxPromptBytes must be 64-4194304")
	}
	if l.MaxReadBytes < 1024 || l.MaxReadBytes > 16<<20 {
		return errors.New("limits.maxReadBytes must be 1024-16777216")
	}
	if l.MaxReadLines < 1 || l.MaxReadLines > 100000 {
		return errors.New("limits.maxReadLines must be 1-100000")
	}
	if l.MaxReadFileBytes < l.MaxReadBytes || l.MaxReadFileBytes > 64<<20 {
		return errors.New("limits.maxReadFileBytes must be >= maxReadBytes and <= 67108864")
	}
	if l.MaxDirectoryEntries < 1 || l.MaxDirectoryEntries > 100000 {
		return errors.New("limits.maxDirectoryEntries must be 1-100000")
	}
	if l.EventRetention < 10 || l.EventRetention > 1000000 {
		return errors.New("limits.eventRetention must be 10-1000000")
	}
	if l.EventReplayLimit < 1 || l.EventReplayLimit > l.EventRetention {
		return errors.New("limits.eventReplayLimit must be 1..eventRetention")
	}
	if l.PairingCodeTTLSeconds < 1 || l.PairingCodeTTLSeconds > 3600 {
		return errors.New("limits.pairingCodeTTLSeconds must be 1-3600")
	}
	if l.StartTimeoutSeconds < 1 || l.StartTimeoutSeconds > 600 {
		return errors.New("limits.startTimeoutSeconds must be 1-600")
	}
	if l.CommandTimeoutSeconds < 1 || l.CommandTimeoutSeconds > 300 {
		return errors.New("limits.commandTimeoutSeconds must be 1-300")
	}
	if l.AbortGraceSeconds < 1 || l.AbortGraceSeconds > 120 {
		return errors.New("limits.abortGraceSeconds must be 1-120")
	}
	if l.ParkGraceSeconds < 1 || l.ParkGraceSeconds > 60 {
		return errors.New("limits.parkGraceSeconds must be 1-60")
	}
	if l.LogRetention < 10 || l.LogRetention > 100000 {
		return errors.New("limits.logRetention must be 10-100000")
	}
	if l.MaxDevices < 1 || l.MaxDevices > 10000 {
		return errors.New("limits.maxDevices must be 1-10000")
	}
	if l.MaxProfiles < 1 || l.MaxProfiles > 10000 {
		return errors.New("limits.maxProfiles must be 1-10000")
	}
	return nil
}

func validateProjects(c *Config) error {
	seenID := map[string]bool{}
	seenName := map[string]bool{}
	for i := range c.Projects {
		p := &c.Projects[i]
		p.ID = strings.TrimSpace(p.ID)
		p.Name = strings.TrimSpace(p.Name)
		if !idPattern.MatchString(p.ID) {
			return fmt.Errorf("projects[%d].id %q is invalid", i, p.ID)
		}
		if seenID[p.ID] {
			return fmt.Errorf("duplicate project id %q", p.ID)
		}
		seenID[p.ID] = true
		if p.Name == "" || len(p.Name) > 100 {
			return fmt.Errorf("project %q name must be 1-100 characters", p.ID)
		}
		if seenName[strings.ToLower(p.Name)] {
			return fmt.Errorf("duplicate project name %q", p.Name)
		}
		seenName[strings.ToLower(p.Name)] = true
		if p.Root == "" || !filepath.IsAbs(p.Root) {
			return fmt.Errorf("project %q root must be an absolute path", p.ID)
		}
		root := filepath.Clean(p.Root)
		info, err := os.Stat(root)
		if err != nil {
			return fmt.Errorf("project %q root: %w", p.ID, err)
		}
		if !info.IsDir() {
			return fmt.Errorf("project %q root %q is not a directory", p.ID, root)
		}
		resolved, err := filepath.EvalSymlinks(root)
		if err != nil {
			return fmt.Errorf("project %q root: %w", p.ID, err)
		}
		p.Root = filepath.Clean(resolved)
		if p.MaxWorkers < 1 || p.MaxWorkers > c.Limits.MaxActiveWorkers {
			return fmt.Errorf("project %q maxWorkers must be 1..%d", p.ID, c.Limits.MaxActiveWorkers)
		}
		p.DefaultProfileID = strings.TrimSpace(p.DefaultProfileID)
	}
	return nil
}

func validateModels(models []ModelConfig) error {
	seen := map[string]bool{}
	for i := range models {
		m := &models[i]
		m.Alias = strings.TrimSpace(m.Alias)
		m.Name = strings.TrimSpace(m.Name)
		m.Provider = strings.TrimSpace(m.Provider)
		m.ModelID = strings.TrimSpace(m.ModelID)
		m.DefaultEffort = strings.TrimSpace(m.DefaultEffort)
		m.MaxToolPolicy = strings.TrimSpace(m.MaxToolPolicy)
		if !idPattern.MatchString(m.Alias) {
			return fmt.Errorf("models[%d].alias %q is invalid", i, m.Alias)
		}
		if seen[m.Alias] {
			return fmt.Errorf("duplicate model alias %q", m.Alias)
		}
		seen[m.Alias] = true
		if m.Name == "" || len(m.Name) > 100 {
			return fmt.Errorf("model %q name must be 1-100 characters", m.Alias)
		}
		if !providerPattern.MatchString(m.Provider) {
			return fmt.Errorf("model %q provider %q is invalid", m.Alias, m.Provider)
		}
		if !validModelID(m.ModelID) {
			return fmt.Errorf("model %q modelId %q is invalid", m.Alias, m.ModelID)
		}
		if m.MaxToolPolicy != ToolPolicyReadOnly && m.MaxToolPolicy != ToolPolicyReadWrite {
			return fmt.Errorf("model %q maxToolPolicy must be %q or %q", m.Alias, ToolPolicyReadOnly, ToolPolicyReadWrite)
		}
		allowed := map[string]bool{}
		for _, e := range AllowedOMPEfforts {
			allowed[e] = true
		}
		seenEffort := map[string]bool{}
		for _, effort := range m.Efforts {
			if !allowed[effort] {
				return fmt.Errorf("model %q effort %q is not supported by omp (allowed: %s)", m.Alias, effort, strings.Join(AllowedOMPEfforts, ", "))
			}
			if seenEffort[effort] {
				return fmt.Errorf("model %q has duplicate effort %q", m.Alias, effort)
			}
			seenEffort[effort] = true
		}
		if m.DefaultEffort != "" {
			if len(m.Efforts) == 0 || !seenEffort[m.DefaultEffort] {
				return fmt.Errorf("model %q defaultEffort %q must be one of its efforts", m.Alias, m.DefaultEffort)
			}
		}
	}
	return nil
}

func validModelID(id string) bool {
	if id == "" || len(id) > 200 || strings.HasPrefix(id, "-") {
		return false
	}
	for _, r := range id {
		if r <= 0x20 || r == 0x7f {
			return false
		}
	}
	return true
}

// LookupModel returns the catalog entry for alias.
func (c *Config) LookupModel(alias string) (ModelConfig, bool) {
	for _, m := range c.Models {
		if m.Alias == alias {
			return m, true
		}
	}
	return ModelConfig{}, false
}

// LookupProject returns the project config for id.
func (c *Config) LookupProject(id string) (ProjectConfig, bool) {
	for _, p := range c.Projects {
		if p.ID == id {
			return p, true
		}
	}
	return ProjectConfig{}, false
}

// PolicyAllows reports whether a model whose maximum policy is max allows policy.
func PolicyAllows(max, policy string) bool {
	switch max {
	case ToolPolicyReadWrite:
		return policy == ToolPolicyReadOnly || policy == ToolPolicyReadWrite
	case ToolPolicyReadOnly:
		return policy == ToolPolicyReadOnly
	default:
		return false
	}
}

// AdminTokenConfigured reports whether token mode has a usable token without exposing it.
func (c *Config) AdminTokenConfigured() bool {
	return c.Admin.Mode == AdminModeToken && len(c.Admin.Token) >= 16
}

// CertificateDNSNames returns DNS SANs for the generated TLS certificate.
func (c *Config) CertificateDNSNames() []string {
	return certificateDNSNames(c.PublicOrigin, c.Listen, c.Name)
}

// CertificateIPs returns IP SANs for the generated TLS certificate.
func (c *Config) CertificateIPs() []net.IP {
	return certificateIPs(c.PublicOrigin, c.Listen)
}

// ServerTLSConfig returns a server tls.Config for the loaded certificate.
func ServerTLSConfig(cert tls.Certificate) *tls.Config {
	return &tls.Config{
		MinVersion:   tls.VersionTLS12,
		Certificates: []tls.Certificate{cert},
		NextProtos:   []string{"http/1.1"},
	}
}
