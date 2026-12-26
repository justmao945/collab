package api

import (
	"context"
	"errors"
	"net/http"
	"strconv"
	"strings"
	"time"

	"collab/server/internal/config"
	"collab/server/internal/idgen"
	"collab/server/internal/model"
	"collab/server/internal/store"
)

func (s *Server) routeAdmin(w http.ResponseWriter, r *http.Request) {
	if !s.adminHeaderOK(r) {
		writeError(w, 403, "forbidden", "missing X-Collab-Admin header")
		return
	}
	path := r.URL.Path
	switch path {
	case "/admin/api/session":
		s.handleAdminSession(w, r)
		return
	case "/admin/api/session/logout":
		if r.Method != "POST" {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		http.SetCookie(w, &http.Cookie{
			Name: "collab_admin", Value: "", Path: "/", MaxAge: -1, HttpOnly: true, Secure: true, SameSite: http.SameSiteStrictMode,
		})
		writeJSON(w, 200, map[string]any{"authenticated": false})
		return
	}
	if !s.adminAuthorized(r) {
		if s.cfg.Admin.Mode == config.AdminModeLoopback {
			writeError(w, 403, "forbidden", "admin API is loopback-only in loopback mode")
		} else {
			writeError(w, 401, "unauthorized", "admin authentication required")
		}
		return
	}

	switch path {
	case "/admin/api/overview":
		if r.Method != "GET" {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		s.handleAdminOverview(w, r)
	case "/admin/api/projects":
		if r.Method != "GET" {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		s.handleAdminProjects(w, r)
	case "/admin/api/models":
		if r.Method != "GET" {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		writeJSON(w, 200, map[string]any{"models": s.adminModels()})
	case "/admin/api/pairing":
		switch r.Method {
		case "GET":
			s.handleAdminPairingList(w, r)
		case "POST":
			s.handleAdminPairingCreate(w, r)
		default:
			writeError(w, 405, "method_not_allowed", "method not allowed")
		}
	case "/admin/api/devices":
		if r.Method != "GET" {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		s.handleAdminDevices(w, r)
	case "/admin/api/workers":
		if r.Method != "GET" {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		s.handleListWorkers(w, r)
	case "/admin/api/profiles":
		switch r.Method {
		case "GET":
			s.handleListProfiles(w, r)
		case "POST":
			s.handleCreateProfile(w, r)
		default:
			writeError(w, 405, "method_not_allowed", "method not allowed")
		}
	case "/admin/api/settings":
		if r.Method != "GET" {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		s.handleAdminSettings(w, r)
	case "/admin/api/logs":
		if r.Method != "GET" {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		s.handleAdminLogs(w, r)
	default:
		if strings.HasPrefix(path, "/admin/api/pairing/") {
			rest := strings.TrimPrefix(path, "/admin/api/pairing/")
			code := strings.TrimSuffix(rest, "/revoke")
			if code == "" || strings.Contains(code, "/") {
				writeError(w, 404, "not_found", "not found")
				return
			}
			if r.Method != "DELETE" && !(r.Method == "POST" && strings.HasSuffix(rest, "/revoke")) {
				writeError(w, 405, "method_not_allowed", "method not allowed")
				return
			}
			if !s.pairing.Revoke(code) {
				writeError(w, 404, "pairing_code_not_found", "pairing code not found")
				return
			}
			s.log("info", "pairing", "pairing code revoked")
			writeJSON(w, 200, map[string]any{"revoked": true})
			return
		}
		if strings.HasPrefix(path, "/admin/api/devices/") {
			rest := strings.TrimPrefix(path, "/admin/api/devices/")
			parts := strings.Split(rest, "/")
			if len(parts) != 2 || parts[0] == "" || r.Method != "POST" {
				writeError(w, 404, "not_found", "not found")
				return
			}
			switch parts[1] {
			case "revoke":
				s.handleAdminRevokeDevice(w, r, parts[0])
			case "disconnect":
				s.handleAdminDisconnectDevice(w, r, parts[0])
			default:
				writeError(w, 404, "not_found", "not found")
			}
			return
		}
		if strings.HasPrefix(path, "/admin/api/workers/") {
			rest := strings.TrimPrefix(path, "/admin/api/workers/")
			parts := strings.Split(rest, "/")
			if parts[0] == "" {
				writeError(w, 404, "not_found", "not found")
				return
			}
			if len(parts) == 1 {
				if r.Method != "GET" {
					writeError(w, 405, "method_not_allowed", "method not allowed")
					return
				}
				s.handleAdminWorkerDetail(w, r, parts[0])
				return
			}
			if len(parts) == 2 && r.Method == "POST" {
				switch parts[1] {
				case "steer":
					s.handleAdminSteer(w, r, parts[0])
				case "abort":
					s.handleAdminAbort(w, r, parts[0])
				default:
					writeError(w, 404, "not_found", "not found")
				}
				return
			}
			writeError(w, 404, "not_found", "not found")
			return
		}
		if strings.HasPrefix(path, "/admin/api/profiles/") {
			id := strings.TrimPrefix(path, "/admin/api/profiles/")
			if id == "" || strings.Contains(id, "/") {
				writeError(w, 404, "not_found", "not found")
				return
			}
			switch r.Method {
			case "PUT":
				s.handleUpdateProfile(w, r, id)
			case "DELETE":
				s.handleArchiveProfile(w, r, id)
			default:
				writeError(w, 405, "method_not_allowed", "method not allowed")
			}
			return
		}
		writeError(w, 404, "not_found", "not found")
	}
}

func (s *Server) handleAdminSession(w http.ResponseWriter, r *http.Request) {
	if s.cfg.Admin.Mode == config.AdminModeLoopback && !s.adminLoopbackRemote(r) {
		writeError(w, 403, "forbidden", "admin API is loopback-only in loopback mode")
		return
	}
	switch r.Method {
	case "GET":
		writeJSON(w, 200, map[string]any{
			"mode":          s.cfg.Admin.Mode,
			"authenticated": s.adminAuthorized(r),
			"serverName":    s.cfg.Name,
			"version":       Version,
		})
	case "POST":
		if s.cfg.Admin.Mode == config.AdminModeLoopback {
			writeJSON(w, 200, map[string]any{"authenticated": true, "mode": s.cfg.Admin.Mode})
			return
		}
		var req struct {
			Token string `json:"token"`
		}
		if err := decodeBody(r, &req, 4096); err != nil {
			status, code, msg := decodeErrorStatus(err)
			writeError(w, status, code, msg)
			return
		}
		if !constantTimeEqual(strings.TrimSpace(req.Token), s.cfg.Admin.Token) {
			s.log("warning", "admin", "admin login failed")
			writeError(w, 401, "invalid_admin_token", "invalid admin token")
			return
		}
		http.SetCookie(w, &http.Cookie{
			Name:     "collab_admin",
			Value:    s.adminSessionCookieValue(),
			Path:     "/",
			MaxAge:   7 * 24 * 3600,
			HttpOnly: true,
			Secure:   true,
			SameSite: http.SameSiteStrictMode,
		})
		s.log("info", "admin", "admin session started")
		writeJSON(w, 200, map[string]any{"authenticated": true, "mode": s.cfg.Admin.Mode})
	default:
		writeError(w, 405, "method_not_allowed", "method not allowed")
	}
}

func (s *Server) adminModels() []model.AdminModel {
	out := make([]model.AdminModel, 0, len(s.cfg.Models))
	for _, m := range s.cfg.Models {
		efforts := m.Efforts
		if efforts == nil {
			efforts = []string{}
		}
		out = append(out, model.AdminModel{
			CatalogModel: model.CatalogModel{
				Alias: m.Alias, Name: m.Name, Provider: m.Provider, ModelID: m.ModelID,
				Efforts: append([]string(nil), efforts...), DefaultEffort: m.DefaultEffort,
			},
			MaxToolPolicy: m.MaxToolPolicy,
		})
	}
	return out
}

func (s *Server) adminProjectDetails() ([]model.ProjectDetail, error) {
	out := make([]model.ProjectDetail, 0, len(s.cfg.Projects))
	for _, p := range s.cfg.Projects {
		active, err := s.st.CountActiveWorkers(p.ID)
		if err != nil {
			return nil, err
		}
		out = append(out, model.ProjectDetail{
			ID: p.ID, Name: p.Name, Root: p.Root, AllowWrite: p.AllowWrite,
			MaxWorkers: p.MaxWorkers, DefaultProfileID: p.DefaultProfileID, ActiveWorkers: active,
		})
	}
	return out, nil
}

func (s *Server) handleAdminOverview(w http.ResponseWriter, r *http.Request) {
	profiles, err := s.st.ListProfiles()
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load overview")
		return
	}
	workers, err := s.st.ListWorkers()
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load overview")
		return
	}
	devices, err := s.st.ListDevices()
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load overview")
		return
	}
	epoch, headSeq, oldestSeq, err := s.st.Meta()
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load overview")
		return
	}
	byStatus := map[string]int{}
	for _, wk := range workers {
		byStatus[wk.Status]++
	}
	activeProfiles := 0
	for _, p := range profiles {
		if !p.Archived {
			activeProfiles++
		}
	}
	activeDevices := 0
	connectedDevices := 0
	for _, d := range devices {
		if d.RevokedAt == "" {
			activeDevices++
			if s.hub.Connected(d.ID) {
				connectedDevices++
			}
		}
	}
	writeJSON(w, 200, map[string]any{
		"serverName":       s.cfg.Name,
		"version":          Version,
		"startedAt":        s.started.Format(time.RFC3339),
		"projects":         len(s.cfg.Projects),
		"models":           len(s.cfg.Models),
		"profiles":         activeProfiles,
		"archivedProfiles": len(profiles) - activeProfiles,
		"workers":          len(workers),
		"workersByStatus":  byStatus,
		"devices":          len(devices),
		"activeDevices":    activeDevices,
		"connectedDevices": connectedDevices,
		"epoch":            epoch,
		"headSeq":          headSeq,
		"oldestSeq":        oldestSeq,
		"eventRetention":   s.cfg.Limits.EventRetention,
	})
}

func (s *Server) handleAdminProjects(w http.ResponseWriter, r *http.Request) {
	projects, err := s.adminProjectDetails()
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load projects")
		return
	}
	writeJSON(w, 200, map[string]any{"projects": projects})
}

func (s *Server) pairingViews() ([]pairingView, error) {
	codes := s.pairing.List()
	out := make([]pairingView, 0, len(codes))
	for _, c := range codes {
		v, err := buildPairingView(c.Code, c.ExpiresAt, s.cfg.PublicOrigin, s.tlsInfo.Info.SPKI, s.cfg.Name)
		if err != nil {
			return nil, err
		}
		out = append(out, v)
	}
	return out, nil
}

func (s *Server) handleAdminPairingList(w http.ResponseWriter, r *http.Request) {
	views, err := s.pairingViews()
	if err != nil {
		writeError(w, 500, "internal_error", "failed to encode pairing QR")
		return
	}
	writeJSON(w, 200, map[string]any{
		"serverName": s.cfg.Name,
		"origin":     s.cfg.PublicOrigin,
		"spki":       s.tlsInfo.Info.SPKI,
		"codes":      views,
	})
}

func (s *Server) handleAdminPairingCreate(w http.ResponseWriter, r *http.Request) {
	code, ok := s.pairing.Create()
	if !ok {
		writeError(w, 409, "pairing_limit_reached", "too many active pairing codes")
		return
	}
	view, err := buildPairingView(code.Code, code.ExpiresAt, s.cfg.PublicOrigin, s.tlsInfo.Info.SPKI, s.cfg.Name)
	if err != nil {
		writeError(w, 500, "internal_error", "failed to encode pairing QR")
		return
	}
	s.log("info", "pairing", "pairing code created")
	writeJSON(w, 201, view)
}

func (s *Server) handleAdminDevices(w http.ResponseWriter, r *http.Request) {
	devices, err := s.st.ListDevices()
	if err != nil {
		writeError(w, 500, "internal_error", "failed to list devices")
		return
	}
	if devices == nil {
		devices = []model.Device{}
	}
	for i := range devices {
		devices[i].Connected = s.hub.Connected(devices[i].ID)
	}
	writeJSON(w, 200, map[string]any{"devices": devices})
}

func (s *Server) handleAdminRevokeDevice(w http.ResponseWriter, r *http.Request, id string) {
	dev, err := s.st.RevokeDevice(id)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, 404, "device_not_found", "device not found")
		return
	}
	if err != nil {
		writeError(w, 500, "internal_error", "failed to revoke device")
		return
	}
	s.hub.DisconnectDevice(id)
	dev.Connected = false
	s.log("info", "device", "device revoked: "+id)
	writeJSON(w, 200, dev)
}

func (s *Server) handleAdminDisconnectDevice(w http.ResponseWriter, r *http.Request, id string) {
	dev, err := s.st.GetDevice(id)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, 404, "device_not_found", "device not found")
		return
	}
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load device")
		return
	}
	n := s.hub.DisconnectDevice(id)
	dev.Connected = false
	s.log("info", "device", "device disconnected: "+id)
	writeJSON(w, 200, map[string]any{"device": dev, "disconnected": n})
}

