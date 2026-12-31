package tools

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"image"
	"image/color"
	"image/png"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func testPNG(t *testing.T, w, h int) []byte {
	t.Helper()
	img := image.NewRGBA(image.Rect(0, 0, w, h))
	for y := range h {
		for x := range w {
			img.Set(x, y, color.RGBA{uint8(x), uint8(y), uint8(x + y), 255})
		}
	}
	var buf bytes.Buffer
	if err := png.Encode(&buf, img); err != nil {
		t.Fatal(err)
	}
	return buf.Bytes()
}

func newImageRegistry(t *testing.T, vision bool) (*Registry, string) {
	t.Helper()
	root := t.TempDir()
	reg, err := NewWithOptions(root, DefaultLimits(), Options{Vision: vision})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = reg.Close() })
	return reg, root
}

func TestReadImageVisionNotePlaceholderAndRehydrate(t *testing.T) {
	raw := testPNG(t, 2000, 1000)
	sum := sha256.Sum256(raw)
	digest := hex.EncodeToString(sum[:])

	// Vision-disabled: bounded text note, no image reference.
	noVision, root := newImageRegistry(t, false)
	if err := os.WriteFile(filepath.Join(root, "pic.png"), raw, 0o600); err != nil {
		t.Fatal(err)
	}
	body, _ := runTool(t, noVision, context.Background(), "read", map[string]any{"path": "pic.png"})
	if body["ok"] != true {
		t.Fatalf("non-vision read = %v", body)
	}
	if note, _ := body["note"].(string); !strings.Contains(note, "does not support vision") {
		t.Fatalf("non-vision note = %v", body)
	}
	if _, ok := body["image"]; ok {
		t.Fatalf("non-vision read exposed image: %v", body)
	}

	vision, root := newImageRegistry(t, true)
	if err := os.WriteFile(filepath.Join(root, "pic.png"), raw, 0o600); err != nil {
		t.Fatal(err)
	}
	body, _ = runTool(t, vision, context.Background(), "read", map[string]any{"path": "pic.png"})
	if body["ok"] != true || body["kind"] != "image" {
		t.Fatalf("vision read = %v", body)
	}
	img, ok := body["image"].(map[string]any)
	if !ok || img["type"] != "image_ref" || img["path"] != "pic.png" || img["sha256"] != digest {
		t.Fatalf("image placeholder = %v", body)
	}
	if int(img["width"].(float64)) > maxImageDimension || int(img["height"].(float64)) > maxImageDimension {
		t.Fatalf("image not downscaled: %v", img)
	}
	if img["width"].(float64) != 1568 || img["height"].(float64) != 784 {
		t.Fatalf("downscale dimensions = %v", img)
	}
	if encoded, _ := json.Marshal(body); strings.Contains(string(encoded), base64.StdEncoding.EncodeToString(raw[:32])) {
		t.Fatal("placeholder leaked image bytes")
	}

	part, err := vision.ResolveImageRef("pic.png", digest)
	if err != nil {
		t.Fatalf("ResolveImageRef: %v", err)
	}
	if part.Type != "image" || part.MimeType != "image/jpeg" && part.MimeType != "image/png" {
		t.Fatalf("image part = %+v", part)
	}
	decoded, err := base64.StdEncoding.DecodeString(part.Data)
	if err != nil || len(decoded) == 0 || len(decoded) > maxImageEncoded {
		t.Fatalf("decoded bytes = %d err=%v", len(decoded), err)
	}
	cfg, _, err := image.DecodeConfig(bytes.NewReader(decoded))
	if err != nil || cfg.Width > maxImageDimension || cfg.Height > maxImageDimension {
		t.Fatalf("re-encoded config = %+v err=%v", cfg, err)
	}

	// Missing or changed files fail rehydration.
	if err := os.WriteFile(filepath.Join(root, "pic.png"), append(raw, 0), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := vision.ResolveImageRef("pic.png", digest); err == nil {
		t.Fatal("changed image resolved")
	}
	if err := os.Remove(filepath.Join(root, "pic.png")); err != nil {
		t.Fatal(err)
	}
	if _, err := vision.ResolveImageRef("pic.png", digest); err == nil {
		t.Fatal("missing image resolved")
	}
}

func TestReadImageBoundsAndOtherBinary(t *testing.T) {
	reg, root := newImageRegistry(t, true)
	big := make([]byte, maxImageReadBytes+10)
	if err := os.WriteFile(filepath.Join(root, "big.png"), big, 0o600); err != nil {
		t.Fatal(err)
	}
	body, _ := runTool(t, reg, context.Background(), "read", map[string]any{"path": "big.png"})
	if body["ok"] != true || !strings.Contains(body["note"].(string), "exceeds") {
		t.Fatalf("oversize image = %v", body)
	}
	if err := os.WriteFile(filepath.Join(root, "bad.png"), []byte("not an image"), 0o600); err != nil {
		t.Fatal(err)
	}
	body, _ = runTool(t, reg, context.Background(), "read", map[string]any{"path": "bad.png"})
	if body["ok"] != true || !strings.Contains(body["note"].(string), "could not be decoded") {
		t.Fatalf("corrupt image = %v", body)
	}
	if err := os.WriteFile(filepath.Join(root, "data.bin"), []byte{0, 1, 2}, 0o600); err != nil {
		t.Fatal(err)
	}
	body, _ = runTool(t, reg, context.Background(), "read", map[string]any{"path": "data.bin"})
	if body["ok"] != false || !strings.Contains(body["error"].(string), "binary") {
		t.Fatalf("other binary = %v", body)
	}
}
