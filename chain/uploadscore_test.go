package main

import "testing"

func TestBalancedScoreUploadPoorLoses(t *testing.T) {
	balanced := balancedScoreKbps(4000, 2000)
	uploadPoor := balancedScoreKbps(20000, 100)
	if balanced <= uploadPoor {
		t.Fatalf("balanced %d should beat upload-poor %d", balanced, uploadPoor)
	}
	if got := balancedScoreKbps(4000, 0); got != 1000 {
		t.Fatalf("failed upload demotion = %d, want 1000", got)
	}
	if got := balancedScoreKbps(0, 5000); got != 0 {
		t.Fatalf("no download = %d, want 0", got)
	}
}
