package engine

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/netip"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"time"

	"github.com/hacrubin/hacbox/core-daemon/internal/model"
	"github.com/hacrubin/hacbox/core-daemon/internal/userfile"
	"github.com/sagernet/sing-box/common/srs"
	"github.com/sagernet/sing-box/option"
	sbrule "github.com/sagernet/sing-box/route/rule"
	sjson "github.com/sagernet/sing/common/json"
)

const maxRuleSetBytes = 32 * 1024 * 1024

var validRuleSetTagRe = regexp.MustCompile(`^[a-zA-Z0-9][a-zA-Z0-9._@!-]{0,63}$`)

var BundledRuleSetTags = []string{
	"geosite-private",
	"geosite-cn",
	"geosite-geolocation-!cn",
	"geosite-telegram",
	"geosite-category-ai-!cn",
	"geosite-category-ads-all",
	"geoip-cn",
}

type CatalogRuleSet struct {
	Tag      string `json:"tag"`
	Name     string `json:"name"`
	Category string `json:"category"`
}

// RecommendedCatalog contains verified official SagerNet binary (.srs) rule-sets
// that users can install on demand in one click.
var RecommendedCatalog = []CatalogRuleSet{
	{Tag: "geosite-openai", Name: "OpenAI", Category: "AI"},
	{Tag: "geosite-anthropic", Name: "Anthropic / Claude", Category: "AI"},
	{Tag: "geosite-google", Name: "Google", Category: "Global"},
	{Tag: "geosite-youtube", Name: "YouTube", Category: "Media"},
	{Tag: "geosite-netflix", Name: "Netflix", Category: "Media"},
	{Tag: "geosite-disney", Name: "Disney+", Category: "Media"},
	{Tag: "geosite-spotify", Name: "Spotify", Category: "Media"},
	{Tag: "geosite-github", Name: "GitHub", Category: "Dev"},
	{Tag: "geosite-apple", Name: "Apple", Category: "Global"},
	{Tag: "geosite-microsoft", Name: "Microsoft", Category: "Global"},
	{Tag: "geosite-bilibili", Name: "Bilibili", Category: "CN"},
	{Tag: "geosite-steam", Name: "Steam", Category: "Gaming"},
}

func IsBundledRuleSetTag(tag string) bool {
	norm := strings.ToLower(strings.TrimSpace(tag))
	for _, b := range BundledRuleSetTags {
		if b == norm {
			return true
		}
	}
	return false
}

func ValidateRuleSetTag(raw string) (string, error) {
	tag := strings.ToLower(strings.TrimSpace(raw))
	if tag == "" {
		return "", fmt.Errorf("rule-set tag is required")
	}
	if strings.Contains(tag, "..") || !validRuleSetTagRe.MatchString(tag) {
		return "", fmt.Errorf("invalid rule-set tag: %q", tag)
	}
	return tag, nil
}

func NormalizeRuleSetFormat(format, rawURL string) string {
	f := strings.ToLower(strings.TrimSpace(format))
	if f == "source" || f == "json" {
		return "source"
	}
	if f == "binary" || f == "srs" {
		return "binary"
	}
	u := strings.ToLower(strings.TrimSpace(rawURL))
	if idx := strings.IndexAny(u, "?#"); idx >= 0 {
		u = u[:idx]
	}
	if strings.HasSuffix(u, ".json") {
		return "source"
	}
	return "binary"
}

func sagerNetUrls(tag, source string) []string {
	repo := "sing-geosite"
	if strings.HasPrefix(tag, "geoip-") {
		repo = "sing-geoip"
	}
	jsDelivr := fmt.Sprintf("https://cdn.jsdelivr.net/gh/SagerNet/%s@rule-set/%s.srs", repo, tag)
	githubRaw := fmt.Sprintf("https://raw.githubusercontent.com/SagerNet/%s/rule-set/%s.srs", repo, tag)
	if strings.EqualFold(source, "GITHUB_FIRST") {
		return []string{githubRaw, jsDelivr}
	}
	return []string{jsDelivr, githubRaw}
}

type RuleSetManager struct {
	dataDir           string
	bundledDir        string
	httpClientFactory func(proxyPort int) *http.Client
}

