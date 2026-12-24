package cloudsync

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/pbkdf2"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"strings"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
)

const (
	SchemaVersion     = 1
	EngineVersion     = 2
	DefaultFileName   = "hacbox-sync-v1.json"
	DefaultKDF        = "pbkdf2-sha256"
	DefaultIterations = 120000
	ProviderNone      = "NONE"
	ProviderWebDAV    = "WEBDAV"
)

var (
	ErrRemoteNotFound = errors.New("cloud sync file not found")
	ErrAuthFailed     = errors.New("WebDAV authentication failed")
	ErrPasswordNeeded = errors.New("cloud backup is encrypted; enter your sync password to decrypt")
	ErrDecryptFailed  = errors.New("failed to decrypt cloud backup; check your sync password")
	ErrRemoteConflict = errors.New("cloud backup was modified concurrently by another device")
)

// ModuleEnvelope stores one independently versioned, decoupled sync domain.
// Unknown future module IDs and unrecognized platforms are preserved untouched across partial pushes.
type ModuleEnvelope struct {
	Version     int             `json:"version"`
	Scope       string          `json:"scope"` // "shared" | "platform"
	UpdatedAtMs int64           `json:"updatedAtMs"`
	DeviceName  string          `json:"deviceName"`
	Platform    string          `json:"platform"`
	Hash        string          `json:"hash,omitempty"`
	ItemCount   int             `json:"itemCount,omitempty"`
	Data        json.RawMessage `json:"data"`
}

// ModuleMeta carries non-sensitive per-module summary metadata on the outer Envelope
// (zero node names, server addresses, or user secrets are ever exposed outside ciphertext).
type ModuleMeta struct {
	Version     int      `json:"version"`
	Scope       string   `json:"scope"`
	UpdatedAtMs int64    `json:"updatedAtMs"`
	DeviceName  string   `json:"deviceName"`
	Platform    string   `json:"platform"`
	Platforms   []string `json:"platforms,omitempty"`
	Hash        string   `json:"hash,omitempty"`
	ItemCount   int      `json:"itemCount,omitempty"`
}

// Envelope is the outer wire document stored on WebDAV.
// SchemaVersion stays 1 for full backward compatibility with v0.2.x Android & Desktop clients,
// while EngineVersion=2 + ModuleMetas unlock decoupled per-module sync in v0.3+.
type Envelope struct {
	SchemaVersion int                   `json:"schemaVersion"`
	EngineVersion int                   `json:"engineVersion,omitempty"`
	Encrypted     bool                  `json:"encrypted"`
	KDF           string                `json:"kdf,omitempty"`
	Iterations    int                   `json:"iterations,omitempty"`
	Salt          string                `json:"salt,omitempty"`
	Nonce         string                `json:"nonce,omitempty"`
	Ciphertext    string                `json:"ciphertext,omitempty"`
	Payload       *SyncPayload          `json:"payload,omitempty"`
	UpdatedAtMs   int64                 `json:"updatedAtMs"`
	DeviceName    string                `json:"deviceName"`
	Platform      string                `json:"platform"` // android | windows | darwin | linux
	GroupCount    int                   `json:"groupCount"`
	ProfileCount  int                   `json:"profileCount"`
	RuleCount     int                   `json:"ruleCount"`
	ModuleMetas   map[string]ModuleMeta `json:"moduleMetas,omitempty"`
}

