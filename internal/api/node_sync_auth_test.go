package api

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"testing"

	"github.com/i2319043-cyber/Vpn/internal/store"
)

func TestNodeSyncAuthenticatesBeforeApplyingTrafficDeltas(t *testing.T) {
	st, err := store.Open(filepath.Join(t.TempDir(), "state.json"), "127.0.0.1:0", "test-admin")
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()

	peer, err := st.CreatePeer(store.CreatePeerRequest{Name: "quota target", ExpiresInDays: 30})
	if err != nil {
		t.Fatal(err)
	}
	node, _, err := st.CreateNode(store.RegisterNodeRequest{
		Name: "secondary", Endpoint: "vpn.example.test:51820", CountryCode: "FI",
	})
	if err != nil {
		t.Fatal(err)
	}

	body, err := json.Marshal(nodeSyncRequest{TrafficDeltas: map[string][2]uint64{peer.ID: {700, 900}}})
	if err != nil {
		t.Fatal(err)
	}
	handler := NewServer(st, nil, false).Handler()

	unauthorized := httptest.NewRequest(http.MethodPost, "/api/node/v1/sync", bytes.NewReader(body))
	unauthorized.Header.Set("Content-Type", "application/json")
	unauthorized.Header.Set("Authorization", "Bearer forged-agent-token")
	unauthorizedResponse := httptest.NewRecorder()
	handler.ServeHTTP(unauthorizedResponse, unauthorized)
	if unauthorizedResponse.Code != http.StatusUnauthorized {
		t.Fatalf("unauthorized sync status = %d, want 401", unauthorizedResponse.Code)
	}
	unchanged, err := st.GetPeer(peer.ID)
	if err != nil {
		t.Fatal(err)
	}
	if unchanged.BytesRx != 0 || unchanged.BytesTx != 0 {
		t.Fatalf("unauthorized sync changed quota counters: rx=%d tx=%d", unchanged.BytesRx, unchanged.BytesTx)
	}

	authorized := httptest.NewRequest(http.MethodPost, "/api/node/v1/sync", bytes.NewReader(body))
	authorized.Header.Set("Content-Type", "application/json")
	authorized.Header.Set("Authorization", "Bearer "+node.AgentToken)
	authorizedResponse := httptest.NewRecorder()
	handler.ServeHTTP(authorizedResponse, authorized)
	if authorizedResponse.Code != http.StatusOK {
		t.Fatalf("authorized sync status = %d: %s", authorizedResponse.Code, authorizedResponse.Body.String())
	}
	updated, err := st.GetPeer(peer.ID)
	if err != nil {
		t.Fatal(err)
	}
	if updated.BytesRx != 700 || updated.BytesTx != 900 {
		t.Fatalf("authorized sync counters = rx:%d tx:%d, want rx:700 tx:900", updated.BytesRx, updated.BytesTx)
	}
}

func TestNodeSyncRejectsMalformedBodyWithoutMutatingStore(t *testing.T) {
	st, err := store.Open(filepath.Join(t.TempDir(), "state.json"), "127.0.0.1:0", "test-admin")
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	node, _, err := st.CreateNode(store.RegisterNodeRequest{Name: "secondary", Endpoint: "vpn.example.test:51820"})
	if err != nil {
		t.Fatal(err)
	}

	req := httptest.NewRequest(http.MethodPost, "/api/node/v1/sync", bytes.NewBufferString(`{"traffic_deltas":`))
	req.Header.Set("Authorization", "Bearer "+node.AgentToken)
	res := httptest.NewRecorder()
	NewServer(st, nil, false).Handler().ServeHTTP(res, req)
	if res.Code != http.StatusBadRequest {
		t.Fatalf("malformed sync status = %d, want 400", res.Code)
	}
	var status string
	for _, listed := range st.ListNodes() {
		if listed.ID == node.ID {
			status = listed.Status
			break
		}
	}
	if status != "standby" {
		t.Fatalf("malformed request updated node status to %q", status)
	}
}