func NewRuleSetManager(dataDir, bundledDir string) *RuleSetManager {
	return &RuleSetManager{
		dataDir:    filepath.Join(dataDir, "rulesets"),
		bundledDir: bundledDir,
	}
}

func (m *RuleSetManager) EnsureBundled() error {
	if err := os.MkdirAll(m.dataDir, 0o755); err != nil {
		return err
	}
	if m.bundledDir == "" {
		return nil
	}
	for _, tag := range BundledRuleSetTags {
		dest := filepath.Join(m.dataDir, tag+".srs")
		if isValidSrsFile(dest) {
			continue
		}
		src := filepath.Join(m.bundledDir, tag+".srs")
		raw, err := os.ReadFile(src)
		if err != nil || ValidateRuleSetPayload("binary", raw) != nil {
			continue
		}
		if err := userfile.Replace(dest, raw); err != nil {
			return err
		}
	}
	return nil
}

// ResolvePaths maps every requested tag that has a valid local .srs or .json rule-set
// on disk to its absolute path. All custom rule-sets are served as type:"local" for
// 100% offline-safe sing-box startup.
func (m *RuleSetManager) ResolvePaths(tags []string) map[string]string {
	_ = m.EnsureBundled()
	return m.resolvePaths(tags, false)
}

// PreviewPaths resolves the same rule sets without creating or repairing the
// user cache. A bundled file can be read directly if installation is pending.
func (m *RuleSetManager) PreviewPaths(tags []string) map[string]string {
	return m.resolvePaths(tags, true)
}

func (m *RuleSetManager) resolvePaths(tags []string, bundledFallback bool) map[string]string {
	out := make(map[string]string)
	for _, raw := range tags {
		tag, err := ValidateRuleSetTag(raw)
		if err != nil {
			continue
		}
		if _, ok := out[tag]; ok {
			continue
		}
		srsPath := filepath.Join(m.dataDir, tag+".srs")
		if isValidSrsFile(srsPath) {
			out[tag] = srsPath
			continue
		}
		if bundledFallback && m.bundledDir != "" && IsBundledRuleSetTag(tag) {
			bundled := filepath.Join(m.bundledDir, tag+".srs")
			if isValidSrsFile(bundled) {
				out[tag] = bundled
				continue
			}
		}
		jsonPath := filepath.Join(m.dataDir, tag+".json")
		if isValidJsonRuleSetFile(jsonPath) {
			out[tag] = jsonPath
		}
	}
	return out
}

func (m *RuleSetManager) LocalFileInfo(tag, format string) (int64, bool) {
	safeTag, err := ValidateRuleSetTag(tag)
	if err != nil {
		return 0, false
	}
	ext := ".srs"
	if NormalizeRuleSetFormat(format, "") == "source" {
		ext = ".json"
	}
	fp := filepath.Join(m.dataDir, safeTag+ext)
	info, err := os.Stat(fp)
	if err != nil || info.IsDir() {
		return 0, false
	}
	if ext == ".json" {
		return info.Size(), isValidJsonRuleSetFile(fp)
	}
	return info.Size(), isValidSrsFile(fp)
}

func (m *RuleSetManager) ListEntries(custom []model.RuleSetEntry) []model.RuleSetEntry {
	_ = m.EnsureBundled()
	return m.PreviewEntries(custom)
}

// PreviewEntries lists local metadata without seeding the bundled cache.
func (m *RuleSetManager) PreviewEntries(custom []model.RuleSetEntry) []model.RuleSetEntry {
	out := make([]model.RuleSetEntry, 0, len(BundledRuleSetTags)+len(custom))
	for _, tag := range BundledRuleSetTags {
		sz, ready := m.LocalFileInfo(tag, "binary")
		var modMs int64
		if st, err := os.Stat(filepath.Join(m.dataDir, tag+".srs")); err == nil {
			modMs = st.ModTime().UnixMilli()
		}
		out = append(out, model.RuleSetEntry{
			Tag:                  tag,
			Name:                 tag,
			SourceType:           "BUNDLED",
			Format:               "binary",
			MirrorAware:          true,
			AutoUpdateIntervalHr: 24,
			FileSizeBytes:        sz,
			LastUpdatedMs:        modMs,
			Ready:                ready,
		})
	}
	for _, entry := range custom {
		if IsBundledRuleSetTag(entry.Tag) {
			continue
		}
		cp := entry
		cp.Format = NormalizeRuleSetFormat(cp.Format, cp.URL)
		sz, ready := m.LocalFileInfo(cp.Tag, cp.Format)
		cp.FileSizeBytes = sz
		cp.Ready = ready
		out = append(out, cp)
	}
	return out
}

