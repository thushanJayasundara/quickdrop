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

func TestSimulatorHomes(t *testing.T) {
	t.Setenv("SIMULATOR_HOMES", "")
	c, err := config.Load()
	if err != nil || len(c.SimHomes) != 3 || c.SimHomes[1] != [2]float64{60.1841, 24.9510} {
		t.Fatalf("default homes: %v, %v", c.SimHomes, err)
	}
	t.Setenv("SIMULATOR_HOMES", " 60.1,24.9 ; 60.2,25.0;")
	if c, err = config.Load(); err != nil || len(c.SimHomes) != 2 || c.SimHomes[0] != [2]float64{60.1, 24.9} {
		t.Fatalf("two homes: %v, %v", c.SimHomes, err)
	}
	for _, bad := range []string{"60.1", "x,y", "95,25"} {
		t.Setenv("SIMULATOR_HOMES", bad)
		if _, err := config.Load(); err == nil {
			t.Errorf("%q must be refused", bad)
		}
	}
}
