package tools

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"unicode/utf8"

	"collab/node/internal/model"
)

const (
	maxTodoItems   = 50
	maxTodoContent = 200
)

func (r *Registry) runTodoWrite(ctx context.Context, raw json.RawMessage) Outcome {
	var args struct {
		Items *[]struct {
			Content string `json:"content"`
			Status  string `json:"status"`
		} `json:"items"`
	}
	if err := decodeArgs(raw, &args); err != nil {
		return failure(err)
	}
	if err := r.hasContext(ctx); err != nil {
		return failure(err)
	}
	if args.Items == nil {
		return failure(errors.New("items is required"))
	}
	if len(*args.Items) > maxTodoItems {
		return failure(fmt.Errorf("todo list exceeds the %d item limit", maxTodoItems))
	}
	todos := make([]model.WorkerTodo, 0, len(*args.Items))
	for i, item := range *args.Items {
		content := strings.TrimSpace(item.Content)
		if content == "" {
			return failure(fmt.Errorf("item %d content must not be empty", i+1))
		}
		if utf8.RuneCountInString(content) > maxTodoContent {
			return failure(fmt.Errorf("item %d content exceeds %d characters", i+1, maxTodoContent))
		}
		if strings.IndexByte(content, 0) >= 0 {
			return failure(fmt.Errorf("item %d content contains invalid characters", i+1))
		}
		switch item.Status {
		case "pending", "in_progress", "completed":
		default:
			return failure(fmt.Errorf("item %d status must be pending, in_progress, or completed", i+1))
		}
		todos = append(todos, model.WorkerTodo{Content: content, Status: item.Status})
	}
	counts := map[string]int{"pending": 0, "inProgress": 0, "completed": 0}
	for _, item := range todos {
		switch item.Status {
		case "pending":
			counts["pending"]++
		case "in_progress":
			counts["inProgress"]++
		case "completed":
			counts["completed"]++
		}
	}
	out := success(map[string]any{
		"items":  todos,
		"counts": counts,
	}, Outcome{})
	out.Todos = todos
	return out
}
