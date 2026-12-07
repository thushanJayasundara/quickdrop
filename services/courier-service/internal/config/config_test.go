package config_test

import (
	"testing"
	"time"

	"github.com/thushanJayasundara/quickdrop/services/courier-service/internal/config"
)

func TestDefaultsMatchDockerCompose(t *testing.T) {
	c, err := config.Load()
	if err != nil {
		t.Fatal(err)
	}
	if c.HTTPPort != 8090 || c.RetryInterval != 5*time.Second || c.SimCouriers != 0 || !c.AuthEnabled {
		t.Fatalf("defaults = %+v", c)
	}
}

func TestBadValuesStopTheStart(t *testing.T) {
	t.Setenv("RETRY_INTERVAL", "soon")
	if _, err := config.Load(); err == nil {
		t.Fatal("want an error for RETRY_INTERVAL=soon")
	}
}