func (s *Server) handleAdminWorkerDetail(w http.ResponseWriter, r *http.Request, id string) {
	rec, err := s.st.GetWorker(id)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, 404, "worker_not_found", "worker not found")
		return
	}
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load worker")
		return
	}
	model.NormalizeWorker(&rec.Worker)
	steers, err := s.st.ListWorkerSteers(id)
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load worker steers")
		return
	}
	writeJSON(w, 200, map[string]any{"worker": rec.Worker, "steers": steers})
}

func (s *Server) handleAdminSteer(w http.ResponseWriter, r *http.Request, id string) {
	var req struct {
		Message string `json:"message"`
	}
	if err := decodeBody(r, &req, s.cfg.Limits.MaxRequestBytes); err != nil {
		status, code, msg := decodeErrorStatus(err)
		writeError(w, status, code, msg)
		return
	}
	if strings.TrimSpace(req.Message) == "" {
		writeError(w, 400, "invalid_request", "message is required")
		return
	}
	if int64(len(req.Message)) > s.cfg.Limits.MaxMessageBytes {
		writeError(w, 413, "message_too_large", "message exceeds size limit")
		return
	}
	rec, err := s.st.GetWorker(id)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, 404, "worker_not_found", "worker not found")
		return
	}
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load worker")
		return
	}
	worker, err := s.runnerFor(rec).Steer(context.Background(), idgen.RequestID(), req.Message)
	if err != nil {
		s.writeRunnerError(w, "steer", err)
		return
	}
	writeJSON(w, 200, worker)
}

