package provider

import (
	"context"
	"errors"
	"math/rand/v2"
	"net/http"
	"strconv"
	"strings"
	"time"
)

// Fixed internal retry limits: bounded exponential backoff, at most five
// attempts, and at most 90 seconds of total wait.
const (
	MaxRetryAttempts     = 5
	RetryMaxTotal        = 90 * time.Second
	RetryMaxAfter        = 60 * time.Second
	DefaultRetryBaseWait = 2 * time.Second
)

// Test seams for retry timing; production keeps the fixed defaults above.
var (
	retryBaseWait = DefaultRetryBaseWait
	retryTotalCap = RetryMaxTotal
	retryJitterOn = true
)

// Failure classes surfaced in bounded errors and Worker stats.
const (
	ClassRateLimited    = "rate_limited"
	ClassServerError    = "server_error"
	ClassNetwork        = "network"
	ClassAuth           = "auth"
	ClassInvalidRequest = "invalid_request"
	ClassRedirect       = "redirect"
	ClassProtocol       = "protocol"
	ClassContextLost    = "context_lost"
)

// FailureClass returns the bounded error class for err, or "" when none.
func FailureClass(err error) string {
	if err == nil {
		return ""
	}
	var perr *Error
	if errors.As(err, &perr) {
		if perr.Class != "" {
			return perr.Class
		}
		if perr.Status > 0 {
			class, _ := classifyStatus(perr.Status)
			return class
		}
		return ClassProtocol
	}
	if IsRetryable(err) {
		return ClassNetwork
	}
	return ClassProtocol
}

func (e *Error) effectiveClass() string {
	if e.Class != "" {
		return e.Class
	}
	if e.Status > 0 {
		class, _ := classifyStatus(e.Status)
		return class
	}
	return ClassProtocol
}

// IsRetryable reports whether err is a transient provider failure eligible for
// bounded retry (429, 5xx, network/connection errors, or a pre-token stall).
func IsRetryable(err error) bool {
	if err == nil {
		return false
	}
	var perr *Error
	if errors.As(err, &perr) {
		if perr.Exhausted {
			return false
		}
		switch perr.effectiveClass() {
		case ClassRateLimited, ClassServerError, ClassNetwork:
			return true
		default:
			return false
		}
	}
	if errors.Is(err, context.Canceled) || errors.Is(err, context.DeadlineExceeded) {
		return false
	}
	lower := strings.ToLower(err.Error())
	for _, hint := range []string{"connection", "timeout", "timed out", "network", "temporary", "reset by peer", "broken pipe"} {
		if strings.Contains(lower, hint) {
			return true
		}
	}
	return false
}

// RetryAfterOf extracts an explicit Retry-After duration from err, bounded to
// 60 seconds.
func RetryAfterOf(err error) time.Duration {
	d, _ := retryAfterInfo(err)
	return d
}

func retryAfterInfo(err error) (time.Duration, bool) {
	var perr *Error
	if !errors.As(err, &perr) {
		return 0, false
	}
	if !perr.RetryAfterSet && perr.RetryAfter <= 0 {
		return 0, false
	}
	d := perr.RetryAfter
	if d < 0 {
		d = 0
	}
	if d > RetryMaxAfter {
		d = RetryMaxAfter
	}
	return d, true
}

// RetryDelayForError honors an explicit Retry-After (including zero) before
// falling back to bounded exponential backoff with jitter.
func RetryDelayForError(attempt int, err error) time.Duration {
	if d, ok := retryAfterInfo(err); ok {
		return d
	}
	return RetryDelay(attempt, 0)
}

// RetriesFromError returns how many provider retries already happened before
// err was final.
func RetriesFromError(err error) int {
	var perr *Error
	if errors.As(err, &perr) {
		return perr.Retries
	}
	return 0
}

// IsExhausted reports whether the provider client already spent its retry
// budget on err.
func IsExhausted(err error) bool {
	var perr *Error
	return errors.As(err, &perr) && perr.Exhausted
}

// ParseRetryAfter parses an HTTP Retry-After header value (seconds or date),
// clamped to RetryMaxAfter. Invalid values return 0.
func ParseRetryAfter(value string, now time.Time) time.Duration {
	value = strings.TrimSpace(value)
	if value == "" {
		return 0
	}
	if secs, err := strconv.Atoi(value); err == nil {
		if secs <= 0 {
			return 0
		}
		d := time.Duration(secs) * time.Second
		if d > RetryMaxAfter {
			d = RetryMaxAfter
		}
		return d
	}
	if at, err := http.ParseTime(value); err == nil {
		d := at.Sub(now)
		if d <= 0 {
			return 0
		}
		if d > RetryMaxAfter {
			d = RetryMaxAfter
		}
		return d
	}
	return 0
}

// RetryDelay computes the wait before retry attempt+1. attempt starts at 1 for
// the first failed request. A server Retry-After wins; otherwise exponential
// base*2^(attempt-1) with bounded jitter.
func RetryDelay(attempt int, retryAfter time.Duration) time.Duration {
	if retryAfter > 0 {
		if retryAfter > RetryMaxAfter {
			return RetryMaxAfter
		}
		return retryAfter
	}
	if attempt < 1 {
		attempt = 1
	}
	delay := retryBaseWait
	for i := 1; i < attempt && delay < RetryMaxTotal; i++ {
		delay *= 2
		if delay > RetryMaxTotal {
			delay = RetryMaxTotal
		}
	}
	if retryJitterOn && delay > 0 {
		// Jitter in [0.5, 1.0] so waits stay bounded and non-deterministic.
		half := delay / 2
		delay = half + time.Duration(rand.Int64N(int64(half)+1))
	}
	return delay
}

func classifyStatus(status int) (class string, retryable bool) {
	switch {
	case status == http.StatusTooManyRequests:
		return ClassRateLimited, true
	case status >= 500 && status <= 599:
		return ClassServerError, true
	case status >= 300 && status < 400:
		return ClassRedirect, false
	case status == http.StatusUnauthorized || status == http.StatusForbidden:
		return ClassAuth, false
	case status >= 400 && status < 500:
		return ClassInvalidRequest, false
	default:
		return ClassInvalidRequest, false
	}
}
