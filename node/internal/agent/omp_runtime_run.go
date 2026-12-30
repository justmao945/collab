package agent

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"strings"
	"time"

	"collab/node/internal/model"
	"collab/node/internal/omprpc"
	"collab/node/internal/redact"
	"collab/node/internal/store"
)

type ompFrameMsg struct {
	frame omprpc.Frame
	err   error
}

func (s *ompSession) nextPromptID() string {
	s.promptSeq++
	return fmt.Sprintf("prompt-%d", s.promptSeq)
}

func (s *ompSession) startFrames() {
	ctx, cancel := context.WithCancel(context.Background())
	s.readCancel = cancel
	ch := make(chan ompFrameMsg, 64)
	s.frames = ch
	go func() {
		defer close(ch)
		for {
			frame, err := s.client.NextFrame(ctx)
			msg := ompFrameMsg{frame: frame, err: err}
			select {
			case ch <- msg:
			case <-ctx.Done():
				return
			}
			if err != nil {
				return
			}
		}
	}()
}

func (s *ompSession) stopProcess() {
	if s.readCancel != nil {
		s.readCancel()
	}
	if s.proc != nil {
		s.proc.terminate()
	}
}

func (s *ompSession) close() {
	s.closeOnce.Do(func() {
		if s.readCancel != nil {
			s.readCancel()
		}
		if s.proc != nil {
			if !s.proc.isExited() {
				s.proc.terminate()
			} else {
				s.proc.closeStdin()
			}
			if tail := strings.TrimSpace(s.proc.stderrText()); tail != "" {
				s.a.log("warning", "omp stderr: "+redact.Bounded(tail, maxOmpLogBytes))
			}
			s.proc.close()
		}
	})
}

func (s *ompSession) loop() error {
	for {
		if s.done {
			return nil
		}
		if s.a.ctx.Err() != nil || s.a.isStopping() {
			return s.handleStop()
		}
		select {
		case <-s.a.ctx.Done():
			return s.handleStop()
		case <-s.a.steerNotify:
			if err := s.applyPendingSteers(s.a.ctx); err != nil {
				if s.a.ctx.Err() != nil || s.a.isStopping() {
					return s.handleStop()
				}
				return err
			}
		case msg, ok := <-s.frames:
			if !ok {
				return s.handleStreamClosed(io.EOF)
			}
			if msg.err != nil {
				if s.a.ctx.Err() != nil || s.a.isStopping() {
					return s.handleStop()
				}
				return s.handleStreamClosed(msg.err)
			}
			if err := s.handleFrame(msg.frame); err != nil {
				if errors.Is(err, errOmpDone) {
					return nil
				}
				if s.a.ctx.Err() != nil || s.a.isStopping() {
					return s.handleStop()
				}
				return err
			}
			if s.done {
				return nil
			}
		}
	}
}

func (s *ompSession) handleStreamClosed(err error) error {
	if s.a.ctx.Err() != nil || s.a.isStopping() {
		return s.handleStop()
	}
	if errors.Is(err, io.EOF) || errors.Is(err, io.ErrUnexpectedEOF) {
		return ompExitedError(s.proc)
	}
	return err
}

func (s *ompSession) handleStop() error {
	s.a.mu.Lock()
	finalized := s.a.finalized
	aborting := s.a.aborting
	shutting := s.a.shuttingDown
	s.a.mu.Unlock()
	if finalized {
		return nil
	}
	if aborting {
		s.requestAbortAndWait()
		s.stopProcess()
		s.a.finishOmpCancelled()
		s.done = true
		return nil
	}
	if shutting {
		s.stopProcess()
		s.a.finishOmpInterrupted(model.OmpShutdownInterruptedReason)
		s.done = true
		return nil
	}
	return errStopped
}

