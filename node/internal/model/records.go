package model

// Device is one paired Android device record. Only token hashes are stored.
type Device struct {
	ID         string `json:"id"`
	Name       string `json:"name"`
	TokenHash  string `json:"tokenHash,omitempty"`
	CreatedAt  string `json:"createdAt"`
	LastSeenAt string `json:"lastSeenAt"`
	RevokedAt  string `json:"revokedAt"`
}

// WorkerSteer is one accepted and optionally applied steer.
type WorkerSteer struct {
	RequestID  string `json:"requestId"`
	WorkerID   string `json:"workerId"`
	Message    string `json:"message"`
	AcceptedAt string `json:"acceptedAt"`
	AppliedAt  string `json:"appliedAt"`
}

// IdempotencyRecord is a completed or in-flight request record. In-flight
// records are process-memory only; completed ones live in the task file.
type IdempotencyRecord struct {
	RequestID   string
	Action      string
	RequestHash string
	StatusCode  int
	Response    []byte
	Completed   bool
}
