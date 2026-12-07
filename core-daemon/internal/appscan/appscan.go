package appscan

import (
	"crypto/sha1"
	"encoding/base64"
	"encoding/hex"
	"os"
	"path/filepath"
	"strings"
)

func iconCachePath(iconDir, key string) string {
	h := sha1.Sum([]byte(strings.ToLower(strings.TrimSpace(key))))
	return filepath.Join(iconDir, hex.EncodeToString(h[:])+".png")
}

func readCachedIconDataURI(path string) string {
	raw, err := os.ReadFile(path)
	if err != nil || len(raw) == 0 {
		return ""
	}
	return "data:image/png;base64," + base64.StdEncoding.EncodeToString(raw)
}
