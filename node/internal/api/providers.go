package api

import (
	"errors"
	"fmt"
	"net/http"
	"strings"

	"collab/node/internal/provider"
	"collab/node/internal/store"
)

const providersPath = "/v1/providers"

type providerStatusResponse struct {
	ID         string `json:"id"`
	Name       string `json:"name"`
	Configured bool   `json:"configured"`
}

type providersResponse struct {
	Providers []providerStatusResponse `json:"providers"`
}

type providerKeyInput struct {
	APIKey string `json:"apiKey"`
}

// storeProviderKeyLookup resolves effective provider credentials from encrypted
// SQLite storage for every model round. Saved or cleared keys take effect
// without restarting the node.
func storeProviderKeyLookup(st *store.Store) func(providerID string) (string, error) {
	return func(providerID string) (string, error) {
		key, err := st.ProviderCredential(providerID)
		if errors.Is(err, store.ErrNotFound) {
			return "", nil
		}
		return key, err
	}
}

func (s *Node) handleListProviders(w http.ResponseWriter, r *http.Request) {
	configured, err := s.st.ProviderCredentialIDs()
	if err != nil {
		s.log("error", "config", "load provider credentials failed: "+providerCredentialFailure(err))
		writeError(w, 500, "internal_error", "failed to load providers")
		return
	}
	list := provider.Providers()
	out := make([]providerStatusResponse, 0, len(list))
	for _, p := range list {
		out = append(out, providerStatusResponse{
			ID:         p.ID,
			Name:       p.Name,
			Configured: configured[p.ID],
		})
	}
	writeJSON(w, 200, providersResponse{Providers: out})
}

func (s *Node) handleSetProviderKey(w http.ResponseWriter, r *http.Request, id string) {
	info, ok := provider.LookupProvider(id)
	if !ok {
		writeError(w, 404, "provider_not_found", "provider not found")
		return
	}
	var in providerKeyInput
	if err := decodeBody(r, &in, s.maxRequestBytes()); err != nil {
		status, code, msg := decodeErrorStatus(err)
		writeError(w, status, code, msg)
		return
	}
	key := strings.TrimSpace(in.APIKey)
	if key == "" {
		writeError(w, 400, "invalid_request", "apiKey is required")
		return
	}
	if len(key) > provider.MaxProviderKeyBytes {
		writeError(w, 400, "invalid_request", "apiKey is too long")
		return
	}
	if hasControlChars(key) {
		writeError(w, 400, "invalid_request", "apiKey contains invalid characters")
		return
	}
	if err := s.st.SetProviderCredential(id, key); err != nil {
		status, code, msg := providerCredentialErrorStatus(err)
		s.log("error", "config", fmt.Sprintf("save credential for %s failed: %s", id, providerCredentialFailure(err)))
		writeError(w, status, code, msg)
		return
	}
	s.log("info", "config", "provider credential saved: "+id)
	writeJSON(w, 200, providerStatusResponse{ID: info.ID, Name: info.Name, Configured: true})
}

func (s *Node) handleClearProviderKey(w http.ResponseWriter, r *http.Request, id string) {
	info, ok := provider.LookupProvider(id)
	if !ok {
		writeError(w, 404, "provider_not_found", "provider not found")
		return
	}
	if _, err := s.st.DeleteProviderCredential(id); err != nil {
		s.log("error", "config", fmt.Sprintf("clear credential for %s failed: %s", id, providerCredentialFailure(err)))
		writeError(w, 500, "internal_error", "failed to clear provider credential")
		return
	}
	s.log("info", "config", "provider credential cleared: "+id)
	writeJSON(w, 200, providerStatusResponse{ID: info.ID, Name: info.Name, Configured: false})
}

func hasControlChars(value string) bool {
	for i := range len(value) {
		if value[i] < 0x20 || value[i] == 0x7f {
			return true
		}
	}
	return false
}

func providerCredentialErrorStatus(err error) (int, string, string) {
	switch {
	case errors.Is(err, store.ErrInvalidCredential):
		return 400, "invalid_request", "apiKey is invalid"
	case errors.Is(err, store.ErrCredentialsKeyMissing),
		errors.Is(err, store.ErrCredentialsKeyInvalid),
		errors.Is(err, store.ErrCredentialDecrypt):
		return 500, "credentials_unavailable", "provider credential encryption key is unavailable or invalid"
	default:
		return 500, "internal_error", "failed to save provider credential"
	}
}

// providerCredentialFailure returns a static, secret-free diagnosis for logs.
func providerCredentialFailure(err error) string {
	switch {
	case errors.Is(err, store.ErrInvalidCredential):
		return "invalid_credential"
	case errors.Is(err, store.ErrCredentialsKeyMissing):
		return "key_missing"
	case errors.Is(err, store.ErrCredentialsKeyInvalid):
		return "key_invalid"
	case errors.Is(err, store.ErrCredentialDecrypt):
		return "decrypt_failed"
	default:
		return "internal_error"
	}
}
