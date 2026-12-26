package api

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"net/http"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/gorilla/websocket"

	"collab/node/internal/idgen"
	"collab/node/internal/model"
	"collab/node/internal/provider"
	"collab/node/internal/store"
)

func (s *Node) routeDevice(w http.ResponseWriter, r *http.Request, dev model.Device) {
	path := r.URL.Path
	switch path {
	case "/v1/node":
		switch r.Method {
		case "GET":
			s.handleGetNode(w, r)
		case "PUT":
			s.handleUpdateNode(w, r)
		default:
			writeError(w, 405, "method_not_allowed", "method not allowed")
		}
	case "/v1/projects":
		switch r.Method {
		case "GET":
			s.handleListProjects(w, r)
		case "POST":
			s.handleCreateProject(w, r)
		default:
			writeError(w, 405, "method_not_allowed", "method not allowed")
		}
	case "/v1/projects/read":
		if r.Method != "POST" {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		s.handleProjectRead(w, r)
	case "/v1/models":
		switch r.Method {
		case "GET":
			s.handleListModels(w, r)
		case "POST":
			s.handleCreateModel(w, r)
		default:
			writeError(w, 405, "method_not_allowed", "method not allowed")
		}
	case "/v1/providers":
		if r.Method != "GET" {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		s.handleListProviders(w, r)
	case "/v1/devices":
		if r.Method != "GET" {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		s.handleListDevices(w, r)
	case "/v1/logs":
		if r.Method != "GET" {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		s.handleLogs(w, r)
	case "/v1/profiles":
		switch r.Method {
		case "GET":
			s.handleListProfiles(w, r)
		case "POST":
			s.handleCreateProfile(w, r)
		default:
			writeError(w, 405, "method_not_allowed", "method not allowed")
		}
	case "/v1/workers":
		switch r.Method {
		case "GET":
			s.handleListWorkers(w, r)
		case "POST":
			s.handleCreateWorker(w, r)
		default:
			writeError(w, 405, "method_not_allowed", "method not allowed")
		}
	case "/v1/events":
		if r.Method != "GET" {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		s.handleEvents(w, r, dev)
	case "/v1/ws":
		if r.Method != "GET" {
			writeError(w, 405, "method_not_allowed", "method not allowed")
			return
		}
		s.handleWS(w, r, dev)
	default:
		switch {
		case strings.HasPrefix(path, "/v1/projects/"):
			id := strings.TrimPrefix(path, "/v1/projects/")
			if id == "" || strings.Contains(id, "/") {
				writeError(w, 404, "not_found", "not found")
				return
			}
			switch r.Method {
			case "GET":
				s.handleGetProject(w, r, id)
			case "PUT":
				s.handleUpdateProject(w, r, id)
			case "DELETE":
				s.handleDeleteProject(w, r, id)
			default:
				writeError(w, 405, "method_not_allowed", "method not allowed")
			}
		case strings.HasPrefix(path, "/v1/models/"):
			alias := strings.TrimPrefix(path, "/v1/models/")
			if alias == "" || strings.Contains(alias, "/") {
				writeError(w, 404, "not_found", "not found")
				return
			}
			switch r.Method {
			case "GET":
				s.handleGetModel(w, r, alias)
			case "PUT":
				s.handleUpdateModel(w, r, alias)
			case "DELETE":
				s.handleDeleteModel(w, r, alias)
			default:
				writeError(w, 405, "method_not_allowed", "method not allowed")
			}
		case strings.HasPrefix(path, providersPath+"/"):
			rest := strings.TrimPrefix(path, providersPath+"/")
			parts := strings.Split(rest, "/")
			if len(parts) != 2 || parts[0] == "" || parts[1] != "key" {
				writeError(w, 404, "not_found", "not found")
				return
			}
			if _, ok := provider.LookupProvider(parts[0]); !ok {
				writeError(w, 404, "provider_not_found", "provider not found")
				return
			}
			switch r.Method {
			case "PUT":
				s.handleSetProviderKey(w, r, parts[0])
			case "DELETE":
				s.handleClearProviderKey(w, r, parts[0])
			default:
				writeError(w, 405, "method_not_allowed", "method not allowed")
			}
		case strings.HasPrefix(path, "/v1/devices/"):
			rest := strings.TrimPrefix(path, "/v1/devices/")
			parts := strings.Split(rest, "/")
			if len(parts) != 2 || parts[0] == "" {
				writeError(w, 404, "not_found", "not found")
				return
			}
			if r.Method != "POST" {
				writeError(w, 405, "method_not_allowed", "method not allowed")
				return
			}
			switch parts[1] {
			case "revoke":
				s.handleRevokeDevice(w, r, parts[0])
			case "disconnect":
				s.handleDisconnectDevice(w, r, parts[0])
			default:
				writeError(w, 404, "not_found", "not found")
			}
		case strings.HasPrefix(path, "/v1/profiles/"):
			id := strings.TrimPrefix(path, "/v1/profiles/")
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
		case strings.HasPrefix(path, "/v1/workers/"):
			rest := strings.TrimPrefix(path, "/v1/workers/")
			parts := strings.Split(rest, "/")
			id := parts[0]
			if id == "" {
				writeError(w, 404, "not_found", "not found")
				return
			}
			switch len(parts) {
			case 1:
				if r.Method != "GET" {
					writeError(w, 405, "method_not_allowed", "method not allowed")
					return
				}
				s.handleGetWorker(w, r, id)
			case 2:
				if r.Method != "POST" {
					writeError(w, 405, "method_not_allowed", "method not allowed")
					return
				}
				switch parts[1] {
				case "steer":
					s.handleSteerWorker(w, r, id, dev)
				case "abort":
					s.handleAbortWorker(w, r, id, dev)
				default:
					writeError(w, 404, "not_found", "not found")
				}
			default:
				writeError(w, 404, "not_found", "not found")
			}
		default:
			writeError(w, 404, "not_found", "not found")
		}
	}
}

func (s *Node) handleProjectRead(w http.ResponseWriter, r *http.Request) {
	var req readRequest
	limits := s.limits()
	if err := decodeBody(r, &req, s.maxRequestBytes()); err != nil {
		status, code, msg := decodeErrorStatus(err)
		writeError(w, status, code, msg)
		return
	}
	if strings.TrimSpace(req.ProjectID) == "" {
		writeError(w, 400, "invalid_request", "projectId is required")
		return
	}
	project, err := s.st.GetProject(strings.TrimSpace(req.ProjectID))
	if errors.Is(err, store.ErrNotFound) {
		writeError(w, 404, "project_not_found", "project not found")
		return
	}
	if err != nil {
		writeError(w, 500, "internal_error", "failed to load project")
		return
	}
	result, rerr := readProjectFile(project.Root, req.Path, req.Offset, req.Limit,
		limits.MaxReadBytes, limits.MaxReadLines, limits.MaxReadFileBytes, limits.MaxDirectoryEntries)
	if rerr != nil {
		writeError(w, rerr.Status, rerr.Code, rerr.Message)
		return
	}
	writeJSON(w, 200, result)
}

type pairRequest struct {
	Code       string `json:"code"`
	DeviceName string `json:"deviceName"`
}

func (s *Node) handlePair(w http.ResponseWriter, r *http.Request) {
	var req pairRequest
	if err := decodeBody(r, &req, s.maxRequestBytes()); err != nil {
		status, code, msg := decodeErrorStatus(err)
		writeError(w, status, code, msg)
		return
	}
	req.Code = strings.TrimSpace(req.Code)
	req.DeviceName = strings.TrimSpace(req.DeviceName)
	if req.Code == "" || len(req.Code) > 128 {
		writeError(w, 400, "invalid_request", "code is required")
		return
	}
	if req.DeviceName == "" || utf8.RuneCountInString(req.DeviceName) > 100 {
		writeError(w, 400, "invalid_request", "deviceName must be 1-100 characters")
		return
	}
	if !s.pairing.Consume(req.Code) {
		writeError(w, 401, "invalid_pairing_code", "pairing code is invalid, expired, or already used")
		return
	}
	token := idgen.Token(32)
	sum := sha256.Sum256([]byte(token))
	dev, err := s.st.CreateDevice(req.DeviceName, hex.EncodeToString(sum[:]))
	if err != nil {
		if errors.Is(err, store.ErrLimit) {
			writeError(w, 409, "device_limit_reached", "device limit reached")
			return
		}
		writeError(w, 500, "internal_error", "failed to create device")
		return
	}
	s.log("info", "pairing", fmt.Sprintf("device %s paired: %s", dev.ID, dev.Name))
	writeJSON(w, 200, map[string]any{
		"deviceId":    dev.ID,
		"deviceToken": token,
		"nodeName":    s.currentSettings().Name,
	})
}

type eventsResponse struct {
	Epoch    string          `json:"epoch"`
	HeadSeq  int64           `json:"headSeq"`
	Reset    bool            `json:"reset"`
	Snapshot *model.Snapshot `json:"snapshot"`
	Events   []model.Event   `json:"events"`
}

func parseEventsQuery(r *http.Request, s *Node) (after int64, epoch string, hasAfter, hasEpoch bool, limit int, err error) {
	q := r.URL.Query()
	if v := strings.TrimSpace(q.Get("after")); v != "" {
		hasAfter = true
		after, err = strconv.ParseInt(v, 10, 64)
		if err != nil || after < 0 {
			return 0, "", false, false, 0, errors.New("after must be a non-negative integer")
		}
	}
	if v := strings.TrimSpace(q.Get("epoch")); v != "" {
		hasEpoch = true
		epoch = v
	}
	limit = 200
	if v := strings.TrimSpace(q.Get("limit")); v != "" {
		n, perr := strconv.Atoi(v)
		if perr != nil || n < 1 {
			return 0, "", false, false, 0, errors.New("limit must be a positive integer")
		}
		limit = n
	}
	if limit > s.limits().EventReplayLimit {
		limit = s.limits().EventReplayLimit
	}
	return after, epoch, hasAfter, hasEpoch, limit, nil
}

func (s *Node) buildSnapshot(batch store.EventBatch) (model.Snapshot, error) {
	projects, err := s.configProjectDetails()
	if err != nil {
		return model.Snapshot{}, err
	}
	models, err := s.configModels()
	if err != nil {
		return model.Snapshot{}, err
	}
	return model.Snapshot{
		Projects: projects,
		Models:   models,
		Profiles: batch.Profiles,
		Workers:  batch.Workers,
		Epoch:    batch.Epoch,
		HeadSeq:  batch.HeadSeq,
	}, nil
}

func (s *Node) handleEvents(w http.ResponseWriter, r *http.Request, dev model.Device) {
	after, epoch, hasAfter, hasEpoch, limit, err := parseEventsQuery(r, s)
	if err != nil {
		writeError(w, 400, "invalid_request", err.Error())
		return
	}
	batch, err := s.st.ReadEvents(after, epoch, hasAfter, hasEpoch, limit)
	if err != nil {
		writeError(w, 500, "internal_error", "failed to read events")
		return
	}
	resp := eventsResponse{
		Epoch:   batch.Epoch,
		HeadSeq: batch.HeadSeq,
		Reset:   batch.Reset,
		Events:  batch.Events,
	}
	if resp.Events == nil {
		resp.Events = []model.Event{}
	}
	if batch.Reset {
		snap, err := s.buildSnapshot(batch)
		if err != nil {
			writeError(w, 500, "internal_error", "failed to build snapshot")
			return
		}
		resp.Snapshot = &snap
	}
	writeJSON(w, 200, resp)
}

var wsUpgrader = websocket.Upgrader{
	ReadBufferSize:  4096,
	WriteBufferSize: 4096,
	CheckOrigin:     func(r *http.Request) bool { return true },
}

type wsSnapshotMessage struct {
	Type     string         `json:"type"`
	Epoch    string         `json:"epoch"`
	HeadSeq  int64          `json:"headSeq"`
	Reset    bool           `json:"reset"`
	Snapshot model.Snapshot `json:"snapshot"`
}

type wsReadyMessage struct {
	Type    string `json:"type"`
	Epoch   string `json:"epoch"`
	HeadSeq int64  `json:"headSeq"`
	Reset   bool   `json:"reset"`
}

type wsEventMessage struct {
	Type  string      `json:"type"`
	Event model.Event `json:"event"`
}

func (s *Node) handleWS(w http.ResponseWriter, r *http.Request, dev model.Device) {
	q := r.URL.Query()
	afterStr := strings.TrimSpace(q.Get("after"))
	epoch := strings.TrimSpace(q.Get("epoch"))
	hasAfter := afterStr != ""
	hasEpoch := epoch != ""
	var after int64
	if hasAfter {
		n, err := strconv.ParseInt(afterStr, 10, 64)
		if err != nil || n < 0 {
			writeError(w, 400, "invalid_request", "after must be a non-negative integer")
			return
		}
		after = n
	}
	conn, err := wsUpgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	defer conn.Close()
	conn.SetReadLimit(64 << 10)

	sub := s.hub.Subscribe(dev.ID)
	defer s.hub.Unsubscribe(sub)
	batch, err := s.st.ReadEvents(after, epoch, hasAfter, hasEpoch, 0)
	if err != nil {
		_ = conn.WriteControl(websocket.CloseMessage, websocket.FormatCloseMessage(websocket.CloseInternalServerErr, "event read failed"), time.Now().Add(5*time.Second))
		return
	}

	writeJSONMsg := func(v any) error {
		_ = conn.SetWriteDeadline(time.Now().Add(10 * time.Second))
		return conn.WriteJSON(v)
	}
	lastSeq := int64(0)
	if batch.Reset {
		snap, err := s.buildSnapshot(batch)
		if err != nil {
			_ = conn.WriteControl(websocket.CloseMessage, websocket.FormatCloseMessage(websocket.CloseInternalServerErr, "snapshot failed"), time.Now().Add(5*time.Second))
			return
		}
		if err := writeJSONMsg(wsSnapshotMessage{Type: "snapshot", Epoch: snap.Epoch, HeadSeq: snap.HeadSeq, Reset: true, Snapshot: snap}); err != nil {
			return
		}
		lastSeq = batch.HeadSeq
	} else {
		if err := writeJSONMsg(wsReadyMessage{Type: "ready", Epoch: batch.Epoch, HeadSeq: batch.HeadSeq, Reset: false}); err != nil {
			return
		}
		lastSeq = after
		for _, ev := range batch.Events {
			if ev.Seq <= lastSeq {
				continue
			}
			if err := writeJSONMsg(wsEventMessage{Type: "event", Event: ev}); err != nil {
				return
			}
			lastSeq = ev.Seq
		}
	}

	ctx, cancel := contextWithCancel(r)
	defer cancel()
	go func() {
		for {
			if _, _, err := conn.ReadMessage(); err != nil {
				cancel()
				return
			}
		}
	}()

	ping := time.NewTicker(30 * time.Second)
	defer ping.Stop()
	for {
		select {
		case <-ctx.Done():
			_ = conn.WriteControl(websocket.CloseMessage, websocket.FormatCloseMessage(websocket.CloseNormalClosure, ""), time.Now().Add(2*time.Second))
			return
		case <-ping.C:
			if err := conn.WriteControl(websocket.PingMessage, nil, time.Now().Add(5*time.Second)); err != nil {
				return
			}
		case ev, ok := <-sub.ch:
			if !ok {
				_ = conn.WriteControl(websocket.CloseMessage, websocket.FormatCloseMessage(websocket.CloseTryAgainLater, "event backlog overflow; reconnect"), time.Now().Add(2*time.Second))
				return
			}
			if ev.Seq <= lastSeq {
				continue
			}
			if err := writeJSONMsg(wsEventMessage{Type: "event", Event: ev}); err != nil {
				return
			}
			lastSeq = ev.Seq
		}
	}
}

// contextWithCancel isolates WebSocket cancellation from the request context
// while still honoring node shutdown cancellation.
func contextWithCancel(r *http.Request) (context.Context, context.CancelFunc) {
	return context.WithCancel(r.Context())
}
