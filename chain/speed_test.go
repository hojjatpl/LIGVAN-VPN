package main

import "testing"

// Phase 7 (M-33 gap): speed meter constants stay bounded so a fast
// line cannot burn much user data.
func TestSpeedMeterBounds(t *testing.T) {
	if speedFlows <= 0 || speedFlows > 8 {
		t.Fatalf("flows=%d", speedFlows)
	}
	if speedWindowCap*speedFlows > 8<<20 {
		t.Fatalf("counted cap too large: %d", speedWindowCap*speedFlows)
	}
	if speedWindow <= 0 || speedWarmupBytes <= 0 {
		t.Fatal("window/warmup must be positive")
	}
}
