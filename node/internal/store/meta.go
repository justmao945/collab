package store

import (
	"database/sql"
	"fmt"
)

// Meta returns the current event epoch, head sequence, and oldest retained seq.
func (s *Store) Meta() (epoch string, headSeq, oldestSeq int64, err error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	epoch = s.epoch
	var headVal string
	if err = s.db.QueryRow("SELECT COALESCE((SELECT value FROM meta WHERE key='head_seq'), '0')").Scan(&headVal); err != nil {
		return "", 0, 0, err
	}
	if _, err = fmt.Sscanf(headVal, "%d", &headSeq); err != nil {
		return "", 0, 0, err
	}
	var minSeq sql.NullInt64
	if err = s.db.QueryRow("SELECT MIN(seq) FROM events").Scan(&minSeq); err != nil {
		return "", 0, 0, err
	}
	if minSeq.Valid {
		oldestSeq = minSeq.Int64
	} else {
		oldestSeq = headSeq + 1
	}
	return epoch, headSeq, oldestSeq, nil
}
