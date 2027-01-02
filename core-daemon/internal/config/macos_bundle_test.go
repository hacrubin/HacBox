package config_test

import (
	"regexp"
	"testing"

	"github.com/hacrubin/hacbox/core-daemon/internal/config"
	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

func TestMacBundlePrefixBoundaries(t *testing.T) {
	const root = "/Users/me.appdata/Applications/Editor [Dev].APP"
	exe := root + "/Contents/Frameworks/Helper.app/Contents/MacOS/Helper"
	rx, name := config.CompilePerAppEntryRegex(model.PerAppEntry{MatchMode: model.MatchModeBundlePrefix, ExecPath: exe})
	if name != "" || rx == "" {
		t.Fatalf("invalid bundle rule %q %q", rx, name)
	}
	re := regexp.MustCompile(rx)
	for _, p := range []string{root, root + "/Contents/MacOS/Editor", exe} {
		if !re.MatchString(p) {
			t.Errorf("missed path inside the application: %s", p)
		}
	}
	for _, p := range []string{root + ".copy/Contents/MacOS/Editor", "/Users/me.appdata/Other.app/Contents/MacOS/Helper"} {
		if re.MatchString(p) {
			t.Errorf("matched unrelated path: %s", p)
		}
	}
	for _, p := range []string{"", "/Applications", "/Users/me.application", "/Applications/.app", "relative.app"} {
		rx, name := config.CompilePerAppEntryRegex(model.PerAppEntry{MatchMode: model.MatchModeBundlePrefix, Pattern: p})
		if rx != "" || name != "" {
			t.Errorf("accepted broad or malformed bundle prefix: %q", p)
		}
	}
}
