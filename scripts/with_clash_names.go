// Run the desktop or Android build with HacBox's Clash API display names.
// sing-box has no display-name registry. Adapt only the HTTP handlers
// in a private build tree, leaving go.mod and the Go module cache untouched.
package main

import (
	"bytes"
	"encoding/binary"
	"fmt"
	"go/format"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"runtime"
	"sort"
	"strconv"
	"strings"
	"unicode/utf16"
)

const singBox = "github.com/sagernet/sing-box"

// Preserve the public types of transports (XHTTP, VLESS Encryption, Realm)
// and the upstream fallback for protocols that we do not register.
const displayNames = `	case "mieru":
		clashType = "Mieru"
	case "trusttunnel":
		clashType = "TrustTunnel"
	case "juicity":
		clashType = "Juicity"
	case "masque":
		clashType = "MASQUE"
	case "amneziawg":
		clashType = "AmneziaWG"
	case "fallback":
		clashType = "Fallback"
`

type edit struct {
	before, after string
	count         int
}

// Keep aliases at the HTTP boundary. The core, selector cache and history
// continue to use stable tags, including when clients send an old raw tag.
func patchClashFile(dir, file string, edits ...edit) error {
	path := filepath.Join(dir, "experimental", "clashapi", file)
	source, err := os.ReadFile(path)
	if err != nil {
		return err
	}
	text := strings.ReplaceAll(string(source), "\r\n", "\n")
	for _, e := range edits {
		if strings.Contains(e.after, "controller.") {
			edits = append(edits, edit{"import (", "import (\n\t\"github.com/hacrubin/hacbox/core-shared/controller\"", 1})
			break
		}
	}
	for _, e := range edits {
		if strings.Count(text, e.before) != e.count {
			return fmt.Errorf("sing-box %s changed: review Clash API adapter at %q", file, e.before)
		}
		text = strings.ReplaceAll(text, e.before, e.after)
	}
	formatted, err := format.Source([]byte(text))
	if err != nil {
		return fmt.Errorf("format %s: %w", file, err)
	}
	return os.WriteFile(path, formatted, 0644)
}

func extendProxyInfo(dir string) error {
	const anchor = "\tdefault:\n\t\tclashType = C.ProxyDisplayName(detour.Type())"
	if err := patchClashFile(dir, "proxies.go",
		edit{anchor, displayNames + anchor, 1},
		edit{`info.Put("name", detour.Tag())`, `info.Put("name", controller.DisplayName(server.ctx, detour.Tag()))`, 1},
		edit{`info.Put("now", now)`, `info.Put("now", controller.DisplayName(server.ctx, now))`, 1},
		edit{`info.Put("all", group.All())`, `info.Put("all", controller.DisplayNames(server.ctx, group.All()))`, 1},
		edit{`proxyMap.Put(tag, proxyInfo`, `proxyMap.Put(controller.DisplayName(server.ctx, tag), proxyInfo`, 1},
		edit{`"all":     allProxies`, `"all": controller.DisplayNames(server.ctx, allProxies)`, 1},
		edit{`"now":     defaultTag`, `"now": controller.DisplayName(server.ctx, defaultTag)`, 1},
		edit{`"udp":     true`, `"udp": common.Contains(server.outbound.Default().Network(), N.NetworkUDP)`, 1},
		edit{`server.outbound.Outbound(name)`, `server.outbound.Outbound(controller.OutboundTag(server.ctx, name))`, 1},
		edit{`r.Put("/", updateProxy)`, `r.Put("/", server.updateProxy)`, 1},
		edit{`func updateProxy(`, `func (server *Server) updateProxy(`, 1},
		edit{`selector.SelectOutbound(req.Name)`, `selector.SelectOutbound(controller.OutboundTag(server.ctx, req.Name))`, 1},
	); err != nil {
		return err
	}
	if err := patchClashFile(dir, "api_meta_group.go",
		edit{`render.JSON(w, r, result)`, `render.JSON(w, r, controller.DisplayDelays(server.ctx, result))`, 1},
	); err != nil {
		return err
	}
	if err := patchClashFile(dir, "server.go",
		edit{`ruleRouter(s.router)`, `ruleRouter(s)`, 1},
	); err != nil {
		return err
	}
	if err := patchClashFile(dir, "rules.go",
		edit{`"github.com/sagernet/sing-box/adapter"`, "", 1},
		edit{`router adapter.Router`, `server *Server`, 2},
		edit{`getRules(router)`, `getRules(server)`, 1},
		edit{`router.Rules()`, `server.router.Rules()`, 1},
		edit{`rule.Action().String()`, `controller.DisplayRuleAction(server.ctx, rule.Action().String())`, 1},
	); err != nil {
		return err
	}
	return patchClashFile(dir, "connections.go",
		edit{`func connectionsSnapshot(trafficManager`, `func connectionsSnapshot(ctx context.Context, trafficManager`, 1},
		edit{`connectionsSnapshot(trafficManager)`, `connectionsSnapshot(ctx, trafficManager)`, 2},
		edit{`return connectionObject(*metadata)`, `item := connectionObject(*metadata)
			item.Chain = controller.DisplayNames(ctx, item.Chain)
			return item`, 1},
	)
}

