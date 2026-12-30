package provider

import "testing"

func TestKimiK32FlashSpec(t *testing.T) {
	spec, ok := Lookup("kimi-code", "k3.2-flash")
	if !ok {
		t.Fatal("kimi-code/k3.2-flash spec missing")
	}
	if spec.WireModel != "k3.2-flash" || spec.ContextWindow != 1_048_576 ||
		len(spec.Efforts) != 3 || spec.DefaultEffort != "high" {
		t.Fatalf("k3.2-flash spec = %+v", spec)
	}
	if got, err := ResolveEffort(spec, ""); err != nil || got != "high" {
		t.Fatalf("ResolveEffort empty = %q err=%v, want high", got, err)
	}
	for _, effort := range []string{"low", "high", "max"} {
		if got, err := ResolveEffort(spec, effort); err != nil || got != effort {
			t.Fatalf("ResolveEffort(%q) = %q err=%v", effort, got, err)
		}
	}
	if _, err := ResolveEffort(spec, "xhigh"); err == nil {
		t.Fatal("unsupported effort accepted")
	}
	// The retained k3.1-pro spec stays unchanged.
	if old, ok := Lookup("kimi-code", "k3.1-pro"); !ok || old.ContextWindow != 1_048_576 {
		t.Fatalf("k3.1-pro spec = %+v ok=%v", old, ok)
	}
}
