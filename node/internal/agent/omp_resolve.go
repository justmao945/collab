package agent

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"sync"
	"syscall"
	"time"

	"collab/node/internal/omprpc"
)

// OmpModelInfo is one model resolved from a non-billable omp startup query.
type OmpModelInfo struct {
	Provider      string
	ModelID       string
	ModelName     string
	Effort        string
	ContextWindow int
}

// OmpRoleResolver resolves omp model selectors (roles such as "@smol" or
// explicit model selectors) to their effective model metadata.
type OmpRoleResolver interface {
	ResolveModels(ctx context.Context, selectors []string) (map[string]OmpModelInfo, error)
}

// ExecOmpRoleResolver starts one headless, ephemeral omp RPC session per
// selector with --no-session and asks get_state, which never sends a prompt.
type ExecOmpRoleResolver struct {
	Binary string
}

// ResolveModels resolves every selector concurrently and fails if any selector
// cannot be resolved.
func (r ExecOmpRoleResolver) ResolveModels(ctx context.Context, selectors []string) (map[string]OmpModelInfo, error) {
	if len(selectors) == 0 {
		return map[string]OmpModelInfo{}, nil
	}
	type result struct {
		selector string
		info     OmpModelInfo
		err      error
	}
	results := make(chan result, len(selectors))
	var wg sync.WaitGroup
	for _, selector := range selectors {
		wg.Add(1)
		go func(selector string) {
			defer wg.Done()
			info, err := r.resolveOne(ctx, selector)
			results <- result{selector: selector, info: info, err: err}
		}(selector)
	}
	wg.Wait()
	close(results)
	out := make(map[string]OmpModelInfo, len(selectors))
	var firstErr error
	for res := range results {
		if res.err != nil {
			if firstErr == nil {
				firstErr = res.err
			}
			continue
		}
		out[res.selector] = res.info
	}
	if firstErr != nil {
		return nil, firstErr
	}
	return out, nil
}

func (r ExecOmpRoleResolver) resolveOne(ctx context.Context, selector string) (OmpModelInfo, error) {
	binary := strings.TrimSpace(r.Binary)
	if binary == "" {
		return OmpModelInfo{}, errors.New("omp binary is not configured")
	}
	if strings.TrimSpace(selector) == "" {
		return OmpModelInfo{}, errors.New("omp model selector is empty")
	}
	args := []string{
		"--mode", "rpc", "--no-ui", "--no-session", "--no-title",
		"--model", selector,
	}
	p, err := startOmpProcess(binary, args, 200*time.Millisecond, "")
	if err != nil {
		return OmpModelInfo{}, fmt.Errorf("start omp: %w", err)
	}
	defer func() {
		p.closeStdin()
		if !p.isExited() {
			wctx, cancel := context.WithTimeout(context.Background(), 150*time.Millisecond)
			_, _ = p.wait(wctx)
			cancel()
		}
		if !p.isExited() {
			if ctx.Err() != nil {
				p.signalGroup(syscall.SIGKILL)
			} else {
				p.signalGroup(syscall.SIGTERM)
			}
			wctx, cancel := context.WithTimeout(context.Background(), 300*time.Millisecond)
			_, _ = p.wait(wctx)
			cancel()
		}
		if !p.isExited() {
			p.signalGroup(syscall.SIGKILL)
			wctx, cancel := context.WithTimeout(context.Background(), time.Second)
			_, _ = p.wait(wctx)
			cancel()
		}
		p.close()
	}()
	client := omprpc.New(p.stdin, p.stdout)
	if _, err := client.WaitReady(ctx); err != nil {
		return OmpModelInfo{}, fmt.Errorf("omp %s ready: %w", selector, err)
	}
	resp, err := client.RequestWithID(ctx, "role-state", "get_state", nil)
	if err != nil {
		return OmpModelInfo{}, fmt.Errorf("omp %s get_state: %w", selector, err)
	}
	if !resp.Success {
		return OmpModelInfo{}, fmt.Errorf("omp %s get_state failed", selector)
	}
	var data struct {
		Model *struct {
			Provider      string `json:"provider"`
			ID            string `json:"id"`
			Name          string `json:"name"`
			ContextWindow int    `json:"contextWindow"`
			Thinking      *struct {
				DefaultLevel string `json:"defaultLevel"`
			} `json:"thinking"`
		} `json:"model"`
		ThinkingLevel string `json:"thinkingLevel"`
	}
	if err := json.Unmarshal(resp.Data, &data); err != nil || data.Model == nil {
		return OmpModelInfo{}, fmt.Errorf("omp %s returned an unexpected model state", selector)
	}
	provider := strings.TrimSpace(data.Model.Provider)
	id := strings.TrimSpace(data.Model.ID)
	if provider == "" || id == "" {
		return OmpModelInfo{}, fmt.Errorf("omp %s returned an incomplete model state", selector)
	}
	effort := strings.TrimSpace(data.ThinkingLevel)
	if effort == "" && data.Model.Thinking != nil {
		effort = strings.TrimSpace(data.Model.Thinking.DefaultLevel)
	}
	window := data.Model.ContextWindow
	if window < 0 {
		window = 0
	}
	return OmpModelInfo{
		Provider:      provider,
		ModelID:       id,
		ModelName:     strings.TrimSpace(data.Model.Name),
		Effort:        effort,
		ContextWindow: window,
	}, nil
}