func (s *ompSession) requestAbortAndWait() {
	if s.client == nil || !s.ready || !s.runActive {
		return
	}
	_ = s.client.Send(map[string]any{"type": "abort"})
	grace := s.a.sup.settings().Limits.AbortGrace()
	if grace <= 0 {
		grace = 5 * time.Second
	}
	timer := time.NewTimer(grace)
	defer timer.Stop()
	for {
		select {
		case <-timer.C:
			return
		case msg, ok := <-s.frames:
			if !ok || msg.err != nil {
				return
			}
			if msg.frame.Type != "prompt_result" {
				continue
			}
			pr, err := parsePromptResult(msg.frame.Raw)
			if err != nil {
				return
			}
			if pr.ID != "" && s.activePromptID != "" && pr.ID != s.activePromptID {
				continue
			}
			return
		}
	}
}

func (s *ompSession) applyPendingSteers(ctx context.Context) error {
	applied, err := s.a.sup.st.ApplyOmpSteers(s.a.id)
	if err != nil {
		if errors.Is(err, store.ErrNotRunning) || errors.Is(err, store.ErrNotFound) {
			return errStopped
		}
		return err
	}
	for _, steer := range applied {
		if err := s.dispatchSteer(ctx, steer.Message); err != nil {
			return err
		}
	}
	return nil
}

func (s *ompSession) dispatchSteer(ctx context.Context, message string) error {
	if s.runActive {
		resp, err := s.client.Request(ctx, "steer", map[string]any{"message": message})
		if err != nil {
			return err
		}
		if resp.Success {
			return nil
		}
		resp, err = s.client.Request(ctx, "follow_up", map[string]any{"message": message})
		if err != nil {
			return err
		}
		if resp.Success {
			return nil
		}
		return fmt.Errorf("omp steer failed: %s", ompCommandError(resp))
	}
	id := s.nextPromptID()
	resp, err := s.client.RequestWithID(ctx, id, "prompt", map[string]any{"message": message})
	if err != nil {
		return err
	}
	if !resp.Success {
		return ompPromptFailure(resp)
	}
	if !ompAgentInvoked(resp) {
		return errors.New("omp steer prompt finished locally without invoking the agent")
	}
	s.runActive = true
	s.activePromptID = id
	return nil
}

// completePrompt reads the last assistant text, applies any steer accepted
// while omp was settled, or terminates the session and finalizes idle.
func (s *ompSession) completePrompt() (bool, error) {
	s.runActive = false
	s.activePromptID = ""
	resp, err := s.client.Request(s.a.ctx, "get_last_assistant_text", nil)
	if err != nil {
		if s.a.ctx.Err() != nil || s.a.isStopping() || errors.Is(err, context.Canceled) {
			return false, errStopped
		}
		if errors.Is(err, io.EOF) || errors.Is(err, io.ErrUnexpectedEOF) {
			return false, ompExitedError(s.proc)
		}
		return false, fmt.Errorf("omp get_last_assistant_text: %w", err)
	}
	if !resp.Success {
		return false, fmt.Errorf("omp get_last_assistant_text failed: %s", ompCommandError(resp))
	}
	var data struct {
		Text string `json:"text"`
	}
	if len(resp.Data) > 0 {
		if err := json.Unmarshal(resp.Data, &data); err != nil {
			return false, fmt.Errorf("omp get_last_assistant_text: %w", err)
		}
	}
	pending, err := s.a.sup.st.ListPendingSteers(s.a.id)
	if err != nil {
		if errors.Is(err, store.ErrNotFound) || errors.Is(err, store.ErrNotRunning) {
			return false, errStopped
		}
		return false, err
	}
	if len(pending) > 0 {
		if err := s.applyPendingSteers(s.a.ctx); err != nil {
			if s.a.ctx.Err() != nil || s.a.isStopping() || errors.Is(err, context.Canceled) {
				return false, errStopped
			}
			return false, err
		}
		return false, nil
	}
	s.stopProcess()
	if err := s.a.finalizeOmpIdle(data.Text); err != nil {
		return false, err
	}
	s.done = true
	return true, nil
}
