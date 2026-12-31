package agent

import (
	"encoding/json"
	"errors"
	"strings"

	"collab/node/internal/provider"
)

// imageRefMarker is the persisted placeholder type written by the read tool.
const imageRefMarker = `"image_ref"`

type toolImageRef struct {
	Kind  string `json:"kind"`
	Image *struct {
		Type     string `json:"type"`
		Path     string `json:"path"`
		SHA256   string `json:"sha256"`
		MimeType string `json:"mimeType"`
	} `json:"image"`
}

func parseToolImageRef(content string) (toolImageRef, bool) {
	if !strings.Contains(content, imageRefMarker) {
		return toolImageRef{}, false
	}
	var ref toolImageRef
	if err := json.Unmarshal([]byte(content), &ref); err != nil {
		return toolImageRef{}, false
	}
	if ref.Kind != "image" || ref.Image == nil || ref.Image.Type != "image_ref" || ref.Image.Path == "" {
		return toolImageRef{}, false
	}
	return ref, true
}

func imageUnavailableContent(path, reason string) string {
	raw, _ := json.Marshal(map[string]any{
		"ok":   true,
		"path": path,
		"kind": "image",
		"note": "image unavailable on resume: " + reason,
	})
	return string(raw)
}

// buildRequestMessages copies the live model context for one provider request
// and rehydrates persisted image references from the frozen project root when
// the model supports vision. Base64 image bytes are never persisted.
func (a *workerRuntime) buildRequestMessages(mc *modelContext, setup *workerSetup, skipImages bool) ([]provider.Message, bool) {
	out := make([]provider.Message, len(mc.Messages))
	copy(out, mc.Messages)
	if skipImages || !setup.spec.Vision {
		return out, false
	}
	hadImages := false
	for i := range out {
		m := &out[i]
		if m.Role != "tool" || len(m.Images) > 0 || m.Content == "" {
			continue
		}
		ref, ok := parseToolImageRef(m.Content)
		if !ok {
			continue
		}
		part, err := setup.registry.ResolveImageRef(ref.Image.Path, ref.Image.SHA256)
		if err != nil {
			m.Content = imageUnavailableContent(ref.Image.Path, boundedReason(err))
			continue
		}
		m.Images = []provider.ImagePart{part}
		hadImages = true
	}
	return out, hadImages
}

func boundedReason(err error) string {
	if err == nil {
		return ""
	}
	msg := err.Error()
	if len(msg) > 160 {
		msg = msg[:160] + "…"
	}
	return msg
}

// isImageRejection reports a provider 4xx (excluding rate limits) that may be
// caused by image content parts; the Worker retries once without images.
func isImageRejection(err error) bool {
	if err == nil {
		return false
	}
	var perr *provider.Error
	if errors.As(err, &perr) {
		if perr.Status >= 400 && perr.Status < 500 && perr.Status != 429 {
			return true
		}
		return false
	}
	lower := strings.ToLower(err.Error())
	if !strings.Contains(lower, "image") {
		return false
	}
	return strings.Contains(lower, "not support") || strings.Contains(lower, "unsupported") || strings.Contains(lower, "invalid")
}