// SyncPayload is the portable cross-platform configuration payload.
// Top-level v1 fields remain projected in lockstep with v2 `Modules` so v0.2.x clients can still
// restore v0.3 backups cleanly, while v0.3+ clients operate on decoupled per-module envelopes.
type SyncPayload struct {
	SchemaVersion     int                        `json:"schemaVersion"`
	EngineVersion     int                        `json:"engineVersion,omitempty"`
	UpdatedAtMs       int64                      `json:"updatedAtMs"`
	DeviceName        string                     `json:"deviceName"`
	Platform          string                     `json:"platform"`
	Groups            []model.ProxyGroup         `json:"groups"`
	Profiles          []model.ProxyProfile       `json:"profiles"`
	Rules             []model.RoutingRule        `json:"rules"`
	RoutingProfiles   []model.RoutingProfile     `json:"routingProfiles,omitempty"`
	PolicyGroups      []model.PolicyGroup        `json:"policyGroups,omitempty"`
	CustomRuleSets    []model.RuleSetEntry       `json:"customRuleSets,omitempty"`
	SharedSettings    SharedSettings             `json:"sharedSettings"`
	PlatformSnapshots map[string]json.RawMessage `json:"platformSnapshots,omitempty"`
	Modules           map[string]ModuleEnvelope  `json:"modules,omitempty"`
}

// SharedSettings carries settings safe to synchronize across Android, Windows, and macOS.
// Local transport/port/driver/sync-credential fields are intentionally excluded.
type SharedSettings struct {
	OutboundMode           string `json:"outboundMode"`
	AllowLan               bool   `json:"allowLan"`
	StrictRoute            bool   `json:"strictRoute"`
	Ipv6Mode               string `json:"ipv6Mode"`
	TunMtu                 int    `json:"tunMtu"`
	TunStack               string `json:"tunStack"`
	SniffEnabled           bool   `json:"sniffEnabled"`
	ResolveDestination     bool   `json:"resolveDestination"`
	BypassLan              bool   `json:"bypassLan"`
	BypassLanInCore        bool   `json:"bypassLanInCore"`
	RuleSetSource          string `json:"ruleSetSource"`
	RemoteDns              string `json:"remoteDns"`
	RemoteDnsStrategy      string `json:"remoteDnsStrategy"`
	DirectDns              string `json:"directDns"`
	DirectDnsStrategy      string `json:"directDnsStrategy"`
	LocalDnsDomainSuffixes string `json:"localDnsDomainSuffixes,omitempty"`
	ServerDomainStrategy   string `json:"serverDomainStrategy"`
	EnableDnsRouting       bool   `json:"enableDnsRouting"`
	EnableFakeDns          bool   `json:"enableFakeDns"`
	UrlTestUrl             string `json:"urlTestUrl"`
	UrlTestConcurrency     int    `json:"urlTestConcurrency"`
	ThemeMode              string `json:"themeMode"`
	PureBlackDark          bool   `json:"pureBlackDark"`
	SeedColorIndex         int    `json:"seedColorIndex"`
	Language               string `json:"language"`
	ProxySortMode          string `json:"proxySortMode"`
	DashboardStyle         string `json:"dashboardStyle,omitempty"`
	ProxyGridColumns       int    `json:"proxyGridColumns,omitempty"`
	PolicyGroupsEnabled    bool   `json:"policyGroupsEnabled,omitempty"`
	StripGroupEmojis       *bool  `json:"stripGroupEmojis,omitempty"`
	OverrideJson           string `json:"overrideJson,omitempty"`
	ActiveRoutingProfileID string `json:"activeRoutingProfileId,omitempty"`
}

type DesktopPlatformSnapshot struct {
	PerAppEnabled       bool                 `json:"perAppEnabled"`
	PerAppBypassMode    bool                 `json:"perAppBypassMode"`
	PerAppEntries       []model.PerAppEntry  `json:"perAppEntries"`
	PerAppBypassEntries *[]model.PerAppEntry `json:"perAppBypassEntries,omitempty"`
	PerAppProxyEntries  *[]model.PerAppEntry `json:"perAppProxyEntries,omitempty"`
	TunAppBundles       []string             `json:"tunAppBundles"`
	TunBypassBundles    *[]string            `json:"tunBypassBundles,omitempty"`
	TunProxyBundles     *[]string            `json:"tunProxyBundles,omitempty"`
	WinBridgeBundles    *[]string            `json:"winBridgeBundles,omitempty"`
	WinBridgeEntries    *[]model.PerAppEntry `json:"winBridgeEntries,omitempty"`
}

