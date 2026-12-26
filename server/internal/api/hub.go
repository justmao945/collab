package api

import (
	"sync"

	"collab/server/internal/model"
)

type subscriber struct {
	ch       chan model.Event
	deviceID string
}

type hub struct {
	mu   sync.Mutex
	subs map[*subscriber]struct{}
}

func newHub() *hub {
	return &hub{subs: map[*subscriber]struct{}{}}
}

func (h *hub) Subscribe(deviceID string) *subscriber {
	s := &subscriber{ch: make(chan model.Event, 256), deviceID: deviceID}
	h.mu.Lock()
	h.subs[s] = struct{}{}
	h.mu.Unlock()
	return s
}

func (h *hub) closeLocked(s *subscriber) {
	if _, ok := h.subs[s]; ok {
		delete(h.subs, s)
		close(s.ch)
	}
}

// Unsubscribe removes a subscriber and closes its channel idempotently.
func (h *hub) Unsubscribe(s *subscriber) {
	h.mu.Lock()
	h.closeLocked(s)
	h.mu.Unlock()
}

// Publish fans an event out to live subscribers. A subscriber whose buffer is
// full is disconnected rather than blocking writers; it can reconnect and
// recover from the durable event log/snapshot.
func (h *hub) Publish(ev model.Event) {
	h.mu.Lock()
	for s := range h.subs {
		select {
		case s.ch <- ev:
		default:
			h.closeLocked(s)
		}
	}
	h.mu.Unlock()
}

// DisconnectDevice closes all live sockets for a device.
func (h *hub) DisconnectDevice(deviceID string) int {
	h.mu.Lock()
	defer h.mu.Unlock()
	n := 0
	for s := range h.subs {
		if s.deviceID == deviceID {
			h.closeLocked(s)
			n++
		}
	}
	return n
}

func (h *hub) Connected(deviceID string) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	for s := range h.subs {
		if s.deviceID == deviceID {
			return true
		}
	}
	return false
}

func (h *hub) CloseAll() {
	h.mu.Lock()
	for s := range h.subs {
		h.closeLocked(s)
	}
	h.mu.Unlock()
}