func (m *RuleSetManager) DownloadEntry(
	ctx context.Context,
	entry model.RuleSetEntry,
	source string,
	proxyPort int,
) (model.RuleSetEntry, error) {
	out, file, err := m.FetchEntry(ctx, entry, source, proxyPort)
	if err != nil {
		return entry, err
	}
	if err := os.MkdirAll(m.dataDir, 0o755); err != nil {
		return entry, err
	}
	data, ext, alternate := file.SrsData, ".srs", ".json"
	if file.HasJson {
		data, ext, alternate = file.JsonData, ".json", ".srs"
	}
	if err := userfile.Replace(filepath.Join(m.dataDir, file.Tag+ext), data); err != nil {
		return entry, err
	}
	_ = os.Remove(filepath.Join(m.dataDir, file.Tag+alternate))
	return out, nil
}

// FetchEntry validates the download without publishing it to the live cache.
func (m *RuleSetManager) FetchEntry(
	ctx context.Context,
	entry model.RuleSetEntry,
	source string,
	proxyPort int,
) (model.RuleSetEntry, RuleSetFileBackup, error) {
	return m.fetchEntry(ctx, entry, source, proxyPort, false)
}

// FetchViaProxy keeps bootstrap requests on the temporary loopback listener.
func (m *RuleSetManager) FetchViaProxy(ctx context.Context, entry model.RuleSetEntry, source string, proxyPort int) (model.RuleSetEntry, RuleSetFileBackup, error) {
	return m.fetchEntry(ctx, entry, source, proxyPort, true)
}

func (m *RuleSetManager) fetchEntry(ctx context.Context, entry model.RuleSetEntry, source string, proxyPort int, proxyOnly bool) (model.RuleSetEntry, RuleSetFileBackup, error) {
	tag, err := ValidateRuleSetTag(entry.Tag)
	if err != nil {
		return entry, RuleSetFileBackup{}, err
	}
	sourceType := strings.ToUpper(strings.TrimSpace(entry.SourceType))
	if sourceType == "" {
		if strings.TrimSpace(entry.URL) == "" {
			sourceType = "CATALOG"
		} else {
			sourceType = "REMOTE_URL"
		}
	}

	format := NormalizeRuleSetFormat(entry.Format, entry.URL)
	var urls []string
	if sourceType == "CATALOG" || sourceType == "BUNDLED" {
		format = "binary"
		urls = sagerNetUrls(tag, source)
	} else {
		rawURL := strings.TrimSpace(entry.URL)
		parsed, parseErr := url.Parse(rawURL)
		if parseErr != nil || (parsed.Scheme != "https" && parsed.Scheme != "http") || parsed.Host == "" {
			return entry, RuleSetFileBackup{}, fmt.Errorf("invalid rule-set URL: must be http(s)")
		}
		urls = []string{rawURL}
	}

	allLocal := len(urls) > 0
	for _, u := range urls {
		if !isLocalOrPrivateURL(u) {
			allLocal = false
			break
		}
	}
	makeClient := func(port int) *http.Client {
		if m.httpClientFactory != nil {
			return m.httpClientFactory(port)
		}
		return m.newHTTPClient(port)
	}
	var body []byte
	if proxyOnly {
		if proxyPort < 1 || proxyPort > 65535 {
			return entry, RuleSetFileBackup{}, fmt.Errorf("invalid bootstrap proxy port")
		}
		body, err = fetchValidatedRuleSet(ctx, makeClient(proxyPort), urls, format)
	} else if proxyPort > 0 && !allLocal {
		// P2-07: Bound the proxy attempt to at most half the remaining budget (capped at 12s)
		// so a hanging or slow local proxy always leaves enough time for direct fallback.
		proxyBudget := 12 * time.Second
		if dl, ok := ctx.Deadline(); ok {
			if rem := time.Until(dl) / 2; rem > 0 && rem < proxyBudget {
				proxyBudget = rem
			}
		}
		proxyCtx, proxyCancel := context.WithTimeout(ctx, proxyBudget)
		body, err = fetchValidatedRuleSet(proxyCtx, makeClient(proxyPort), urls, format)
		proxyCancel()
		if err != nil && ctx.Err() == nil {
			if directBody, directErr := fetchValidatedRuleSet(ctx, makeClient(0), urls, format); directErr == nil {
				body, err = directBody, nil
			}
		}
	} else {
		body, err = fetchValidatedRuleSet(ctx, makeClient(0), urls, format)
	}
	if err != nil {
		return entry, RuleSetFileBackup{}, err
	}

	out := entry
	out.Tag = tag
	if strings.TrimSpace(out.Name) == "" {
		out.Name = tag
	}
	out.SourceType = sourceType
	out.Format = format
	out.FileSizeBytes = int64(len(body))
	out.LastUpdatedMs = time.Now().UnixMilli()
	out.LastError = ""
	out.Ready = true
	file := RuleSetFileBackup{Tag: tag}
	if format == "source" {
		file.HasJson, file.JsonData, file.SrsAbsent = true, body, true
	} else {
		file.HasSrs, file.SrsData, file.JsonAbsent = true, body, true
	}
	return out, file, nil
}

