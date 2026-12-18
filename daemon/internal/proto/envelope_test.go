package proto

import (
	"encoding/json"
	"os"
	"strings"
	"testing"
)

func TestEnvelopeSchemaMatchesGoWire(t *testing.T) {
	raw, err := os.ReadFile("../../../protocol/envelope.schema.json")
	if err != nil {
		t.Fatal(err)
	}
	var schema struct {
		Properties map[string]json.RawMessage `json:"properties"`
		Required   []string                   `json:"required"`
	}
	if err := json.Unmarshal(raw, &schema); err != nil {
		t.Fatal(err)
	}
	code := "123456"
	encoded, err := EncodeEnvelope(&Envelope{V: Version, Id: "phone-1", DeviceId: "phone", Seq: 1, Body: "body", Code: &code, Route: RouteLan})
	if err != nil {
		t.Fatal(err)
	}
	var fields map[string]json.RawMessage
	if err := json.Unmarshal(encoded, &fields); err != nil {
		t.Fatal(err)
	}
	for name := range fields {
		if _, ok := schema.Properties[name]; !ok {
			t.Errorf("Go wire field %q missing from schema", name)
		}
	}
	for _, name := range schema.Required {
		if _, ok := fields[name]; !ok {
			t.Errorf("schema required field %q missing from Go wire", name)
		}
	}
}

func TestAckRetryableDefaultsAndPermanentReason(t *testing.T) {
	raw, err := EncodeAckResult("phone-1", false, "", false, "invalid_envelope")
	if err != nil {
		t.Fatal(err)
	}
	text := string(raw)
	for _, fragment := range []string{`"retryable":false`, `"reason":"invalid_envelope"`} {
		if !strings.Contains(text, fragment) {
			t.Fatalf("ack %s lacks %s", text, fragment)
		}
	}
}

func TestBodyLengthUsesUnicodeCodePoints(t *testing.T) {
	env := &Envelope{V: VersionLegacy, Id: "phone-1", Seq: 1, Route: RouteLan, Body: strings.Repeat("😀", MaxBodyLength)}
	if err := env.Validate(); err != nil {
		t.Fatalf("exactly max code points rejected: %v", err)
	}
	env.Body += "😀"
	if err := env.Validate(); err == nil {
		t.Fatal("above max code points accepted")
	}
}
