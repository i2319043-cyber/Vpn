package store

import (
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"testing"
)

// TestAndroidVersionMatchesGradle guards the one bug that is invisible from the server side.
//
// The Control Plane advertises CurrentAndroidVersionCode to the commercial app. That app never
// asks GitHub for updates — it only asks the panel. If the panel's number is lower than the
// APK a customer installed, the phone concludes "nothing newer" and the fix never arrives.
// That is not hypothetical: the server sat on 21 while the APK was 26, and every release in
// between silently failed to reach anyone.
//
// The version lives in two files that a human edits by hand, so the only reliable protection
// is comparing them automatically.
func TestAndroidVersionMatchesGradle(t *testing.T) {
	gradlePath := filepath.Join("..", "..", "apps", "android-client", "app", "build.gradle.kts")
	raw, err := os.ReadFile(gradlePath)
	if err != nil {
		t.Skipf("gradle file not available (%v) — skipping cross-check outside the repo checkout", err)
	}
	content := string(raw)

	codeRe := regexp.MustCompile(`(?m)^\s*versionCode = (\d+)`)
	nameRe := regexp.MustCompile(`(?m)^\s*versionName = "([^"]+)"`)

	codeMatch := codeRe.FindStringSubmatch(content)
	nameMatch := nameRe.FindStringSubmatch(content)
	if codeMatch == nil || nameMatch == nil {
		t.Fatalf("could not parse versionCode/versionName from %s", gradlePath)
	}

	gradleCode, err := strconv.Atoi(codeMatch[1])
	if err != nil {
		t.Fatalf("versionCode is not a number: %q", codeMatch[1])
	}
	gradleName := strings.TrimSpace(nameMatch[1])

	if CurrentAndroidVersionCode != gradleCode {
		t.Errorf("version mismatch: build.gradle.kts says %d, store.CurrentAndroidVersionCode says %d.\n"+
			"The panel would tell every phone there is nothing to install. Run: sudo ./scripts/release.sh <version>",
			gradleCode, CurrentAndroidVersionCode)
	}
	if CurrentAndroidVersionName != gradleName {
		t.Errorf("version name mismatch: build.gradle.kts says %q, store.CurrentAndroidVersionName says %q",
			gradleName, CurrentAndroidVersionName)
	}
}

// TestAdminVersionLooksSameShape keeps the admin edition honest too: it is a separate APK
// with its own versionCode, advertised through the same mechanism.
func TestAdminVersionLooksSameShape(t *testing.T) {
	gradlePath := filepath.Join("..", "..", "apps", "android-client", "admin", "build.gradle.kts")
	raw, err := os.ReadFile(gradlePath)
	if err != nil {
		t.Skipf("admin gradle file not available (%v)", err)
	}
	content := string(raw)

	codeRe := regexp.MustCompile(`(?m)^\s*versionCode = (\d+)`)
	nameRe := regexp.MustCompile(`(?m)^\s*versionName = "([^"]+)"`)
	codeMatch := codeRe.FindStringSubmatch(content)
	nameMatch := nameRe.FindStringSubmatch(content)
	if codeMatch == nil || nameMatch == nil {
		t.Fatalf("could not parse admin versionCode/versionName")
	}
	adminCode, err := strconv.Atoi(codeMatch[1])
	if err != nil {
		t.Fatalf("admin versionCode is not a number: %q", codeMatch[1])
	}
	if CurrentAdminVersionCode != adminCode {
		t.Errorf("admin version mismatch: build.gradle.kts says %d, store.CurrentAdminVersionCode says %d.\n"+
			"The admin APK would never advertise an update.", adminCode, CurrentAdminVersionCode)
	}
	if CurrentAdminVersionName != strings.TrimSpace(nameMatch[1]) {
		t.Errorf("admin version name mismatch: build.gradle.kts %q vs store %q",
			strings.TrimSpace(nameMatch[1]), CurrentAdminVersionName)
	}
}