// RuleSetFileBackup snapshots on-disk .srs/.json files for a single tag with an explicit
// three-state distinction (present / confirmed absent / read error) so a transient read
// failure during backup can never cause RestoreLocalFiles to delete an untouched cache file.
type RuleSetFileBackup struct {
	Tag         string
	HasSrs      bool
	SrsAbsent   bool
	SrsReadErr  error
	SrsData     []byte
	HasJson     bool
	JsonAbsent  bool
	JsonReadErr error
	JsonData    []byte
}

func (b RuleSetFileBackup) Err() error {
	var errs []string
	if b.SrsReadErr != nil {
		errs = append(errs, fmt.Sprintf("%s.srs: %v", b.Tag, b.SrsReadErr))
	}
	if b.JsonReadErr != nil {
		errs = append(errs, fmt.Sprintf("%s.json: %v", b.Tag, b.JsonReadErr))
	}
	if len(errs) > 0 {
		return fmt.Errorf("backup read failed: %s", strings.Join(errs, "; "))
	}
	return nil
}

func (m *RuleSetManager) BackupLocalFiles(tag string) RuleSetFileBackup {
	safeTag, err := ValidateRuleSetTag(tag)
	if err != nil {
		return RuleSetFileBackup{Tag: tag, SrsReadErr: err, JsonReadErr: err}
	}
	bk := RuleSetFileBackup{Tag: safeTag}
	if raw, err := os.ReadFile(filepath.Join(m.dataDir, safeTag+".srs")); err == nil {
		bk.HasSrs = true
		bk.SrsData = raw
	} else if os.IsNotExist(err) {
		bk.SrsAbsent = true
	} else {
		bk.SrsReadErr = err
	}
	if raw, err := os.ReadFile(filepath.Join(m.dataDir, safeTag+".json")); err == nil {
		bk.HasJson = true
		bk.JsonData = raw
	} else if os.IsNotExist(err) {
		bk.JsonAbsent = true
	} else {
		bk.JsonReadErr = err
	}
	return bk
}

