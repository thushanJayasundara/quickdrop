package ids_test

import (
	"regexp"
	"testing"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/ids"
)

func TestNewLooksLikeAVersion4UUID(t *testing.T) {
	re := regexp.MustCompile(`^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$`)
	seen := map[string]bool{}
	for range 1000 {
		id := ids.New()
		if !re.MatchString(id) {
			t.Fatalf("not a v4 UUID: %s", id)
		}
		if seen[id] {
			t.Fatalf("duplicate id %s", id)
		}
		seen[id] = true
	}
}

func TestValid(t *testing.T) {
	for s, want := range map[string]bool{
		"11111111-1111-1111-1111-111111111111": true,
		"3F2A0C4E-9B1D-4E5F-8A7B-0C1D2E3F4A5B": true,
		ids.New():                              true,
		"":                                     false,
		"o-1":                                  false,
		"11111111-1111-1111-1111-11111111111g": false,
		"111111111-111-1111-1111-111111111111": false,
	} {
		if got := ids.Valid(s); got != want {
			t.Errorf("Valid(%q) = %v, want %v", s, got, want)
		}
	}
}