type RemoteModuleInfo struct {
	ID          string `json:"id"`
	Scope       string `json:"scope"`
	Version     int    `json:"version"`
	Present     bool   `json:"present"`
	Compatible  bool   `json:"compatible"`
	ItemCount   int    `json:"itemCount"`
	LocalCount  int    `json:"localCount"`
	UpdatedAtMs int64  `json:"updatedAtMs"`
	DeviceName  string `json:"deviceName"`
	Platform    string `json:"platform"`
	Changed     bool   `json:"changed"`
}

type RemoteMeta struct {
	Exists        bool               `json:"exists"`
	Encrypted     bool               `json:"encrypted"`
	SchemaVersion int                `json:"schemaVersion,omitempty"`
	EngineVersion int                `json:"engineVersion,omitempty"`
	UpdatedAtMs   int64              `json:"updatedAtMs"`
	DeviceName    string             `json:"deviceName"`
	Platform      string             `json:"platform"`
	GroupCount    int                `json:"groupCount"`
	ProfileCount  int                `json:"profileCount"`
	RuleCount     int                `json:"ruleCount"`
	SizeBytes     int64              `json:"sizeBytes"`
	Modules       []RemoteModuleInfo `json:"modules,omitempty"`
}

func buildEnvelopeModuleMetas(mods map[string]ModuleEnvelope) map[string]ModuleMeta {
	if len(mods) == 0 {
		return nil
	}
	out := make(map[string]ModuleMeta, len(mods))
	for id, m := range mods {
		mm := ModuleMeta{
			Version:     m.Version,
			Scope:       m.Scope,
			UpdatedAtMs: m.UpdatedAtMs,
			DeviceName:  m.DeviceName,
			Platform:    m.Platform,
			Hash:        m.Hash,
			ItemCount:   m.ItemCount,
		}
		if m.Scope == ScopePlatform && len(m.Data) > 0 {
			var pa perAppData
			if json.Unmarshal(m.Data, &pa) == nil && len(pa.ByPlatform) > 0 {
				plats := make([]string, 0, len(pa.ByPlatform))
				for k, v := range pa.ByPlatform {
					if len(v) > 0 {
						plats = append(plats, k)
					}
				}
				if len(plats) > 0 {
					sortStrings(plats)
					mm.Platforms = plats
				}
			}
		}
		out[id] = mm
	}
	return out
}

func sortStrings(ss []string) {
	for i := 1; i < len(ss); i++ {
		for j := i; j > 0 && ss[j] < ss[j-1]; j-- {
			ss[j], ss[j-1] = ss[j-1], ss[j]
		}
	}
}

func isV2PartialOnly(payload SyncPayload) bool {
	if payload.EngineVersion < EngineVersion {
		return false
	}
	return !canProjectV1(payload.Modules)
}

func EncodeEnvelope(payload SyncPayload, passphrase string) ([]byte, error) {
	// P1-06: Never re-promote a v2 payload whose schemaVersion was explicitly downgraded to 0
	// (or whose v1 core modules fail unified structural eligibility).
	effectiveSchema := payload.SchemaVersion
	if isV2PartialOnly(payload) {
		effectiveSchema = 0
	} else if payload.EngineVersion >= EngineVersion && effectiveSchema <= 0 {
		effectiveSchema = 0
	} else if effectiveSchema <= 0 {
		effectiveSchema = SchemaVersion
	}
	payload.SchemaVersion = effectiveSchema
	env := Envelope{
		SchemaVersion: effectiveSchema,
		EngineVersion: payload.EngineVersion,
		UpdatedAtMs:   payload.UpdatedAtMs,
		DeviceName:    payload.DeviceName,
		Platform:      payload.Platform,
		GroupCount:    len(payload.Groups),
		ProfileCount:  len(payload.Profiles),
		RuleCount:     len(payload.Rules),
		ModuleMetas:   buildEnvelopeModuleMetas(payload.Modules),
	}

	pass := strings.TrimSpace(passphrase)
	if pass == "" {
		env.Encrypted = false
		env.Payload = &payload
		return json.MarshalIndent(env, "", "  ")
	}

	plain, err := json.Marshal(payload)
	if err != nil {
		return nil, err
	}
	salt := make([]byte, 16)
	if _, err := rand.Read(salt); err != nil {
		return nil, err
	}
	nonce := make([]byte, 12)
	if _, err := rand.Read(nonce); err != nil {
		return nil, err
	}
	key, err := pbkdf2.Key(sha256.New, pass, salt, DefaultIterations, 32)
	if err != nil {
		return nil, err
	}
	block, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return nil, err
	}
	ciphertext := gcm.Seal(nil, nonce, plain, nil)

	env.Encrypted = true
	env.KDF = DefaultKDF
	env.Iterations = DefaultIterations
	env.Salt = base64.StdEncoding.EncodeToString(salt)
	env.Nonce = base64.StdEncoding.EncodeToString(nonce)
	env.Ciphertext = base64.StdEncoding.EncodeToString(ciphertext)
	return json.MarshalIndent(env, "", "  ")
}