func (m *RuleSetManager) RestoreLocalFiles(bk RuleSetFileBackup) error {
	safeTag, err := ValidateRuleSetTag(bk.Tag)
	if err != nil {
		return err
	}
	if err := os.MkdirAll(m.dataDir, 0o755); err != nil {
		return fmt.Errorf("restore rule-set dir: %w", err)
	}
	var errs []string
	srsPath := filepath.Join(m.dataDir, safeTag+".srs")
	jsonPath := filepath.Join(m.dataDir, safeTag+".json")
	restoreOne := func(path string, has, absent bool, readErr error, data []byte) {
		if readErr != nil {
			// Backup could not read this file — never delete or overwrite an untouched original.
			errs = append(errs, fmt.Sprintf("refused to alter %s (backup unreadable: %v)", filepath.Base(path), readErr))
			return
		}
		if has {
			if err := userfile.Replace(path, data); err != nil {
				errs = append(errs, fmt.Sprintf("write %s: %v", filepath.Base(path), err))
			}
		} else if absent {
			if err := os.Remove(path); err != nil && !os.IsNotExist(err) {
				errs = append(errs, fmt.Sprintf("remove %s: %v", filepath.Base(path), err))
			}
		}
	}
	restoreOne(srsPath, bk.HasSrs, bk.SrsAbsent, bk.SrsReadErr, bk.SrsData)
	restoreOne(jsonPath, bk.HasJson, bk.JsonAbsent, bk.JsonReadErr, bk.JsonData)
	if len(errs) > 0 {
		return fmt.Errorf("restore rule-set %q failed: %s", safeTag, strings.Join(errs, "; "))
	}
	return nil
}

const desktopPublishJournalFile = ".publish-journal.json"

type desktopJournalTagBackup struct {
	Tag            string `json:"tag"`
	SrsBackupName  string `json:"srsBackupName,omitempty"`
	JsonBackupName string `json:"jsonBackupName,omitempty"`
}

type desktopPublishJournal struct {
	TxID    string                    `json:"txId"`
	Backups []desktopJournalTagBackup `json:"backups"`
}

type BatchPublishHandle struct {
	dir         string
	journalPath string
	journal     desktopPublishJournal
}

// A desktop and service process may overlap during handoff. The same lock must
// span reading the commit marker, publishing files and retiring the journal.
func (m *RuleSetManager) LockPublication() (*os.File, error) {
	if err := os.MkdirAll(m.dataDir, 0o755); err != nil {
		return nil, err
	}
	return userfile.LockWait(filepath.Join(m.dataDir, ".publish.lock"), true, 3*time.Second)
}

func validJournalTx(id string) bool {
	return id != "" && filepath.Base(id) == id && !strings.ContainsAny(id, "/\\:") && id != "." && id != ".."
}

// BeginBatchPublish implements crash-safe on-disk WAL rule-set publishing for Desktop (P1-11 / T28).
// Backs up every touched tag's .srs/.json to disk and writes `.publish-journal.json` BEFORE
// mutating any live cache file. Backups remain on disk until CommitBatchPublish is called AFTER
// Store commits `lastSyncTxId`; any error or process crash before commit restores the batch.
func (m *RuleSetManager) BeginBatchPublish(
	txID string,
	fetched map[string]RuleSetFileBackup,
	removeTags []string,
	staleFailedTags []string,
) (*BatchPublishHandle, error) {
	if err := os.MkdirAll(m.dataDir, 0o755); err != nil {
		return nil, fmt.Errorf("create rulesets dir: %w", err)
	}
	if !validJournalTx(txID) {
		return nil, fmt.Errorf("invalid rule-set transaction")
	}
	if _, err := os.Stat(filepath.Join(m.dataDir, desktopPublishJournalFile)); !os.IsNotExist(err) {
		return nil, fmt.Errorf("pending rule-set journal needs recovery")
	}
	touched := make(map[string]bool)
	var orderedTags []string
	addTag := func(raw string) {
		safe, err := ValidateRuleSetTag(raw)
		if err != nil || IsBundledRuleSetTag(safe) || touched[safe] {
			return
		}
		touched[safe] = true
		orderedTags = append(orderedTags, safe)
	}
	for _, t := range removeTags {
		addTag(t)
	}
	for _, f := range fetched {
		addTag(f.Tag)
	}
	for _, t := range staleFailedTags {
		addTag(t)
	}
	if len(orderedTags) == 0 {
		return nil, nil
	}

	var journalBackups []desktopJournalTagBackup
	var createdBakFiles []string
	cleanupCreated := func() {
		for _, p := range createdBakFiles {
			_ = os.Remove(p)
		}
	}
	for _, tag := range orderedTags {
		bk := m.BackupLocalFiles(tag)
		if err := bk.Err(); err != nil {
			cleanupCreated()
			return nil, err
		}
		jb := desktopJournalTagBackup{Tag: tag}
		if bk.HasSrs {
			name := fmt.Sprintf("%s.srs.%s.bak", tag, txID)
			path := filepath.Join(m.dataDir, name)
			if err := userfile.Replace(path, bk.SrsData); err != nil {
				cleanupCreated()
				return nil, fmt.Errorf("write backup %s: %w", name, err)
			}
			createdBakFiles = append(createdBakFiles, path)
			jb.SrsBackupName = name
		}
		if bk.HasJson {
			name := fmt.Sprintf("%s.json.%s.bak", tag, txID)
			path := filepath.Join(m.dataDir, name)
			if err := userfile.Replace(path, bk.JsonData); err != nil {
				cleanupCreated()
				return nil, fmt.Errorf("write backup %s: %w", name, err)
			}
			createdBakFiles = append(createdBakFiles, path)
			jb.JsonBackupName = name
		}
		journalBackups = append(journalBackups, jb)
	}

	journal := desktopPublishJournal{
		TxID:    txID,
		Backups: journalBackups,
	}
	journalRaw, err := json.Marshal(journal)
	if err != nil {
		cleanupCreated()
		return nil, err
	}
	journalPath := filepath.Join(m.dataDir, desktopPublishJournalFile)
	if err := userfile.Replace(journalPath, journalRaw); err != nil {
		cleanupCreated()
		return nil, fmt.Errorf("write publish journal: %w", err)
	}

	handle := &BatchPublishHandle{
		dir:         m.dataDir,
		journalPath: journalPath,
		journal:     journal,
	}
	for _, tag := range removeTags {
		if err := m.DeleteLocalFile(tag); err != nil {
			_ = m.RollbackBatchPublish(handle)
			return nil, err
		}
	}
	for _, file := range fetched {
		if err := m.RestoreLocalFiles(file); err != nil {
			_ = m.RollbackBatchPublish(handle)
			return nil, err
		}
	}
	for _, tag := range staleFailedTags {
		if err := m.DeleteLocalFile(tag); err != nil {
			_ = m.RollbackBatchPublish(handle)
			return nil, err
		}
	}
	return handle, nil
}

