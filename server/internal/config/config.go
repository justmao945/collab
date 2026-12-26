// Package config defines the persisted server settings, validation rules, and
// listener helpers shared by the collab server and its admin API.
package config

import (
	"errors"
	"fmt"
	"net"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"time"
)

// Runtime and persisted-setting defaults.
const (
	DefaultDeviceListen = "0.0.0.0:7443"
	DefaultAdminListen  = "127.0.0.1:8080"
	DefaultOMPPath      = "omp"
	DefaultMaxWorkers   = 2
)

const fallbackServerName = "collab-server"

// AllowedOMPEfforts are the thinking levels accepted by verified omp 19.8.14.
var AllowedOMPEfforts = []string{"off", "minimal", "low", "medium", "high", "xhigh", "max", "persistent", "auto"}

var (
	idPattern       = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$`)
	providerPattern = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$`)
)

// ProjectConfig is the SQLite-backed project definition managed through the
// local admin API/UI. Projects are managed roots and Worker limits; tool access
// is the host omp process's normal capabilities inside the trusted LAN/local
// deployment boundary.
type ProjectConfig struct {
	ID         string `json:"id"`
	Name       string `json:"name"`
	Root       string `json:"root"`
	MaxWorkers int    `json:"maxWorkers"`
	Revision   int    `json:"revision"`
}

// ModelConfig is a non-secret model catalog entry stored in SQLite.
// Credentials live only in the host omp configuration/environment.
type ModelConfig struct {
	Alias         string   `json:"alias"`
	Name          string   `json:"name"`
	Provider      string   `json:"provider"`
	ModelID       string   `json:"modelId"`
	Efforts       []string `json:"efforts"`
	DefaultEffort string   `json:"defaultEffort"`
	Revision      int      `json:"revision"`
}