func (s *Server) handleAdminAbort(w http.ResponseWriter, r *http.Request, id string) {
	rec, err := s.st.GetWorker(id)
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, 404, "worker_not_found", "worker not found")
		return
	}
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load worker")
		return
	}
	worker, err := s.runnerFor(rec).Abort(context.Background())
	if err != nil {
		s.writeRunnerError(w, "abort", err)
		return
	}
	writeJSON(w, 200, worker)
}

func (s *Server) handleAdminSettings(w http.ResponseWriter, r *http.Request) {
	projects, err := s.adminProjectDetails()
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load settings")
		return
	}
	epoch, headSeq, _, err := s.st.Meta()
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load settings")
		return
	}
	writeJSON(w, 200, map[string]any{
		"serverName":   s.cfg.Name,
		"version":      Version,
		"listen":       s.cfg.Listen,
		"publicOrigin": s.cfg.PublicOrigin,
		"dataDir":      s.cfg.DataDir,
		"ompPath":      s.cfg.OMPPath,
		"startedAt":    s.started.Format(time.RFC3339),
		"epoch":        epoch,
		"headSeq":      headSeq,
		"admin": map[string]any{
			"mode":            s.cfg.Admin.Mode,
			"tokenConfigured": s.cfg.AdminTokenConfigured(),
		},
		"tls":      s.tlsInfo.Info,
		"projects": projects,
		"models":   s.adminModels(),
		"limits":   s.cfg.Limits,
	})
}

func (s *Server) handleAdminLogs(w http.ResponseWriter, r *http.Request) {
	limit := 200
	if v := strings.TrimSpace(r.URL.Query().Get("limit")); v != "" {
		n, err := strconv.Atoi(v)
		if err != nil || n < 1 {
			writeError(w, 400, "invalid_request", "limit must be a positive integer")
			return
		}
		limit = n
	}
	if limit > 1000 {
		limit = 1000
	}
	logs, err := s.st.ListLogs(limit)
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load logs")
		return
	}
	if logs == nil {
		logs = []model.LogEntry{}
	}
	writeJSON(w, 200, map[string]any{"logs": logs})
}