func ParseRemoteMeta(raw []byte) (*RemoteMeta, error) {
	var env Envelope
	if err := json.Unmarshal(raw, &env); err != nil {
		return nil, fmt.Errorf("invalid cloud sync document: %w", err)
	}
	if env.SchemaVersion <= 0 && env.EngineVersion < EngineVersion {
		return nil, fmt.Errorf("unsupported cloud sync schema version: %d", env.SchemaVersion)
	}
	meta := &RemoteMeta{
		Exists:        true,
		Encrypted:     env.Encrypted,
		SchemaVersion: env.SchemaVersion,
		EngineVersion: env.EngineVersion,
		UpdatedAtMs:   env.UpdatedAtMs,
		DeviceName:    env.DeviceName,
		Platform:      env.Platform,
		GroupCount:    env.GroupCount,
		ProfileCount:  env.ProfileCount,
		RuleCount:     env.RuleCount,
		SizeBytes:     int64(len(raw)),
	}
	if !env.Encrypted && env.Payload != nil {
		if meta.GroupCount == 0 {
			meta.GroupCount = len(env.Payload.Groups)
		}
		if meta.ProfileCount == 0 {
			meta.ProfileCount = len(env.Payload.Profiles)
		}
		if meta.RuleCount == 0 {
			meta.RuleCount = len(env.Payload.Rules)
		}
	}
	return meta, nil
}

// validateRawV1PayloadJSON checks required v1 top-level fields BEFORE Go struct zero-value
// defaults expand missing keys (e.g. `{"payload":{}}`) into nil/empty slices (P1-09 / T26).
func validateRawV1PayloadJSON(rawPayload json.RawMessage, effectiveEngineVersion int) error {
	if effectiveEngineVersion >= EngineVersion {
		return nil
	}
	var obj map[string]json.RawMessage
	if err := json.Unmarshal(rawPayload, &obj); err != nil || obj == nil {
		return errors.New("legacy v1 cloud sync payload is not a JSON object")
	}
	for _, key := range []string{"groups", "profiles", "rules"} {
		val, exists := obj[key]
		if !exists {
			return fmt.Errorf("legacy v1 cloud sync payload missing required '%s' field", key)
		}
		trimmed := strings.TrimSpace(string(val))
		if trimmed == "null" {
			continue
		}
		var arr []json.RawMessage
		if err := json.Unmarshal(val, &arr); err != nil {
			return fmt.Errorf("legacy v1 cloud sync payload has invalid '%s' field", key)
		}
	}
	return nil
}

