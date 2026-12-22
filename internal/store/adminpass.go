package store

import (
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/binary"
	"fmt"
	"strconv"
	"strings"
)

// Admin passwords are stored as PBKDF2-HMAC-SHA256 with a random per-password salt:
//
//	pbkdf2-sha256$<iterations>$<salt b64>$<hash b64>
//
// The settings field keeps its historical name (AdminPassHashHex) so stored settings and
// backups stay readable. Older installations hold the legacy unsalted SHA-256 hex digest;
// VerifyAdminPassword still accepts it and upgrades it to the new format on the next
// successful login, so no operator action is needed.
const (
	adminPassScheme     = "pbkdf2-sha256"
	adminPassSaltBytes  = 16
	adminPassKeyBytes   = 32
	maxAdminPasswordLen = 1024
)

// adminPassIterations follows the OWASP guidance for PBKDF2-HMAC-SHA256. It is a variable only
// so that tests can lower it; production code never changes it.
var adminPassIterations = 600_000

// pbkdf2SHA256 implements RFC 8018 PBKDF2 with HMAC-SHA256. It is written out here (the module
// targets Go 1.23, where crypto/pbkdf2 does not exist yet) to avoid a new dependency that the
// VPS auto-updater would have to download while building.
func pbkdf2SHA256(password, salt []byte, iterations, keyLen int) []byte {
	prf := hmac.New(sha256.New, password)
	hLen := prf.Size()
	blocks := (keyLen + hLen - 1) / hLen
	out := make([]byte, 0, blocks*hLen)
	u := make([]byte, hLen)
	var counter [4]byte
	for block := 1; block <= blocks; block++ {
		prf.Reset()
		prf.Write(salt)
		binary.BigEndian.PutUint32(counter[:], uint32(block))
		prf.Write(counter[:])
		out = prf.Sum(out)
		t := out[len(out)-hLen:]
		copy(u, t)
		for n := 2; n <= iterations; n++ {
			prf.Reset()
			prf.Write(u)
			u = prf.Sum(u[:0])
			for i := range t {
				t[i] ^= u[i]
			}
		}
	}
	return out[:keyLen]
}

// HashAdminPassword returns a salted, slow hash of the admin password for storage.
func HashAdminPassword(password string) (string, error) {
	salt := make([]byte, adminPassSaltBytes)
	if _, err := rand.Read(salt); err != nil {
		return "", err
	}
	key := pbkdf2SHA256([]byte(password), salt, adminPassIterations, adminPassKeyBytes)
	return fmt.Sprintf("%s$%d$%s$%s", adminPassScheme, adminPassIterations,
		base64.RawStdEncoding.EncodeToString(salt), base64.RawStdEncoding.EncodeToString(key)), nil
}

func isLegacyAdminHash(stored string) bool {
	return !strings.HasPrefix(stored, adminPassScheme+"$")
}

// checkAdminPassword compares password with a stored value in either format.
func checkAdminPassword(password, stored string) bool {
	if len(password) > maxAdminPasswordLen {
		return false
	}
	if isLegacyAdminHash(stored) {
		return subtle.ConstantTimeCompare([]byte(HashPassword(password)), []byte(stored)) == 1
	}
	parts := strings.Split(stored, "$")
	if len(parts) != 4 {
		return false
	}
	iterations, err := strconv.Atoi(parts[1])
	if err != nil || iterations < 1 || iterations > 10_000_000 {
		return false
	}
	salt, err := base64.RawStdEncoding.DecodeString(parts[2])
	if err != nil || len(salt) == 0 {
		return false
	}
	want, err := base64.RawStdEncoding.DecodeString(parts[3])
	if err != nil || len(want) == 0 {
		return false
	}
	got := pbkdf2SHA256([]byte(password), salt, iterations, len(want))
	return subtle.ConstantTimeCompare(got, want) == 1
}

// VerifyAdminPassword checks admin login credentials. A correct password stored in the legacy
// unsalted format is transparently re-hashed with the current scheme.
func (s *Store) VerifyAdminPassword(password string) bool {
	s.mu.RLock()
	stored := s.settings.AdminPassHashHex
	s.mu.RUnlock()

	if !checkAdminPassword(password, stored) {
		return false
	}
	if isLegacyAdminHash(stored) {
		s.upgradeAdminPasswordHash(password, stored)
	}
	return true
}

func (s *Store) upgradeAdminPasswordHash(password, legacy string) {
	upgraded, err := HashAdminPassword(password)
	if err != nil {
		return
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	// Skip if the password was changed concurrently.
	if s.settings.AdminPassHashHex != legacy {
		return
	}
	s.settings.AdminPassHashHex = upgraded
	_ = s.saveLocked()
}
