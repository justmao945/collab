package channel

import (
	"errors"
	"strconv"
	"strings"
	"unicode/utf8"
)

// WebSocket close codes for the sealed channel protocol.
const (
	CloseBadFrame          = 4400
	CloseAuthFailed        = 4401
	CloseUnknownNode       = 4404
	CloseFrameTooLarge     = 4409
	CloseCryptoFailed      = 4410
	CloseTooManyConnection = 4429
	CloseNodeOffline       = 4500
	CloseNodeReplaced      = 4501
)

var (
	ErrBadFrame      = errors.New("channel: malformed frame")
	ErrAuth          = errors.New("channel: authentication failed")
	ErrWrongNode     = errors.New("channel: node id mismatch")
	ErrBadVersion    = errors.New("channel: unsupported sealed frame version")
	ErrReplay        = errors.New("channel: replayed or out-of-order sequence")
	ErrFrameTooLarge = errors.New("channel: sealed frame too large")
	ErrClosed        = errors.New("channel: connection closed")
)

// CloseError carries a protocol close code. Server and client paths return it
// (or a wrapped value) so callers can react to typed close codes.
type CloseError struct {
	Code   int
	Reason string
}

func (e *CloseError) Error() string {
	if e.Reason == "" {
		return "channel: closed with code " + strconv.Itoa(e.Code)
	}
	return "channel: closed with code " + strconv.Itoa(e.Code) + ": " + e.Reason
}

// ErrorCode returns the typed close code in err, or 0 when err is not a close
// error.
func ErrorCode(err error) int {
	if err == nil {
		return 0
	}
	var ce *CloseError
	if errors.As(err, &ce) {
		return ce.Code
	}
	return 0
}

var mappedCloseCodes = map[int]bool{
	CloseBadFrame:          true,
	CloseAuthFailed:        true,
	CloseUnknownNode:       true,
	CloseFrameTooLarge:     true,
	CloseCryptoFailed:      true,
	CloseTooManyConnection: true,
	CloseNodeOffline:       true,
	CloseNodeReplaced:      true,
}

// CloseReason encodes a close code into the short text used on relay control
// messages. Mapped protocol codes travel as their decimal string; other closes
// travel as their short reason text and are mapped to 1000 by the relay.
func CloseReason(code int, reason string) string {
	if mappedCloseCodes[code] {
		return strconv.Itoa(code)
	}
	reason = strings.TrimSpace(reason)
	if reason == "" {
		return "closed"
	}
	if utf8.RuneCountInString(reason) > 100 {
		r := []rune(reason)
		reason = string(r[:100])
	}
	return reason
}

// ParseCloseReason maps a relay close reason back to a WebSocket close code.
// "auth" (open rejection) maps to 4401; decimal mapped codes map exactly;
// everything else maps to 1000.
func ParseCloseReason(reason string) (int, bool) {
	reason = strings.TrimSpace(reason)
	if reason == "auth" {
		return CloseAuthFailed, true
	}
	if n, err := strconv.Atoi(reason); err == nil && mappedCloseCodes[n] {
		return n, true
	}
	return 0, false
}
