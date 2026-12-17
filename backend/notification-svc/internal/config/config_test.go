package config

import "testing"

func setQueue(t *testing.T) {
	t.Helper()
	t.Setenv("SEATFORGE_QUEUE_URL", "http://localhost:4566/000000000000/seatforge-notifications")
}

func TestLoad_DefaultsStaticCredentialsOnlyForALocalEmulator(t *testing.T) {
	setQueue(t)
	t.Setenv("AWS_ENDPOINT_URL", "http://localhost:4566")
	t.Setenv("AWS_ACCESS_KEY_ID", "")
	t.Setenv("AWS_SECRET_ACCESS_KEY", "")

	cfg, err := Load()
	if err != nil {
		t.Fatal(err)
	}
	if cfg.AWSAccessKey != "test" || cfg.AWSSecretKey != "test" {
		t.Fatalf("expected test credentials for a local emulator, got %q/%q", cfg.AWSAccessKey, cfg.AWSSecretKey)
	}
}

func TestLoad_UsesTheDefaultCredentialChainOnAWS(t *testing.T) {
	setQueue(t)
	t.Setenv("AWS_ENDPOINT_URL", "")
	t.Setenv("AWS_ACCESS_KEY_ID", "")
	t.Setenv("AWS_SECRET_ACCESS_KEY", "")

	cfg, err := Load()
	if err != nil {
		t.Fatal(err)
	}
	if cfg.AWSAccessKey != "" || cfg.AWSSecretKey != "" {
		t.Fatalf("on AWS no static credentials may be defaulted, got %q/%q", cfg.AWSAccessKey, cfg.AWSSecretKey)
	}
}

func TestLoad_KeepsExplicitCredentials(t *testing.T) {
	setQueue(t)
	t.Setenv("AWS_ENDPOINT_URL", "")
	t.Setenv("AWS_ACCESS_KEY_ID", "AKIAEXAMPLE")
	t.Setenv("AWS_SECRET_ACCESS_KEY", "secret")

	cfg, err := Load()
	if err != nil {
		t.Fatal(err)
	}
	if cfg.AWSAccessKey != "AKIAEXAMPLE" || cfg.AWSSecretKey != "secret" {
		t.Fatalf("explicit credentials must be kept, got %q/%q", cfg.AWSAccessKey, cfg.AWSSecretKey)
	}
}

func TestLoad_RequiresAQueueURL(t *testing.T) {
	t.Setenv("SEATFORGE_QUEUE_URL", "")

	if _, err := Load(); err == nil {
		t.Fatal("expected an error when SEATFORGE_QUEUE_URL is missing")
	}
}
