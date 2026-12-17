package config

import (
	"fmt"
	"math"
	"os"
	"strconv"
)

type Config struct {
	QueueURL        string
	AWSRegion       string
	AWSEndpoint     string
	AWSAccessKey    string
	AWSSecretKey    string
	WorkerPoolSize  int
	WaitTimeSeconds int32
	VisibilitySecs  int32
}

func Load() (Config, error) {
	queueURL := getEnv("SEATFORGE_QUEUE_URL", "")
	if queueURL == "" {
		return Config{}, fmt.Errorf("SEATFORGE_QUEUE_URL is required")
	}

	workers, err := getEnvIntInRange("SEATFORGE_WORKER_POOL_SIZE", 5, 1, math.MaxInt32)
	if err != nil {
		return Config{}, err
	}

	waitTime, err := getEnvIntInRange("SEATFORGE_WAIT_TIME_SECONDS", 20, 0, 20)
	if err != nil {
		return Config{}, err
	}

	visibility, err := getEnvIntInRange("SEATFORGE_VISIBILITY_TIMEOUT_SECONDS", 30, 0, math.MaxInt32)
	if err != nil {
		return Config{}, err
	}

	endpoint := getEnv("AWS_ENDPOINT_URL", "")
	// Static test credentials are only a default for a local emulator such as LocalStack.
	// On AWS the SDK's default credential chain (for example the ECS task role) is used.
	defaultKey := ""
	if endpoint != "" {
		defaultKey = "test"
	}

	return Config{
		QueueURL:        queueURL,
		AWSRegion:       getEnv("AWS_REGION", "us-east-1"),
		AWSEndpoint:     endpoint,
		AWSAccessKey:    getEnv("AWS_ACCESS_KEY_ID", defaultKey),
		AWSSecretKey:    getEnv("AWS_SECRET_ACCESS_KEY", defaultKey),
		WorkerPoolSize:  workers,
		WaitTimeSeconds: int32(waitTime),
		VisibilitySecs:  int32(visibility),
	}, nil
}

func getEnv(key, fallback string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return fallback
}

// getEnvIntInRange parses an integer env var, returning fallback when unset and an
// error when the value is not an integer or lies outside [min, max].
func getEnvIntInRange(key string, fallback, min, max int) (int, error) {
	raw := os.Getenv(key)
	if raw == "" {
		return fallback, nil
	}
	n, err := strconv.Atoi(raw)
	if err != nil {
		return 0, fmt.Errorf("invalid %s %q: not an integer", key, raw)
	}
	if n < min || n > max {
		return 0, fmt.Errorf("invalid %s %d: must be between %d and %d", key, n, min, max)
	}
	return n, nil
}