func (m *RuleSetManager) CommitBatchPublish(handle *BatchPublishHandle) error {
	if handle == nil {
		return nil
	}
	if err := os.Remove(handle.journalPath); err != nil && !os.IsNotExist(err) {
		return err
	}
	for _, jb := range handle.journal.Backups {
		if jb.SrsBackupName != "" {
			_ = os.Remove(filepath.Join(handle.dir, jb.SrsBackupName))
		}
		if jb.JsonBackupName != "" {
			_ = os.Remove(filepath.Join(handle.dir, jb.JsonBackupName))
		}
	}
	return nil
}

func (m *RuleSetManager) RollbackBatchPublish(handle *BatchPublishHandle) error {
	if handle == nil {
		return nil
	}
	return m.rollbackJournalLocked(handle.journal, handle.journalPath)
}

func (m *RuleSetManager) rollbackJournalLocked(journal desktopPublishJournal, journalPath string) error {
	var errs []string
	for _, jb := range journal.Backups {
		safeTag, err := ValidateRuleSetTag(jb.Tag)
		if err != nil {
			errs = append(errs, err.Error())
			continue
		}
		restoreExt := func(ext, bakName string) {
			dest := filepath.Join(m.dataDir, safeTag+ext)
			if bakName == "" {
				if err := os.Remove(dest); err != nil && !os.IsNotExist(err) {
					errs = append(errs, fmt.Sprintf("remove %s: %v", filepath.Base(dest), err))
				}
				return
			}
			bakPath := filepath.Join(m.dataDir, bakName)
			data, err := os.ReadFile(bakPath)
			if err != nil {
				errs = append(errs, fmt.Sprintf("read backup %s: %v", bakName, err))
				return
			}
			if err := userfile.Replace(dest, data); err != nil {
				errs = append(errs, fmt.Sprintf("restore %s: %v", filepath.Base(dest), err))
				return
			}
			// Backups remain replayable until *all* files have been restored.
		}
		restoreExt(".srs", jb.SrsBackupName)
		restoreExt(".json", jb.JsonBackupName)
	}
	if len(errs) > 0 {
		return fmt.Errorf("rollback rule-set journal %s failed: %s", journal.TxID, strings.Join(errs, "; "))
	}
	return m.CommitBatchPublish(&BatchPublishHandle{dir: m.dataDir, journalPath: journalPath, journal: journal})
}

