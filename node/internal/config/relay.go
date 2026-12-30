package config

import (
	"encoding/base64"
	"errors"
	"fmt"
	"net"
	"net/url"
	"strconv"
	"strings"
)

// RelayConfig is the optional desktop-authored "relay" block. Presence enables
// the Node's outbound public relay control connection.
type RelayConfig struct {
	URL    string `json:"url"`
	Secret string `json:"secret"`
}

// DecodeSecret strictly decodes the relay secret: canonical standard base64
// with padding encoding exactly 32 bytes.
func (r RelayConfig) DecodeSecret() ([]byte, error) {
	if r.Secret == "" {
		return nil, errors.New("secret is required")
	}
	if strings.ContainsAny(r.Secret, " \t\r\n") {
		return nil, errors.New("secret must be canonical standard base64 without whitespace")
	}
	b, err := base64.StdEncoding.Strict().DecodeString(r.Secret)
	if err != nil {
		return nil, errors.New("secret must be standard base64 with padding")
	}
	if len(b) != 32 {
		return nil, errors.New("secret must encode exactly 32 bytes")
	}
	if base64.StdEncoding.EncodeToString(b) != r.Secret {
		return nil, errors.New("secret must be canonical standard base64")
	}
	return b, nil
}

func validateRelayConfig(r *RelayConfig) error {
	if r == nil {
		return nil
	}
	if err := validateRelayURL(r.URL); err != nil {
		return err
	}
	if _, err := r.DecodeSecret(); err != nil {
		return fmt.Errorf("relay.secret: %w", err)
	}
	return nil
}

func validateRelayURL(raw string) error {
	if raw == "" {
		return errors.New("relay.url is required")
	}
	if raw != strings.TrimSpace(raw) || hasControlChars(raw) {
		return errors.New("relay.url must not contain whitespace or control characters")
	}
	u, err := url.Parse(raw)
	if err != nil {
		return fmt.Errorf("relay.url: %w", err)
	}
	if u.Scheme != "ws" {
		return errors.New("relay.url must use ws://")
	}
	if u.Opaque != "" || u.User != nil || u.Path != "" || u.RawPath != "" ||
		u.ForceQuery || u.RawQuery != "" || u.Fragment != "" || u.RawFragment != "" {
		return errors.New("relay.url must be ws://HOST:PORT with no path, query, fragment, or userinfo")
	}
	host, port, err := net.SplitHostPort(u.Host)
	if err != nil || host == "" || port == "" {
		return errors.New("relay.url must include host:port")
	}
	n, err := strconv.Atoi(port)
	if err != nil || n < 1 || n > 65535 {
		return fmt.Errorf("relay.url port %q is invalid", port)
	}
	if net.ParseIP(host) == nil && !regexpHost.MatchString(host) && !strings.EqualFold(host, "localhost") {
		return fmt.Errorf("relay.url host %q is invalid", host)
	}
	return nil
}