func validateLegacyCounts(env Envelope, payload *SyncPayload) error {
	if (env.GroupCount > 0 && env.GroupCount != len(payload.Groups)) ||
		(env.ProfileCount > 0 && env.ProfileCount != len(payload.Profiles)) ||
		(env.RuleCount > 0 && env.RuleCount != len(payload.Rules)) {
		return errors.New("legacy backup item counts do not match")
	}
	return nil
}
func DecodeEnvelope(raw []byte, passphrase string) (*SyncPayload, error) {
	var env Envelope
	if err := json.Unmarshal(raw, &env); err != nil {
		return nil, fmt.Errorf("invalid cloud sync document: %w", err)
	}
	if env.SchemaVersion <= 0 && env.EngineVersion < EngineVersion {
		return nil, fmt.Errorf("unsupported cloud sync schema version: %d", env.SchemaVersion)
	}
	if !env.Encrypted {
		if env.Payload == nil {
			return nil, errors.New("cloud sync document missing payload")
		}
		effEngine := env.EngineVersion
		if env.Payload.EngineVersion > effEngine {
			effEngine = env.Payload.EngineVersion
		}
		if effEngine < EngineVersion {
			var rawEnv struct {
				Payload json.RawMessage `json:"payload"`
			}
			if err := json.Unmarshal(raw, &rawEnv); err != nil {
				return nil, fmt.Errorf("invalid cloud sync document: %w", err)
			}
			if err := validateRawV1PayloadJSON(rawEnv.Payload, effEngine); err != nil {
				return nil, err
			}
			if err := validateLegacyCounts(env, env.Payload); err != nil {
				return nil, err
			}
		}
		if env.EngineVersion >= EngineVersion && env.Payload.EngineVersion < EngineVersion {
			env.Payload.EngineVersion = env.EngineVersion
		}
		return env.Payload, nil
	}

	pass := strings.TrimSpace(passphrase)
	if pass == "" {
		return nil, ErrPasswordNeeded
	}
	if kdf := strings.TrimSpace(env.KDF); kdf != "" && !strings.EqualFold(kdf, DefaultKDF) {
		return nil, fmt.Errorf("%w: unsupported KDF %q", ErrDecryptFailed, kdf)
	}
	salt, err := base64.StdEncoding.DecodeString(env.Salt)
	if err != nil {
		return nil, ErrDecryptFailed
	}
	nonce, err := base64.StdEncoding.DecodeString(env.Nonce)
	if err != nil {
		return nil, ErrDecryptFailed
	}
	ciphertext, err := base64.StdEncoding.DecodeString(env.Ciphertext)
	if err != nil {
		return nil, ErrDecryptFailed
	}
	// P1-13: Validate salt/nonce/ciphertext/iterations BEFORE pbkdf2 / gcm.Open so malformed
	// backups return a structured error and can NEVER trigger cipher.gcm.Open panic or CPU DoS.
	if len(salt) < 8 || len(salt) > 64 {
		return nil, ErrDecryptFailed
	}
	iters := env.Iterations
	if iters == 0 {
		iters = DefaultIterations
	}
	if iters < 1 || iters > 1_000_000 {
		return nil, ErrDecryptFailed
	}
	key, err := pbkdf2.Key(sha256.New, pass, salt, iters, 32)
	if err != nil {
		return nil, ErrDecryptFailed
	}
	block, err := aes.NewCipher(key)
	if err != nil {
		return nil, ErrDecryptFailed
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return nil, ErrDecryptFailed
	}
	if len(nonce) != gcm.NonceSize() || len(ciphertext) < gcm.Overhead() {
		return nil, ErrDecryptFailed
	}
	plain, err := gcm.Open(nil, nonce, ciphertext, nil)
	if err != nil {
		return nil, ErrDecryptFailed
	}
	var payload SyncPayload
	if err := json.Unmarshal(plain, &payload); err != nil {
		return nil, fmt.Errorf("decrypted payload invalid: %w", err)
	}
	effEngine := env.EngineVersion
	if payload.EngineVersion > effEngine {
		effEngine = payload.EngineVersion
	}
	if effEngine < EngineVersion {
		if err := validateRawV1PayloadJSON(plain, effEngine); err != nil {
			return nil, err
		}
		if err := validateLegacyCounts(env, &payload); err != nil {
			return nil, err
		}
	}
	if env.EngineVersion >= EngineVersion && payload.EngineVersion < EngineVersion {
		payload.EngineVersion = env.EngineVersion
	}
	return &payload, nil
}