func build() error {
	wd, err := os.Getwd()
	if err != nil {
		return err
	}
	module := filepath.Base(wd)
	if len(os.Args) < 3 || (module != "core-daemon" && module != "libcore") {
		return fmt.Errorf("run with_clash_names.go from core-daemon or libcore with a build command")
	}
	lookup := exec.Command("go", "list", "-mod=readonly", "-f", "{{.Module.Dir}}", singBox+"/constant")
	lookup.Stderr = os.Stderr
	output, err := lookup.Output()
	if err != nil {
		return err
	}
	upstream := strings.TrimSpace(string(output))
	if !filepath.IsAbs(upstream) {
		return fmt.Errorf("cannot locate the pinned sing-box module")
	}

	tmp, err := os.MkdirTemp("", "hacbox-clash-*")
	if err != nil {
		return err
	}
	defer os.RemoveAll(tmp)
	// gomobile derives its own go.mod from the binding module. A local
	// replacement in the temporary copy works for both gomobile and go build.
	for name, src := range map[string]string{
		module:        wd,
		"core-shared": filepath.Join(wd, "..", "core-shared"),
		"sing-box":    upstream,
	} {
		if err := os.CopyFS(filepath.Join(tmp, name), os.DirFS(src)); err != nil {
			return err
		}
	}
	if err := extendProxyInfo(filepath.Join(tmp, "sing-box")); err != nil {
		return err
	}
	run := func(cmd *exec.Cmd) error {
		cmd.Dir = filepath.Join(tmp, module)
		cmd.Stdout, cmd.Stderr = os.Stdout, os.Stderr
		cmd.Env = append(cmd.Environ(), "GOWORK=off")
		if module == "core-daemon" {
			for _, name := range []string{"OS", "ARCH"} {
				if target := os.Getenv("HACBOX_TARGET_" + name); target != "" {
					cmd.Env = append(cmd.Env, "GO"+name+"="+target)
				}
			}
		}
		return cmd.Run()
	}
	if err := run(exec.Command("go", "mod", "edit", "-replace="+singBox+"=../sing-box")); err != nil {
		return err
	}
	if module == "core-daemon" {
		targetOS := strings.TrimSpace(os.Getenv("HACBOX_TARGET_OS"))
		if targetOS == "" {
			targetOS = strings.TrimSpace(os.Getenv("GOOS"))
		}
		if targetOS == "" {
			targetOS = runtime.GOOS
		}
		targetArch := strings.TrimSpace(os.Getenv("HACBOX_TARGET_ARCH"))
		if targetArch == "" {
			targetArch = strings.TrimSpace(os.Getenv("GOARCH"))
		}
		if targetArch == "" {
			targetArch = runtime.GOARCH
		}
		if strings.EqualFold(targetOS, "windows") {
			repoRoot := filepath.Dir(wd)
			if err := embedWindowsCoreResource(
				repoRoot,
				filepath.Join(tmp, "core-daemon", "cmd", "hacbox-core"),
				targetArch,
			); err != nil {
				return fmt.Errorf("embed windows PE icon/version resource: %w", err)
			}
		}
	}
	return run(exec.Command(os.Args[1], os.Args[2:]...))
}

