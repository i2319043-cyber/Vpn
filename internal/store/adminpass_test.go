package store

import (
	"encoding/hex"
	"path/filepath"
	"strings"
	"testing"
)

func init() {
	// Production uses 600k iterations; tests only need the logic, not the cost.
	adminPassIterations = 1000
}

func TestPBKDF2SHA256KnownVectors(t *testing.T) {
	// RFC 7914 section 11.
	got := hex.EncodeToString(pbkdf2SHA256([]byte("passwd"), []byte("salt"), 1, 64))
	want := "55ac046e56e3089fec1691c22544b605f94185216dde0465e68b9d57c20dacbc49ca9cccf179b645991664b39d77ef317c71b845b1e30bd509112041d3a19783"
	if got != want {
		t.Fatalf("PBKDF2 vector mismatch:\n got %s\nwant %s", got, want)
	}
	got = hex.EncodeToString(pbkdf2SHA256([]byte("Password"), []byte("NaCl"), 80000, 64))
	want = "4ddcd8f60b98be21830cee5ef22701f9641a4418d04c0414aeff08876b34ab56a1d425a1225833549adb841b51c9b3176a272bdebba1d078478f62b397f33c8d"
	if got != want {
		t.Fatalf("PBKDF2 vector (80000 rounds) mismatch:\n got %s\nwant %s", got, want)
	}
}

func TestHashAdminPasswordIsSaltedAndVerifies(t *testing.T) {
	a, err := HashAdminPassword("correct horse")
	if err != nil {
		t.Fatal(err)
	}
	b, _ := HashAdminPassword("correct horse")
	if a == b {
		t.Fatal("two hashes of the same password must differ (random salt)")
	}
	if !strings.HasPrefix(a, adminPassScheme+"$") || strings.Contains(a, "correct horse") {
		t.Fatalf("unexpected stored format: %s", a)
	}
	if !checkAdminPassword("correct horse", a) || checkAdminPassword("wrong", a) {
		t.Fatal("verification of the salted hash is wrong")
	}
	for _, broken := range []string{adminPassScheme + "$x$y$z", adminPassScheme + "$1$$", adminPassScheme + "$1$AAAA", adminPassScheme + "$99999999999$AAAA$AAAA"} {
		if checkAdminPassword("correct horse", broken) {
			t.Fatalf("malformed hash %q must not verify", broken)
		}
	}
	if checkAdminPassword(strings.Repeat("a", maxAdminPasswordLen+1), a) {
		t.Fatal("oversized password must be rejected")
	}
}

func TestLegacyAdminHashStillWorksAndIsUpgraded(t *testing.T) {
	path := filepath.Join(t.TempDir(), "state.json")
	st, err := Open(path, "127.0.0.1:0", "unused")
	if err != nil {
		t.Fatal(err)
	}
	st.mu.Lock()
	st.settings.AdminPassHashHex = HashPassword("old-password") // what pre-upgrade installs hold
	st.mu.Unlock()

	if st.VerifyAdminPassword("nope") {
		t.Fatal("wrong password accepted against a legacy hash")
	}
	if got := st.GetSettings().AdminPassHashHex; !isLegacyAdminHash(got) {
		t.Fatal("a failed login must not change the stored hash")
	}
	if !st.VerifyAdminPassword("old-password") {
		t.Fatal("legacy hash must keep working")
	}
	upgraded := st.GetSettings().AdminPassHashHex
	if isLegacyAdminHash(upgraded) {
		t.Fatal("successful login should upgrade the legacy hash")
	}
	if !st.VerifyAdminPassword("old-password") || st.VerifyAdminPassword("nope") {
		t.Fatal("verification broke after the upgrade")
	}
	st.Close()

	// The upgrade is persisted.
	reopened, err := Open(path, "127.0.0.1:0", "unused")
	if err != nil {
		t.Fatal(err)
	}
	defer reopened.Close()
	if isLegacyAdminHash(reopened.GetSettings().AdminPassHashHex) || !reopened.VerifyAdminPassword("old-password") {
		t.Fatal("upgraded hash was not persisted")
	}
}

func TestNewInstallAndPasswordChangeUseSaltedHash(t *testing.T) {
	st, err := Open(filepath.Join(t.TempDir(), "state.json"), "127.0.0.1:0", "initial-pass")
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	if isLegacyAdminHash(st.GetSettings().AdminPassHashHex) || !st.VerifyAdminPassword("initial-pass") {
		t.Fatal("a fresh install must store a salted hash")
	}
	if _, err := st.UpdateSettings("", "", nil, 0, true, "changed-pass"); err != nil {
		t.Fatal(err)
	}
	if isLegacyAdminHash(st.GetSettings().AdminPassHashHex) || !st.VerifyAdminPassword("changed-pass") || st.VerifyAdminPassword("initial-pass") {
		t.Fatal("password change must store a salted hash of the new password")
	}
}