// RecoverPendingJournal runs at daemon startup BEFORE core start or RPC serving (P1-11 / T28).
// If `.publish-journal.json` exists from a prior process kill:
// - If `lastCommittedTxID == journal.TxID`, Store committed before kill -> clean up journal & .bak.
// - Otherwise, Store did NOT commit -> restore all pre-sync rule-set files from .bak!
func (m *RuleSetManager) RecoverPendingJournal(lastCommittedTxID string) (bool, error) {
	journalPath := filepath.Join(m.dataDir, desktopPublishJournalFile)
	raw, err := os.ReadFile(journalPath)
	if err != nil {
		if os.IsNotExist(err) {
			return false, nil
		}
		return false, err
	}
	var journal desktopPublishJournal
	if err := json.Unmarshal(raw, &journal); err != nil || !validJournalTx(journal.TxID) || len(journal.Backups) == 0 {
		return true, fmt.Errorf("unreadable rule-set journal")
	}
	for _, b := range journal.Backups {
		tag, err := ValidateRuleSetTag(b.Tag)
		if err != nil || tag != b.Tag || IsBundledRuleSetTag(tag) ||
			(b.SrsBackupName != "" && b.SrsBackupName != tag+".srs."+journal.TxID+".bak") ||
			(b.JsonBackupName != "" && b.JsonBackupName != tag+".json."+journal.TxID+".bak") {
			return true, fmt.Errorf("invalid rule-set journal entry")
		}
	}
	if lastCommittedTxID == journal.TxID {
		return true, m.CommitBatchPublish(&BatchPublishHandle{
			dir:         m.dataDir,
			journalPath: journalPath,
			journal:     journal,
		})
	}
	return true, m.rollbackJournalLocked(journal, journalPath)
}

func (m *RuleSetManager) DeleteLocalFile(tag string) error {
	safeTag, err := ValidateRuleSetTag(tag)
	if err != nil {
		return err
	}
	if IsBundledRuleSetTag(safeTag) {
		return fmt.Errorf("cannot delete bundled rule-set %q", safeTag)
	}
	var errs []string
	for _, ext := range []string{".srs", ".json"} {
		path := filepath.Join(m.dataDir, safeTag+ext)
		if err := os.Remove(path); err != nil && !os.IsNotExist(err) {
			errs = append(errs, fmt.Sprintf("remove %s: %v", filepath.Base(path), err))
		}
	}
	if len(errs) > 0 {
		return fmt.Errorf("delete rule-set %q failed: %s", safeTag, strings.Join(errs, "; "))
	}
	return nil
}

func (m *RuleSetManager) UpdateAll(
	ctx context.Context,
	source string,
	proxyPort int,
	customEntries ...model.RuleSetEntry,
) (int, []model.RuleSetEntry, error) {
	if err := os.MkdirAll(m.dataDir, 0o755); err != nil {
		return 0, nil, err
	}
	updated := 0
	for _, tag := range BundledRuleSetTags {
		_, err := m.DownloadEntry(ctx, model.RuleSetEntry{
			Tag:        tag,
			SourceType: "BUNDLED",
			Format:     "binary",
		}, source, proxyPort)
		if err == nil {
			updated++
		}
	}
	updatedCustom := make([]model.RuleSetEntry, 0, len(customEntries))
	for _, entry := range customEntries {
		if IsBundledRuleSetTag(entry.Tag) {
			continue
		}
		res, err := m.DownloadEntry(ctx, entry, source, proxyPort)
		if err == nil {
			updated++
			updatedCustom = append(updatedCustom, res)
		} else {
			failed := entry
			failed.LastError = err.Error()
			updatedCustom = append(updatedCustom, failed)
		}
	}
	if updated == 0 {
		return 0, updatedCustom, fmt.Errorf("failed to download any rule-set")
	}
	return updated, updatedCustom, nil
}