func resolveCoreAppVersion(repoRoot string) string {
	if v := strings.TrimSpace(os.Getenv("HACBOX_APP_VERSION")); v != "" {
		return strings.TrimLeft(v, "vV")
	}
	raw, err := os.ReadFile(filepath.Join(repoRoot, "desktop", "Cargo.toml"))
	if err == nil {
		re := regexp.MustCompile(`(?ms)\[workspace\.package\].*?^version\s*=\s*"([^"]+)"`)
		if m := re.FindSubmatch(raw); len(m) == 2 {
			return strings.TrimSpace(string(m[1]))
		}
	}
	return "0.3.0"
}

func parseQuadVersion(raw string) [4]uint16 {
	clean := strings.TrimLeft(strings.TrimSpace(raw), "vV")
	if idx := strings.IndexAny(clean, "-+"); idx >= 0 {
		clean = clean[:idx]
	}
	parts := strings.Split(clean, ".")
	var out [4]uint16
	for i := 0; i < 4 && i < len(parts); i++ {
		if n, err := strconv.Atoi(strings.TrimSpace(parts[i])); err == nil && n >= 0 && n <= 65535 {
			out[i] = uint16(n)
		}
	}
	return out
}

type icoImage struct {
	width      byte
	height     byte
	colorCount byte
	planes     uint16
	bitCount   uint16
	data       []byte
}

func parseICOFile(raw []byte) ([]icoImage, error) {
	if len(raw) < 6 {
		return nil, fmt.Errorf("ico too short")
	}
	if binary.LittleEndian.Uint16(raw[0:2]) != 0 || binary.LittleEndian.Uint16(raw[2:4]) != 1 {
		return nil, fmt.Errorf("invalid ICO header")
	}
	count := int(binary.LittleEndian.Uint16(raw[4:6]))
	if count == 0 || len(raw) < 6+count*16 {
		return nil, fmt.Errorf("invalid ICO directory count %d", count)
	}
	images := make([]icoImage, 0, count)
	for i := 0; i < count; i++ {
		off := 6 + i*16
		size := binary.LittleEndian.Uint32(raw[off+8 : off+12])
		dataOff := binary.LittleEndian.Uint32(raw[off+12 : off+16])
		if size == 0 || uint64(dataOff)+uint64(size) > uint64(len(raw)) {
			return nil, fmt.Errorf("ico entry %d out of bounds", i)
		}
		images = append(images, icoImage{
			width:      raw[off],
			height:     raw[off+1],
			colorCount: raw[off+2],
			planes:     binary.LittleEndian.Uint16(raw[off+4 : off+6]),
			bitCount:   binary.LittleEndian.Uint16(raw[off+6 : off+8]),
			data:       raw[dataOff : dataOff+size],
		})
	}
	return images, nil
}

func buildGroupIconData(images []icoImage) []byte {
	var buf bytes.Buffer
	_ = binary.Write(&buf, binary.LittleEndian, uint16(0)) // reserved
	_ = binary.Write(&buf, binary.LittleEndian, uint16(1)) // type = ICON
	_ = binary.Write(&buf, binary.LittleEndian, uint16(len(images)))
	for i, img := range images {
		planes := img.planes
		if planes == 0 {
			planes = 1
		}
		bitCount := img.bitCount
		if bitCount == 0 {
			bitCount = 32
		}
		buf.WriteByte(img.width)
		buf.WriteByte(img.height)
		buf.WriteByte(img.colorCount)
		buf.WriteByte(0) // reserved
		_ = binary.Write(&buf, binary.LittleEndian, planes)
		_ = binary.Write(&buf, binary.LittleEndian, bitCount)
		_ = binary.Write(&buf, binary.LittleEndian, uint32(len(img.data)))
		_ = binary.Write(&buf, binary.LittleEndian, uint16(i+1)) // RT_ICON ID
	}
	return buf.Bytes()
}

