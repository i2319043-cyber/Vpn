package store

import (
	"testing"
	"time"
)

// newTestStore creates a throwaway store backed by a temp file.
func newTestStore(t *testing.T) *Store {
	t.Helper()
	st, err := Open(t.TempDir()+"/test.db", "0.0.0.0:51820", "admin")
	if err != nil {
		t.Fatalf("open store: %v", err)
	}
	t.Cleanup(func() { _ = st.Close() })
	return st
}

// A metered peer whose 30-day window elapsed must start a fresh quota on the next byte.
func TestRollTrafficPeriodResetsCounters(t *testing.T) {
	st := newTestStore(t)
	peer, err := st.CreatePeer(CreatePeerRequest{Name: "metered", TrafficLimitGB: 10, ExpiresInDays: 30})
	if err != nil {
		t.Fatalf("create peer: %v", err)
	}

	// Pretend the last window began 31 days ago and the customer already burned 5 GB.
	st.mu.Lock()
	p := st.peers[peer.ID]
	old := time.Now().UTC().Add(-31 * 24 * time.Hour)
	p.TrafficPeriodStart = &old
	p.BytesRx = 5 * 1024 * 1024 * 1024
	p.BytesTx = 0
	st.mu.Unlock()

	if !st.AddTraffic(peer.ID, 1024, 0) {
		t.Fatal("peer should still be allowed after the window rolls")
	}

	st.mu.RLock()
	p = st.peers[peer.ID]
	periodStart := p.TrafficPeriodStart
	rxNow := p.BytesRx
	st.mu.RUnlock()
	if rxNow >= 5*1024*1024*1024 {
		t.Fatalf("counters were not reset: rx=%d", rxNow)
	}
	// A window that began 31 days ago rolls forward by exactly one 30-day period, so the
	// new window started yesterday and the next reset is still ~29 days away.
	if periodStart == nil {
		t.Fatal("period start must not be nil")
	}
	if time.Since(*periodStart) >= trafficPeriodLength {
		t.Fatalf("period start is still stale: %v", periodStart)
	}
	if resetAt := periodStart.Add(trafficPeriodLength); !resetAt.After(time.Now().UTC()) {
		t.Fatalf("next reset must be in the future, got %v", resetAt)
	}
}

// An idle peer must still reset on schedule — that is what the background ticker is for.
func TestRollTrafficPeriodsSweepsIdlePeers(t *testing.T) {
	st := newTestStore(t)
	peer, err := st.CreatePeer(CreatePeerRequest{Name: "idle", TrafficLimitGB: 5, ExpiresInDays: 30})
	if err != nil {
		t.Fatalf("create peer: %v", err)
	}

	st.mu.Lock()
	p := st.peers[peer.ID]
	old := time.Now().UTC().Add(-45 * 24 * time.Hour) // a window and a half ago
	p.TrafficPeriodStart = &old
	p.BytesRx = 4 * 1024 * 1024 * 1024
	st.mu.Unlock()

	if n := st.RollTrafficPeriods(); n == 0 {
		t.Fatal("expected at least one peer to be rolled")
	}

	st.mu.RLock()
	p = st.peers[peer.ID]
	rxIdle := p.BytesRx
	startIdle := p.TrafficPeriodStart
	st.mu.RUnlock()

	if rxIdle != 0 {
		t.Fatalf("idle peer traffic was not cleared: %d", rxIdle)
	}
	// Whole periods are skipped, so the new window must be in the past, not 45 days ahead.
	if startIdle.After(time.Now().UTC()) {
		t.Fatalf("period start moved into the future: %v", startIdle)
	}
	if time.Since(*startIdle) >= trafficPeriodLength {
		t.Fatalf("period start is still stale: %v", startIdle)
	}
}

// The client renders the badge and the quota from the manifest, so both must be present.
func TestManifestExposesPlanAndQuota(t *testing.T) {
	st := newTestStore(t)
	st.mu.Lock()
	peer := &Peer{
		ID:                "peer_plan",
		SubscriptionToken: "sub_plantest",
		Name:              "Plan Test",
		Enabled:           true,
		TrafficLimitGB:    10,
		PlanID:            "trial_3d",
		PlanName:          "Бесплатный тест (3 дня)",
		PlanIsTrial:       true,
		AssignedIP:        "10.8.0.9",
	}
	st.peers[peer.ID] = peer
	st.mu.Unlock()
	st.rebuildIndexesLocked()

	manifest, err := st.BuildClientManifest("sub_plantest")
	if err != nil {
		t.Fatalf("build manifest: %v", err)
	}
	if manifest.PlanID != "trial_3d" || !manifest.PlanIsTrial {
		t.Fatalf("plan fields missing: id=%q trial=%v", manifest.PlanID, manifest.PlanIsTrial)
	}
	if manifest.TrafficLimitBytes != 10*1024*1024*1024 {
		t.Fatalf("traffic limit not converted to bytes: %d", manifest.TrafficLimitBytes)
	}
	if manifest.TrafficResetAt == nil {
		t.Fatal("traffic_reset_at must be present so the client can show \"сброс <дата>\"")
	}
}

// Unlimited plans must report a zero limit, which the app renders as "Без лимита".
func TestUnlimitedPlanReportsZeroLimit(t *testing.T) {
	st := newTestStore(t)
	st.mu.Lock()
	st.peers["peer_pro"] = &Peer{
		ID:                "peer_pro",
		SubscriptionToken: "sub_protest",
		Name:              "Pro",
		Enabled:           true,
		TrafficLimitGB:    0,
		PlanID:            "pro_30d",
		PlanName:          "Astra Pro — 1 месяц",
	}
	st.mu.Unlock()
	st.rebuildIndexesLocked()

	manifest, err := st.BuildClientManifest("sub_protest")
	if err != nil {
		t.Fatalf("build manifest: %v", err)
	}
	if manifest.TrafficLimitBytes != 0 {
		t.Fatalf("unlimited plan must report 0, got %d", manifest.TrafficLimitBytes)
	}
	if manifest.PlanIsTrial {
		t.Fatal("pro plan must not be flagged as trial")
	}
}