func isLocalOrPrivateURL(raw string) bool {
	u, err := url.Parse(strings.TrimSpace(raw))
	if err != nil {
		return false
	}
	host := strings.ToLower(strings.TrimSuffix(u.Hostname(), "."))
	if host == "localhost" || strings.HasSuffix(host, ".localhost") {
		return true
	}
	if addr, err := netip.ParseAddr(host); err == nil {
		addr = addr.Unmap()
		return addr.IsLoopback() || addr.IsPrivate() || addr.IsLinkLocalUnicast() || addr.IsLinkLocalMulticast()
	}
	return false
}

func (m *RuleSetManager) newHTTPClient(proxyPort int) *http.Client {
	tr := &http.Transport{}
	if proxyPort > 0 {
		if pu, err := url.Parse(fmt.Sprintf("http://127.0.0.1:%d", proxyPort)); err == nil {
			tr.Proxy = http.ProxyURL(pu)
		}
	}
	return &http.Client{Transport: tr, Timeout: 25 * time.Second}
}

func fetchValidatedRuleSet(ctx context.Context, client *http.Client, urls []string, format string) ([]byte, error) {
	var lastErr error
	for _, u := range urls {
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, u, nil)
		if err != nil {
			lastErr = err
			continue
		}
		req.Header.Set("User-Agent", "HacBox/0.2.8 sing-box/1.14")
		resp, err := client.Do(req)
		if err != nil {
			lastErr = err
			continue
		}
		body, readErr := io.ReadAll(io.LimitReader(resp.Body, maxRuleSetBytes+1))
		_ = resp.Body.Close()
		if readErr != nil {
			lastErr = readErr
			continue
		}
		if resp.StatusCode != http.StatusOK {
			lastErr = fmt.Errorf("HTTP %d", resp.StatusCode)
			continue
		}
		if len(body) > maxRuleSetBytes {
			lastErr = fmt.Errorf("rule-set exceeds 32 MB limit")
			continue
		}
		if err := ValidateRuleSetPayload(format, body); err != nil {
			lastErr = err
			continue
		}
		return body, nil
	}
	if lastErr == nil {
		lastErr = fmt.Errorf("failed to download rule-set")
	}
	return nil, lastErr
}

// ValidateRuleSetPayload decodes and compiles the payload with the exact locked sing-box
// rule-set decoder (common/srs.Read for binary .srs, option.PlainRuleSetCompat for JSON)
// plus headless rule compilation so corrupted or unsupported versions can never poison cache.
func ValidateRuleSetPayload(format string, data []byte) error {
	if len(data) == 0 || len(data) > maxRuleSetBytes {
		return fmt.Errorf("invalid rule-set size (%d bytes)", len(data))
	}
	var (
		compat option.PlainRuleSetCompat
		err    error
	)
	if NormalizeRuleSetFormat(format, "") == "source" {
		compat, err = sjson.UnmarshalExtended[option.PlainRuleSetCompat](data)
		if err != nil {
			return fmt.Errorf("invalid sing-box JSON rule-set: %w", err)
		}
	} else {
		compat, err = srs.Read(bytes.NewReader(data), false)
		if err != nil {
			return fmt.Errorf("invalid sing-box binary (.srs) rule-set: %w", err)
		}
	}
	plain, err := compat.Upgrade()
	if err != nil {
		return fmt.Errorf("unsupported sing-box rule-set version: %w", err)
	}
	ctx := context.Background()
	for i, r := range plain.Rules {
		if _, err := sbrule.NewHeadlessRule(ctx, r); err != nil {
			return fmt.Errorf("invalid rule-set rule[%d]: %w", i, err)
		}
	}
	return nil
}

func isValidSrsFile(path string) bool {
	info, err := os.Stat(path)
	if err != nil || info.IsDir() || info.Size() < 8 || info.Size() > maxRuleSetBytes {
		return false
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		return false
	}
	return ValidateRuleSetPayload("binary", raw) == nil
}

func isValidJsonRuleSetFile(path string) bool {
	info, err := os.Stat(path)
	if err != nil || info.IsDir() || info.Size() < 2 || info.Size() > maxRuleSetBytes {
		return false
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		return false
	}
	return ValidateRuleSetPayload("source", raw) == nil
}