func pad4(buf *bytes.Buffer) {
	for buf.Len()%4 != 0 {
		buf.WriteByte(0)
	}
}

func writeUTF16Z(buf *bytes.Buffer, s string) {
	for _, u := range utf16.Encode([]rune(s)) {
		_ = binary.Write(buf, binary.LittleEndian, u)
	}
	_ = binary.Write(buf, binary.LittleEndian, uint16(0))
}

func buildVersionBlock(key string, valType uint16, value []byte, valueLenUnits uint16, children ...[]byte) []byte {
	var buf bytes.Buffer
	_ = binary.Write(&buf, binary.LittleEndian, uint16(0)) // wLength placeholder
	_ = binary.Write(&buf, binary.LittleEndian, valueLenUnits)
	_ = binary.Write(&buf, binary.LittleEndian, valType)
	writeUTF16Z(&buf, key)
	pad4(&buf)
	if len(value) > 0 {
		buf.Write(value)
		pad4(&buf)
	}
	for i, child := range children {
		buf.Write(child)
		if i+1 < len(children) {
			pad4(&buf)
		}
	}
	out := buf.Bytes()
	binary.LittleEndian.PutUint16(out[0:2], uint16(len(out)))
	return out
}

func buildVersionString(k, v string) []byte {
	var val bytes.Buffer
	writeUTF16Z(&val, v)
	// For text String entries, wValueLength is in UTF-16 code units (including NUL).
	return buildVersionBlock(k, 1, val.Bytes(), uint16(val.Len()/2))
}

func buildVersionInfoData(versionStr string) []byte {
	q := parseQuadVersion(versionStr)
	fileVerMS := uint32(q[0])<<16 | uint32(q[1])
	fileVerLS := uint32(q[2])<<16 | uint32(q[3])

	var fixed bytes.Buffer
	fixedFields := []uint32{
		0xFEEF04BD, // dwSignature
		0x00010000, // dwStrucVersion
		fileVerMS,  // dwFileVersionMS
		fileVerLS,  // dwFileVersionLS
		fileVerMS,  // dwProductVersionMS
		fileVerLS,  // dwProductVersionLS
		0x0000003F, // dwFileFlagsMask
		0x00000000, // dwFileFlags
		0x00040004, // dwFileOS (VOS_NT_WINDOWS32)
		0x00000001, // dwFileType (VFT_APP)
		0x00000000, // dwFileSubtype
		0x00000000, // dwFileDateMS
		0x00000000, // dwFileDateLS
	}
	for _, f := range fixedFields {
		_ = binary.Write(&fixed, binary.LittleEndian, f)
	}

	stringEntries := [][]byte{
		buildVersionString("CompanyName", "HacBox"),
		buildVersionString("FileDescription", "HacBox Core Network Service"),
		buildVersionString("FileVersion", versionStr),
		buildVersionString("InternalName", "hacbox-core"),
		buildVersionString("OriginalFilename", "hacbox-core.exe"),
		buildVersionString("ProductName", "HacBox"),
		buildVersionString("ProductVersion", versionStr),
	}
	stringTable := buildVersionBlock("040904b0", 1, nil, 0, stringEntries...)
	stringFileInfo := buildVersionBlock("StringFileInfo", 1, nil, 0, stringTable)

	var trans bytes.Buffer
	_ = binary.Write(&trans, binary.LittleEndian, uint16(0x0409))
	_ = binary.Write(&trans, binary.LittleEndian, uint16(0x04B0))
	varEntry := buildVersionBlock("Translation", 0, trans.Bytes(), uint16(trans.Len()))
	varFileInfo := buildVersionBlock("VarFileInfo", 1, nil, 0, varEntry)

	return buildVersionBlock(
		"VS_VERSION_INFO",
		0,
		fixed.Bytes(),
		uint16(fixed.Len()),
		stringFileInfo,
		varFileInfo,
	)
}

