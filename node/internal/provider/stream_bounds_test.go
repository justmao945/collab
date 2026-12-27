package provider

import (
	"io"
	"strings"
	"testing"
	"time"
)

func TestBoundedReaderAllowsExactLimitAndRejectsExtraByte(t *testing.T) {
	exact := &boundedReader{r: strings.NewReader("12345678"), remaining: 8}
	data, err := io.ReadAll(exact)
	if err != nil || string(data) != "12345678" {
		t.Fatalf("exact-limit read = %q err=%v", data, err)
	}
	over := &boundedReader{r: strings.NewReader("123456789"), remaining: 8}
	if _, err := io.ReadAll(over); err == nil || !strings.Contains(err.Error(), "maximum byte limit") {
		t.Fatalf("over-limit read err = %v", err)
	}
}

func TestSSEGenerationTimingMeasuresFirstToLastOutputFragment(t *testing.T) {
	base := time.Date(2026, 1, 1, 0, 0, 0, 0, time.UTC)
	timestamps := []time.Time{
		base,
		base.Add(300 * time.Millisecond),
		base.Add(1 * time.Second),
	}
	calls := 0
	clock := func() time.Time {
		if calls >= len(timestamps) {
			t.Fatalf("clock called more than once per output fragment")
		}
		at := timestamps[calls]
		calls++
		return at
	}
	sse := "data: {\"choices\":[{\"delta\":{\"role\":\"assistant\"}}]}\n\n" +
		"data: {\"choices\":[{\"delta\":{\"content\":\"hel\"}}]}\n\n" +
		"data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"plan\"}}]}\n\n" +
		"data: {\"choices\":[{\"delta\":{\"content\":\"lo\"},\"finish_reason\":\"stop\"}]}\n\n" +
		"data: {\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":2}}\n\n" +
		"data: [DONE]\n\n"
	onOutputCalls := 0
	result, err := parseSSEWithClock(strings.NewReader(sse), func() { onOutputCalls++ }, clock)
	if err != nil {
		t.Fatal(err)
	}
	if onOutputCalls != 1 {
		t.Fatalf("onOutput calls = %d", onOutputCalls)
	}
	if result.GenerationMs != 1000 {
		t.Fatalf("GenerationMs = %d, want 1000 (first to last output fragment)", result.GenerationMs)
	}
	if !result.Usage.Reported || result.Usage.CompletionTokens != 2 {
		t.Fatalf("usage = %+v", result.Usage)
	}

	// No output fragments or a single output fragment has no measurable interval.
	single := "data: {\"choices\":[{\"delta\":{\"content\":\"one\"},\"finish_reason\":\"stop\"}]}\n\n" +
		"data: {\"choices\":[],\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1}}\n\n" +
		"data: [DONE]\n\n"
	one, err := parseSSEWithClock(strings.NewReader(single), nil, func() time.Time { return base })
	if err != nil {
		t.Fatal(err)
	}
	if one.GenerationMs != 0 {
		t.Fatalf("single fragment GenerationMs = %d, want 0", one.GenerationMs)
	}
}
