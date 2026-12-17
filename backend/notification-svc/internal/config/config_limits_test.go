package config

import "testing"

func TestLoad_DefaultsForPollingSettings(t *testing.T) {
	setQueue(t)
	t.Setenv("SEATFORGE_WORKER_POOL_SIZE", "")
	t.Setenv("SEATFORGE_WAIT_TIME_SECONDS", "")
	t.Setenv("SEATFORGE_VISIBILITY_TIMEOUT_SECONDS", "")

	cfg, err := Load()
	if err != nil {
		t.Fatal(err)
	}
	if cfg.WorkerPoolSize != 5 || cfg.WaitTimeSeconds != 20 || cfg.VisibilitySecs != 30 {
		t.Fatalf("unexpected defaults: workers=%d wait=%d visibility=%d",
			cfg.WorkerPoolSize, cfg.WaitTimeSeconds, cfg.VisibilitySecs)
	}
}

func TestLoad_RejectsInvalidPollingSettings(t *testing.T) {
	cases := []struct{ name, key, value string }{
		{"zero workers", "SEATFORGE_WORKER_POOL_SIZE", "0"},
		{"non-numeric workers", "SEATFORGE_WORKER_POOL_SIZE", "many"},
		{"wait above SQS long-poll limit", "SEATFORGE_WAIT_TIME_SECONDS", "21"},
		{"negative wait", "SEATFORGE_WAIT_TIME_SECONDS", "-1"},
		{"negative visibility", "SEATFORGE_VISIBILITY_TIMEOUT_SECONDS", "-5"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			setQueue(t)
			t.Setenv(tc.key, tc.value)
			if _, err := Load(); err == nil {
				t.Fatalf("expected an error for %s=%s", tc.key, tc.value)
			}
		})
	}
}
