package tools

import (
	"errors"
	"fmt"
	"html"
	"net"
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"time"
	"unicode/utf8"
)

var webToolTimeout = 15 * time.Second

const (
	maxFetchDownload   = 256 << 10
	maxFetchTextBytes  = 32 << 10
	maxWebResponseBody = 512 << 10
	maxWebRedirects    = 3
	webUserAgent       = "KaiwuCraft/0.1"
)

func isLoopbackHostName(host string) bool {
	h := strings.Trim(host, "[]")
	if strings.EqualFold(h, "localhost") {
		return true
	}
	ip := net.ParseIP(h)
	return ip != nil && ip.IsLoopback()
}

// validateWebURL accepts https URLs plus http loopback URLs (for local test
// services). Credentials in URLs are rejected so nothing secret can be logged
// or forwarded by accident.
func validateWebURL(raw string) (*url.URL, error) {
	raw = strings.TrimSpace(raw)
	if raw == "" {
		return nil, errors.New("url is required")
	}
	if len(raw) > 4096 {
		return nil, errors.New("url is too long")
	}
	if strings.ContainsAny(raw, "\r\n\t\x00") {
		return nil, errors.New("url contains invalid characters")
	}
	u, err := url.Parse(raw)
	if err != nil {
		return nil, errors.New("url is invalid")
	}
	if u.Host == "" || u.Opaque != "" {
		return nil, errors.New("url must include a host")
	}
	if u.User != nil {
		return nil, errors.New("url must not contain credentials")
	}
	switch u.Scheme {
	case "https":
	case "http":
		if !isLoopbackHostName(u.Hostname()) {
			return nil, errors.New("only https URLs are allowed (http is allowed only for loopback)")
		}
	default:
		return nil, errors.New("only https URLs are allowed")
	}
	return u, nil
}

func newWebHTTPClient() *http.Client {
	transport := http.DefaultTransport.(*http.Transport).Clone()
	transport.Proxy = http.ProxyFromEnvironment
	transport.DialContext = (&net.Dialer{Timeout: 10 * time.Second, KeepAlive: 30 * time.Second}).DialContext
	transport.TLSHandshakeTimeout = 10 * time.Second
	transport.ResponseHeaderTimeout = webToolTimeout
	return &http.Client{
		Timeout:   webToolTimeout,
		Transport: transport,
		CheckRedirect: func(req *http.Request, via []*http.Request) error {
			if len(via) >= maxWebRedirects {
				return errors.New("too many redirects")
			}
			if req.URL.Scheme != "https" {
				return errors.New("redirect to non-https URL is not allowed")
			}
			if req.URL.User != nil || req.URL.Host == "" {
				return errors.New("unsafe redirect target")
			}
			return nil
		},
	}
}

var (
	scriptStylePattern = regexp.MustCompile(`(?is)<(script|style)\b[^>]*>.*?</(script|style)\s*>`)
	htmlCommentPattern = regexp.MustCompile(`(?s)<!--.*?-->`)
	htmlTagPattern     = regexp.MustCompile(`(?s)<[^>]*>`)
	inlineSpacePattern = regexp.MustCompile(`[ \t\r\f\v]+`)
)

// extractHTMLText strips scripts/styles/tags and collapses whitespace,
// returning plain text bounded to maxBytes.
func extractHTMLText(raw string) string {
	text := scriptStylePattern.ReplaceAllString(raw, " ")
	text = htmlCommentPattern.ReplaceAllString(text, " ")
	text = htmlTagPattern.ReplaceAllString(text, " ")
	text = html.UnescapeString(text)
	lines := strings.Split(text, "\n")
	out := make([]string, 0, len(lines))
	blank := false
	for _, line := range lines {
		line = strings.TrimSpace(inlineSpacePattern.ReplaceAllString(line, " "))
		if line == "" {
			if !blank && len(out) > 0 {
				out = append(out, "")
			}
			blank = true
			continue
		}
		blank = false
		out = append(out, line)
	}
	return strings.TrimSpace(strings.Join(out, "\n"))
}

func truncateWebText(s string, max int) string {
	if len(s) <= max {
		return s
	}
	cut := max
	for cut > 0 && !utf8.RuneStart(s[cut]) {
		cut--
	}
	return s[:cut]
}

func truncateWebRunes(s string, max int) string {
	s = strings.TrimSpace(s)
	if utf8.RuneCountInString(s) <= max {
		return s
	}
	runes := []rune(s)
	return string(runes[:max])
}

func collapseSnippet(s string) string {
	s = strings.ReplaceAll(s, "\r", " ")
	s = strings.ReplaceAll(s, "\n", " ")
	s = inlineSpacePattern.ReplaceAllString(s, " ")
	s = strings.Join(strings.Fields(s), " ")
	return truncateWebRunes(s, 300)
}

func sanitizeWebSecret(message, secret string) string {
	if secret == "" {
		return message
	}
	return strings.ReplaceAll(message, secret, "[redacted]")
}

func webErrorMessage(err error, secret string) error {
	if err == nil {
		return nil
	}
	msg := sanitizeWebSecret(err.Error(), secret)
	if len(msg) > 300 {
		msg = msg[:300] + "…"
	}
	return errors.New(msg)
}

func webStatusError(status int, secret string) error {
	msg := fmt.Sprintf("upstream returned HTTP %d", status)
	_ = secret
	return errors.New(msg)
}