type winResourceItem struct {
	resType uint32
	resID   uint32
	langID  uint32
	data    []byte
}

func buildWinRsrcCOFF(arch string, items []winResourceItem) ([]byte, error) {
	var machine uint16
	var relocType uint16
	switch strings.ToLower(strings.TrimSpace(arch)) {
	case "amd64":
		machine = 0x8664   // IMAGE_FILE_MACHINE_AMD64
		relocType = 0x0003 // IMAGE_REL_AMD64_ADDR32NB
	case "arm64":
		machine = 0xAA64   // IMAGE_FILE_MACHINE_ARM64
		relocType = 0x0002 // IMAGE_REL_ARM64_ADDR32NB
	case "386":
		machine = 0x014C   // IMAGE_FILE_MACHINE_I386
		relocType = 0x0007 // IMAGE_REL_I386_DIR32NB
	default:
		return nil, fmt.Errorf("unsupported Windows GOARCH %q", arch)
	}

	// Group items: type -> id -> lang (sorted ascending per PE spec).
	type langLeaf struct {
		lang uint32
		data []byte
	}
	type idNode struct {
		id     uint32
		leaves []langLeaf
	}
	type typeNode struct {
		resType uint32
		ids     []idNode
	}

	byType := map[uint32]map[uint32][]langLeaf{}
	for _, it := range items {
		if byType[it.resType] == nil {
			byType[it.resType] = map[uint32][]langLeaf{}
		}
		byType[it.resType][it.resID] = append(byType[it.resType][it.resID], langLeaf{lang: it.langID, data: it.data})
	}
	var types []typeNode
	for t, idMap := range byType {
		var idNodes []idNode
		for id, leaves := range idMap {
			sort.Slice(leaves, func(i, j int) bool { return leaves[i].lang < leaves[j].lang })
			idNodes = append(idNodes, idNode{id: id, leaves: leaves})
		}
		sort.Slice(idNodes, func(i, j int) bool { return idNodes[i].id < idNodes[j].id })
		types = append(types, typeNode{resType: t, ids: idNodes})
	}
	sort.Slice(types, func(i, j int) bool { return types[i].resType < types[j].resType })

	const dirHeaderSize = 16
	const dirEntrySize = 8
	const dataEntrySize = 16

	// Compute section offsets deterministically:
	// [Root Dir] [Type Dirs] [ID Dirs] [Data Entries] [Raw Resource Payloads]
	cursor := uint32(dirHeaderSize + len(types)*dirEntrySize)
	typeDirOffsets := make([]uint32, len(types))
	for ti, tn := range types {
		typeDirOffsets[ti] = cursor
		cursor += uint32(dirHeaderSize + len(tn.ids)*dirEntrySize)
	}
	idDirOffsets := make([][]uint32, len(types))
	totalLeaves := 0
	for ti, tn := range types {
		idDirOffsets[ti] = make([]uint32, len(tn.ids))
		for ii, in := range tn.ids {
			idDirOffsets[ti][ii] = cursor
			cursor += uint32(dirHeaderSize + len(in.leaves)*dirEntrySize)
			totalLeaves += len(in.leaves)
		}
	}
	dataEntriesStart := cursor
	cursor += uint32(totalLeaves * dataEntrySize)
	if rem := cursor % 4; rem != 0 {
		cursor += 4 - rem
	}

	leafDataEntryOffsets := make([]uint32, 0, totalLeaves)
	leafPayloadOffsets := make([]uint32, 0, totalLeaves)
	leafPayloads := make([][]byte, 0, totalLeaves)
	deCursor := dataEntriesStart
	for _, tn := range types {
		for _, in := range tn.ids {
			for _, lf := range in.leaves {
				leafDataEntryOffsets = append(leafDataEntryOffsets, deCursor)
				deCursor += dataEntrySize
				leafPayloadOffsets = append(leafPayloadOffsets, cursor)
				leafPayloads = append(leafPayloads, lf.data)
				cursor += uint32(len(lf.data))
				if rem := cursor % 4; rem != 0 {
					cursor += 4 - rem
				}
			}
		}
	}

	var rsrc bytes.Buffer
	writeDirHeader := func(numIDs int) {
		_ = binary.Write(&rsrc, binary.LittleEndian, uint32(0)) // Characteristics
		_ = binary.Write(&rsrc, binary.LittleEndian, uint32(0)) // TimeDateStamp
		_ = binary.Write(&rsrc, binary.LittleEndian, uint16(0)) // MajorVersion
		_ = binary.Write(&rsrc, binary.LittleEndian, uint16(0)) // MinorVersion
		_ = binary.Write(&rsrc, binary.LittleEndian, uint16(0)) // NumberOfNamedEntries
		_ = binary.Write(&rsrc, binary.LittleEndian, uint16(numIDs))
	}

	// Level 1: Root directory (types)
	writeDirHeader(len(types))
	for ti, tn := range types {
		_ = binary.Write(&rsrc, binary.LittleEndian, tn.resType)
		_ = binary.Write(&rsrc, binary.LittleEndian, uint32(0x80000000)|typeDirOffsets[ti])
	}
	// Level 2: Type directories (IDs)
	for ti, tn := range types {
		writeDirHeader(len(tn.ids))
		for ii, in := range tn.ids {
			_ = binary.Write(&rsrc, binary.LittleEndian, in.id)
			_ = binary.Write(&rsrc, binary.LittleEndian, uint32(0x80000000)|idDirOffsets[ti][ii])
		}
	}
	// Level 3: ID directories (Languages)
	leafIdx := 0
	for _, tn := range types {
		for _, in := range tn.ids {
			writeDirHeader(len(in.leaves))
			for _, lf := range in.leaves {
				_ = binary.Write(&rsrc, binary.LittleEndian, lf.lang)
				_ = binary.Write(&rsrc, binary.LittleEndian, leafDataEntryOffsets[leafIdx])
				leafIdx++
			}
		}
	}
	// Data entries + relocations (each OffsetToData is an RVA relocated against .rsrc)
	relocOffsets := make([]uint32, 0, totalLeaves)
	for i, payload := range leafPayloads {
		relocOffsets = append(relocOffsets, uint32(rsrc.Len()))
		_ = binary.Write(&rsrc, binary.LittleEndian, leafPayloadOffsets[i])
		_ = binary.Write(&rsrc, binary.LittleEndian, uint32(len(payload)))
		_ = binary.Write(&rsrc, binary.LittleEndian, uint32(0)) // CodePage
		_ = binary.Write(&rsrc, binary.LittleEndian, uint32(0)) // Reserved
	}
	pad4(&rsrc)
	// Raw resource payloads
	for _, payload := range leafPayloads {
		rsrc.Write(payload)
		pad4(&rsrc)
	}

	rsrcBytes := rsrc.Bytes()
	const coffHeaderSize = 20
	const secHeaderSize = 40
	rawOffset := uint32(coffHeaderSize + secHeaderSize)
	relocOffset := rawOffset + uint32(len(rsrcBytes))
	symOffset := relocOffset + uint32(len(relocOffsets)*10)

	var out bytes.Buffer
	// COFF File Header (20 bytes)
	_ = binary.Write(&out, binary.LittleEndian, machine)
	_ = binary.Write(&out, binary.LittleEndian, uint16(1)) // NumberOfSections
	_ = binary.Write(&out, binary.LittleEndian, uint32(0)) // TimeDateStamp
	_ = binary.Write(&out, binary.LittleEndian, symOffset) // PointerToSymbolTable
	_ = binary.Write(&out, binary.LittleEndian, uint32(1)) // NumberOfSymbols
	_ = binary.Write(&out, binary.LittleEndian, uint16(0)) // SizeOfOptionalHeader
	_ = binary.Write(&out, binary.LittleEndian, uint16(0)) // Characteristics

	// Section Header ".rsrc" (40 bytes)
	out.Write([]byte{'.', 'r', 's', 'r', 'c', 0, 0, 0})
	_ = binary.Write(&out, binary.LittleEndian, uint32(0))                 // VirtualSize
	_ = binary.Write(&out, binary.LittleEndian, uint32(0))                 // VirtualAddress
	_ = binary.Write(&out, binary.LittleEndian, uint32(len(rsrcBytes)))    // SizeOfRawData
	_ = binary.Write(&out, binary.LittleEndian, rawOffset)                 // PointerToRawData
	_ = binary.Write(&out, binary.LittleEndian, relocOffset)               // PointerToRelocations
	_ = binary.Write(&out, binary.LittleEndian, uint32(0))                 // PointerToLinenumbers
	_ = binary.Write(&out, binary.LittleEndian, uint16(len(relocOffsets))) // NumberOfRelocations
	_ = binary.Write(&out, binary.LittleEndian, uint16(0))                 // NumberOfLinenumbers
	_ = binary.Write(&out, binary.LittleEndian, uint32(0x40000040))        // CNT_INITIALIZED_DATA | MEM_READ

	// Section Raw Data
	out.Write(rsrcBytes)

	// Relocations (10 bytes each)
	for _, rva := range relocOffsets {
		_ = binary.Write(&out, binary.LittleEndian, rva)       // VirtualAddress
		_ = binary.Write(&out, binary.LittleEndian, uint32(0)) // SymbolTableIndex (.rsrc)
		_ = binary.Write(&out, binary.LittleEndian, relocType) // Type
	}

	// Symbol Table: 1 section symbol ".rsrc" (18 bytes)
	out.Write([]byte{'.', 'r', 's', 'r', 'c', 0, 0, 0})
	_ = binary.Write(&out, binary.LittleEndian, uint32(0)) // Value
	_ = binary.Write(&out, binary.LittleEndian, int16(1))  // SectionNumber (1-based)
	_ = binary.Write(&out, binary.LittleEndian, uint16(0)) // Type
	out.WriteByte(3)                                       // StorageClass = IMAGE_SYM_CLASS_STATIC
	out.WriteByte(0)                                       // NumberOfAuxSymbols

	// String Table (4-byte size = 4, empty)
	_ = binary.Write(&out, binary.LittleEndian, uint32(4))
	return out.Bytes(), nil
}

