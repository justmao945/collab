package provider

import "testing"

func TestWireMessagesImageParts(t *testing.T) {
	req := baseRequest("kimi-code", "k3.1-pro", "high")
	req.Messages = append(req.Messages, Message{
		Role: "tool", ToolCallID: "img-1", Content: `{"ok":true}`,
		Images: []ImagePart{{Type: "image", MimeType: "image/png", Data: "aGVsbG8=", Path: "local.png", SHA256: "abc"}},
	})
	body, err := buildChatBody(mustSpec(t, "kimi-code", "k3.1-pro"), req, "high")
	if err != nil {
		t.Fatal(err)
	}
	msgs := body["messages"].([]map[string]any)
	last := msgs[len(msgs)-1]
	parts, ok := last["content"].([]map[string]any)
	if !ok || len(parts) != 2 {
		t.Fatalf("image content parts = %#v", last["content"])
	}
	if parts[0]["type"] != "text" || parts[0]["text"] != `{"ok":true}` {
		t.Fatalf("text part = %#v", parts[0])
	}
	img := parts[1]["image_url"].(map[string]any)
	if parts[1]["type"] != "image_url" || img["url"] != "data:image/png;base64,aGVsbG8=" {
		t.Fatalf("image part = %#v", parts[1])
	}
	for _, key := range []string{"path", "sha256"} {
		if _, leaked := last[key]; leaked {
			t.Fatalf("local metadata %q leaked on wire", key)
		}
	}
}