// Settings is the single SQLite-backed settings document.
type Settings struct {
	Name         string
	PublicOrigin string
	OMPPath      string
	Limits       LimitsConfig
	Revision     int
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

// DefaultDataDir returns the per-user data directory used when -dataDir is
// omitted: $XDG_DATA_HOME/collab or ~/.local/share/collab.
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

// DefaultServerName returns the host name used for the initial SQLite settings.
func DefaultServerName() string {
	if h, err := os.Hostname(); err == nil && strings.TrimSpace(h) != "" {
		return strings.TrimSpace(h)
	}
	return fallbackServerName
}

// ValidateLimits checks every configured limit without touching external services.
func ValidateLimits(l LimitsConfig) error {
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

// ValidateProject normalizes and validates a project definition. Root must be
// an existing absolute directory and is canonicalized via EvalSymlinks.
func ValidateProject(p *ProjectConfig, limits LimitsConfig) error {
	p.ID = strings.TrimSpace(p.ID)
	p.Name = strings.TrimSpace(p.Name)
	p.Root = strings.TrimSpace(p.Root)
	if !idPattern.MatchString(p.ID) {
		return fmt.Errorf("project id %q is invalid", p.ID)
	}
	if p.Name == "" || len(p.Name) > 100 {
		return fmt.Errorf("project %q name must be 1-100 characters", p.ID)
	}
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
	if p.MaxWorkers == 0 {
		p.MaxWorkers = DefaultMaxWorkers
	}
	if p.MaxWorkers < 1 || p.MaxWorkers > limits.MaxActiveWorkers {
		return fmt.Errorf("project %q maxWorkers must be 1..%d", p.ID, limits.MaxActiveWorkers)
	}
	return nil
}

// ValidateModel normalizes and validates one model catalog entry.
func ValidateModel(m *ModelConfig) error {
	m.Alias = strings.TrimSpace(m.Alias)
	m.Name = strings.TrimSpace(m.Name)
	m.Provider = strings.TrimSpace(m.Provider)
	m.ModelID = strings.TrimSpace(m.ModelID)
	m.DefaultEffort = strings.TrimSpace(m.DefaultEffort)
	if m.Efforts == nil {
		m.Efforts = []string{}
	}
	if !idPattern.MatchString(m.Alias) {
		return fmt.Errorf("model alias %q is invalid", m.Alias)
	}
	if m.Name == "" || len(m.Name) > 100 {
		return fmt.Errorf("model %q name must be 1-100 characters", m.Alias)
	}
	if !providerPattern.MatchString(m.Provider) {
		return fmt.Errorf("model %q provider %q is invalid", m.Alias, m.Provider)
	}
	if !validModelID(m.ModelID) {
		return fmt.Errorf("model %q modelId %q is invalid", m.Alias, m.ModelID)
	}
	allowed := map[string]bool{}
	for _, e := range AllowedOMPEfforts {
		allowed[e] = true
	}
	seenEffort := map[string]bool{}
	unique := make([]string, 0, len(m.Efforts))
	for _, effort := range m.Efforts {
		effort = strings.TrimSpace(effort)
		if !allowed[effort] {
			return fmt.Errorf("model %q effort %q is not supported by omp (allowed: %s)", m.Alias, effort, strings.Join(AllowedOMPEfforts, ", "))
		}
		if seenEffort[effort] {
			return fmt.Errorf("model %q has duplicate effort %q", m.Alias, effort)
		}
		seenEffort[effort] = true
		unique = append(unique, effort)
	}
	m.Efforts = unique
	if m.DefaultEffort != "" {
		if len(m.Efforts) == 0 || !seenEffort[m.DefaultEffort] {
			return fmt.Errorf("model %q defaultEffort %q must be one of its efforts", m.Alias, m.DefaultEffort)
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

// ValidateSettings normalizes and validates the SQLite settings row.
func ValidateSettings(s *Settings) error {
	s.Name = strings.TrimSpace(s.Name)
	if s.Name == "" || len(s.Name) > 100 {
		return errors.New("serverName must be 1-100 characters")
	}
	origin, err := NormalizePublicOrigin(s.PublicOrigin)
	if err != nil {
		return fmt.Errorf("publicOrigin: %w", err)
	}
	s.PublicOrigin = origin
	s.OMPPath = strings.TrimSpace(s.OMPPath)
	if s.OMPPath == "" {
		return errors.New("ompPath must not be empty")
	}
	if strings.ContainsRune(s.OMPPath, os.PathSeparator) && !filepath.IsAbs(s.OMPPath) {
		return errors.New("ompPath must be absolute when it contains a path separator")
	}
	if filepath.IsAbs(s.OMPPath) {
		if _, err := os.Stat(s.OMPPath); err != nil {
			return fmt.Errorf("ompPath: %w", err)
		}
	}
	if err := ValidateLimits(s.Limits); err != nil {
		return err
	}
	return nil
}

// NormalizePublicOrigin validates and canonicalizes an HTTP origin reachable
// from the LAN. Loopback, wildcard, and localhost hosts are rejected because
// devices pair and connect over the trusted LAN.
func NormalizePublicOrigin(raw string) (string, error) {
	u, err := url.Parse(strings.TrimSpace(raw))
	if err != nil {
		return "", err
	}
	if u.Scheme != "http" {
		return "", errors.New("must use http")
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
	if host == "localhost" || strings.HasSuffix(host, ".localhost") {
		return "", errors.New("must be reachable from the LAN, not localhost")
	}
	if ip := net.ParseIP(host); ip != nil {
		if ip.IsLoopback() {
			return "", errors.New("must be reachable from the LAN, not a loopback address")
		}
		if ip.IsUnspecified() {
			return "", errors.New("must be reachable from the LAN, not a wildcard address")
		}
	}
	port := u.Port()
	if port != "" {
		p, err := net.LookupPort("tcp", port)
		if err != nil || p < 1 || p > 65535 {
			return "", errors.New("invalid port")
		}
	}
	origin := "http://" + FormatHost(host)
	if port != "" {
		origin = "http://" + net.JoinHostPort(host, port)
	}
	return origin, nil
}

// ValidateDeviceListen validates the plaintext device/worker listener address.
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

// ValidateAdminListen requires an explicit numeric loopback address for the
// plaintext admin listener. Wildcards, LAN IPs, and hostnames are rejected.
func ValidateAdminListen(listen string) error {
	host, portStr, err := net.SplitHostPort(listen)
	if err != nil {
		return fmt.Errorf("adminListen must be host:port: %w", err)
	}
	port, err := net.LookupPort("tcp", portStr)
	if err != nil || port < 1 || port > 65535 {
		return fmt.Errorf("adminListen port %q is invalid", portStr)
	}
	if host == "" {
		return errors.New("adminListen must bind an explicit numeric loopback address such as 127.0.0.1:8080; wildcard addresses are not allowed")
	}
	ip := net.ParseIP(host)
	if ip == nil {
		return fmt.Errorf("adminListen must use a numeric loopback address (e.g. 127.0.0.1:8080 or [::1]:8080), got host %q", host)
	}
	if !ip.IsLoopback() {
		return fmt.Errorf("adminListen must be loopback-only, got %q", host)
	}
	return nil
}

// ListenAddressConflict reports whether the two host:port values would bind
// the same address, including wildcard/loopback overlaps on the same port.
func ListenAddressConflict(listen, other string) bool {
	host, port, err := net.SplitHostPort(listen)
	if err != nil {
		return false
	}
	otherHost, otherPort, err := net.SplitHostPort(other)
	if err != nil || port != otherPort {
		return false
	}
	if host == "" || otherHost == "" {
		return true
	}
	aip := net.ParseIP(host)
	bip := net.ParseIP(otherHost)
	if aip != nil && bip != nil {
		return aip.IsUnspecified() || bip.IsUnspecified() || aip.Equal(bip)
	}
	return strings.EqualFold(host, otherHost)
}

// DerivePublicOrigin builds the initial HTTP origin for the device listener.
// Wildcard or loopback listeners use the first usable LAN IPv4 address so the
// QR origin is reachable from devices on the trusted LAN.
func DerivePublicOrigin(listen string) (string, error) {
	host, port, err := net.SplitHostPort(listen)
	if err != nil {
		return "", err
	}
	originHost := strings.TrimSpace(host)
	switch {
	case originHost == "" || originHost == "0.0.0.0" || originHost == "::":
		originHost = lanIPv4()
	case strings.EqualFold(originHost, "localhost"):
		originHost = lanIPv4()
	default:
		if ip := net.ParseIP(originHost); ip != nil {
			if ip.IsUnspecified() || ip.IsLoopback() {
				originHost = lanIPv4()
			} else {
				originHost = ip.String()
			}
		}
	}
	if originHost == "" {
		originHost = "127.0.0.1"
	}
	if port == "80" {
		return "http://" + FormatHost(originHost), nil
	}
	return "http://" + net.JoinHostPort(originHost, port), nil
}

func lanIPv4() string {
	ifaces, err := net.Interfaces()
	if err != nil {
		return "127.0.0.1"
	}
	sort.Slice(ifaces, func(i, j int) bool { return ifaces[i].Index < ifaces[j].Index })
	var fallback string
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}
		for _, addr := range addrs {
			var ip net.IP
			switch v := addr.(type) {
			case *net.IPNet:
				ip = v.IP
			case *net.IPAddr:
				ip = v.IP
			}
			if ip == nil || ip.To4() == nil || ip.IsLoopback() || ip.IsLinkLocalUnicast() {
				continue
			}
			if ipv4 := ip.To4(); ipv4 != nil {
				if ipv4.IsPrivate() {
					return ipv4.String()
				}
				if fallback == "" {
					fallback = ipv4.String()
				}
			}
		}
	}
	if fallback != "" {
		return fallback
	}
	return "127.0.0.1"
}

// FormatHost wraps IPv6 literals in brackets for URL rendering.
func FormatHost(host string) string {
	if ip := net.ParseIP(host); ip != nil && ip.To4() == nil {
		return "[" + host + "]"
	}
	return host
}