func embedWindowsCoreResource(repoRoot, cmdDir, targetArch string) error {
	var items []winResourceItem
	icoPath := filepath.Join(repoRoot, "desktop", "build", "icon.ico")
	if raw, err := os.ReadFile(icoPath); err == nil {
		images, parseErr := parseICOFile(raw)
		if parseErr != nil {
			return fmt.Errorf("parse %s: %w", icoPath, parseErr)
		}
		for i, img := range images {
			items = append(items, winResourceItem{
				resType: 3, // RT_ICON
				resID:   uint32(i + 1),
				langID:  0x0409,
				data:    img.data,
			})
		}
		items = append(items, winResourceItem{
			resType: 14, // RT_GROUP_ICON
			resID:   1,
			langID:  0x0409,
			data:    buildGroupIconData(images),
		})
	}
	ver := resolveCoreAppVersion(repoRoot)
	items = append(items, winResourceItem{
		resType: 16, // RT_VERSION
		resID:   1,
		langID:  0x0409,
		data:    buildVersionInfoData(ver),
	})
	syso, err := buildWinRsrcCOFF(targetArch, items)
	if err != nil {
		return err
	}
	sysoName := fmt.Sprintf("rsrc_windows_%s.syso", strings.ToLower(strings.TrimSpace(targetArch)))
	return os.WriteFile(filepath.Join(cmdDir, sysoName), syso, 0o644)
}

func main() {
	if err := build(); err != nil {
		fmt.Fprintln(os.Stderr, "HacBox Clash API build:", err)
		os.Exit(1)
	}
}
