package topology

import (
	"fmt"
	"regexp"
	"strings"
)

// FilterRegex compiles node/policy-group name filter expressions.
// Standard RE2 expressions run directly through Go's regexp engine; common Clash/Mihomo
// PCRE lookahead expressions such as (?i)^(?!.*(香港|台湾)).*$, ^(?=.*HK)(?=.*IPLC).*$,
// (?:(?!香港|日本).)*, and (香港|HK)(?!.*高倍) are decomposed into linear-time RE2 sub-expressions.
type FilterRegex struct {
	fast     *regexp.Regexp
	branches []filterBranch
}

type filterAssert struct {
	neg bool
	re  *regexp.Regexp
}

type filterBranch struct {
	startAsserts []filterAssert
	rem          *regexp.Regexp

	hasTrailing  bool
	prefixRe     *regexp.Regexp
	trailAsserts []filterAssert
	suffixRe     *regexp.Regexp
}

// CompileFilterRegex compiles a node or policy-group filter regex with linear-time RE2 execution
// plus support for common Clash/Mihomo positive and negative lookaheads.
func CompileFilterRegex(pattern string) (*FilterRegex, error) {
	if re, err := regexp.Compile(pattern); err == nil {
		return &FilterRegex{fast: re}, nil
	} else if !strings.Contains(pattern, "(?=") && !strings.Contains(pattern, "(?!") {
		return nil, err
	} else {
		branches, parseErr := compileLookaheadPattern(pattern)
		if parseErr != nil {
			return nil, fmt.Errorf("%v (%w)", parseErr, err)
		}
		return &FilterRegex{branches: branches}, nil
	}
}

// MatchString reports whether s matches the compiled filter regex.
func (f *FilterRegex) MatchString(s string) bool {
	if f == nil {
		return false
	}
	if f.fast != nil {
		return f.fast.MatchString(s)
	}
	for i := range f.branches {
		if f.branches[i].matchString(s) {
			return true
		}
	}
	return false
}

func (b *filterBranch) matchString(s string) bool {
	for _, a := range b.startAsserts {
		if a.re.MatchString(s) == a.neg {
			return false
		}
	}
	if !b.hasTrailing {
		return b.rem == nil || b.rem.MatchString(s)
	}
	matches := b.prefixRe.FindAllStringIndex(s, -1)
	for _, m := range matches {
		rest := s[m[1]:]
		ok := true
		for _, a := range b.trailAsserts {
			if a.re.MatchString(rest) == a.neg {
				ok = false
				break
			}
		}
		if ok && (b.suffixRe == nil || b.suffixRe.MatchString(rest)) {
			return true
		}
	}
	return false
}

func compileLookaheadPattern(pattern string) ([]filterBranch, error) {
	flags, rest := extractLeadingInlineFlags(pattern)
	rawBranches, err := splitTopLevelAlternation(rest)
	if err != nil {
		return nil, err
	}
	out := make([]filterBranch, 0, len(rawBranches))
	for _, raw := range rawBranches {
		b, err := compileLookaheadBranch(flags, raw)
		if err != nil {
			return nil, err
		}
		out = append(out, b)
	}
	return out, nil
}

func extractLeadingInlineFlags(s string) (flags string, rest string) {
	rest = s
	for strings.HasPrefix(rest, "(?") {
		end := strings.IndexByte(rest, ')')
		if end <= 2 {
			break
		}
		body := rest[2:end]
		if !isInlineFlagBody(body) {
			break
		}
		flags += rest[:end+1]
		rest = rest[end+1:]
	}
	return flags, rest
}

func isInlineFlagBody(body string) bool {
	if body == "" {
		return false
	}
	hasFlag := false
	for i := 0; i < len(body); i++ {
		switch body[i] {
		case 'i', 'm', 's', 'U':
			hasFlag = true
		case '-':
		default:
			return false
		}
	}
	return hasFlag
}

func findGroupEnd(s string, openIdx int) (int, error) {
	depth := 0
	inClass := false
	classStart := -1
	for i := openIdx; i < len(s); i++ {
		c := s[i]
		if c == '\\' {
			i++
			continue
		}
		if inClass {
			if c == ']' && i > classStart {
				inClass = false
			}
			continue
		}
		switch c {
		case '[':
			inClass = true
			classStart = i + 1
			if classStart < len(s) && s[classStart] == '^' {
				classStart++
			}
		case '(':
			depth++
		case ')':
			depth--
			if depth == 0 {
				return i, nil
			}
		}
	}
	return -1, fmt.Errorf("unclosed group in regex")
}

func splitTopLevelAlternation(s string) ([]string, error) {
	var parts []string
	depth := 0
	inClass := false
	classStart := -1
	start := 0
	for i := 0; i < len(s); i++ {
		c := s[i]
		if c == '\\' {
			i++
			continue
		}
		if inClass {
			if c == ']' && i > classStart {
				inClass = false
			}
			continue
		}
		switch c {
		case '[':
			inClass = true
			classStart = i + 1
			if classStart < len(s) && s[classStart] == '^' {
				classStart++
			}
		case '(':
			depth++
		case ')':
			depth--
			if depth < 0 {
				return nil, fmt.Errorf("unexpected closing parenthesis")
			}
		case '|':
			if depth == 0 {
				parts = append(parts, s[start:i])
				start = i + 1
			}
		}
	}
	if depth != 0 || inClass {
		return nil, fmt.Errorf("unclosed group or character class")
	}
	parts = append(parts, s[start:])
	return parts, nil
}

func unwrapOuterGroup(s string) (extraFlags, inner string, ok bool) {
	if len(s) < 2 || s[0] != '(' || s[len(s)-1] != ')' {
		return "", s, false
	}
	end, err := findGroupEnd(s, 0)
	if err != nil || end != len(s)-1 {
		return "", s, false
	}
	body := s[1 : len(s)-1]
	if !strings.HasPrefix(body, "?") {
		return "", body, true
	}
	if strings.HasPrefix(body, "?:") {
		return "", body[2:], true
	}
	if colon := strings.IndexByte(body, ':'); colon > 1 && isInlineFlagBody(body[1:colon]) {
		return "(?" + body[1:colon] + ")", body[colon+1:], true
	}
	return "", s, false
}

// matchNegativeDotScan checks whether groupBody is (?!X). or (?:(?!X).) inside a quantified group.
func matchNegativeDotScan(groupBody string) (inner string, ok bool) {
	body := groupBody
	if strings.HasPrefix(body, "?:") {
		body = body[2:]
	}
	if !strings.HasPrefix(body, "(?!") || !strings.HasSuffix(body, ".") {
		return "", false
	}
	end, err := findGroupEnd(body, 0)
	if err != nil || end != len(body)-2 {
		return "", false
	}
	return body[3:end], true
}

func compileLookaheadBranch(flags, branch string) (filterBranch, error) {
	curFlags := flags
	for {
		extra, inner, unwrapped := unwrapOuterGroup(branch)
		if !unwrapped {
			break
		}
		curFlags += extra
		branch = inner
	}
	flags = curFlags
	if re, err := regexp.Compile(flags + branch); err == nil {
		return filterBranch{rem: re}, nil
	}

	var (
		startAsserts []filterAssert
		trailAsserts []filterAssert
		remBuf       strings.Builder
		suffixBuf    strings.Builder
		beforePrefix = true
		hasTrailing  = false
		inClass      = false
		classStart   = -1
	)

	writeActive := func(s string) {
		if hasTrailing {
			suffixBuf.WriteString(s)
		} else {
			remBuf.WriteString(s)
		}
	}
	writeByte := func(b byte) {
		if hasTrailing {
			suffixBuf.WriteByte(b)
		} else {
			remBuf.WriteByte(b)
		}
	}

	for i := 0; i < len(branch); i++ {
		c := branch[i]
		if c == '\\' {
			if i+1 < len(branch) {
				tok := branch[i : i+2]
				if !inClass && tok == `\A` && beforePrefix {
					writeActive(tok)
				} else {
					if !hasTrailing {
						beforePrefix = false
					}
					writeActive(tok)
				}
				i++
				continue
			}
			return filterBranch{}, fmt.Errorf("dangling escape")
		}
		if inClass {
			if c == ']' && i > classStart {
				inClass = false
			}
			writeByte(c)
			continue
		}
		if c == '[' {
			inClass = true
			classStart = i + 1
			if classStart < len(branch) && branch[classStart] == '^' {
				classStart++
			}
			if !hasTrailing {
				beforePrefix = false
			}
			writeByte('[')
			continue
		}
		if c == '^' && beforePrefix && !hasTrailing {
			writeByte('^')
			continue
		}
		if c == '(' {
			end, err := findGroupEnd(branch, i)
			if err != nil {
				return filterBranch{}, err
			}
			group := branch[i : end+1]
			body := branch[i+1 : end]

			// Inline flags (?i), (?im), etc.
			if strings.HasPrefix(body, "?") && isInlineFlagBody(body[1:]) {
				curFlags += group
				writeActive(group)
				i = end
				continue
			}

			// Lookahead (?=...) or (?!...)
			if strings.HasPrefix(body, "?=") || strings.HasPrefix(body, "?!") {
				neg := body[1] == '!'
				inner := body[2:]
				re, err := regexp.Compile(curFlags + `\A(?:` + inner + `)`)
				if err != nil {
					return filterBranch{}, fmt.Errorf("unsupported lookahead body %q: %w", inner, err)
				}
				if !hasTrailing && beforePrefix {
					startAsserts = append(startAsserts, filterAssert{neg: neg, re: re})
				} else {
					if hasTrailing && suffixBuf.Len() > 0 {
						return filterBranch{}, fmt.Errorf("multiple separated trailing lookaheads are not supported")
					}
					hasTrailing = true
					trailAsserts = append(trailAsserts, filterAssert{neg: neg, re: re})
				}
				i = end
				continue
			}

			// Idiom: ^(?:(?!X).)*$ or ^((?!X).)+$ (when only end anchors follow)
			if beforePrefix && !hasTrailing && end+1 < len(branch) && (branch[end+1] == '*' || branch[end+1] == '+') {
				restAfter := branch[end+2:]
				if restAfter == "" || restAfter == "$" || restAfter == `\z` {
					if negInner, ok := matchNegativeDotScan(body); ok {
						re, err := regexp.Compile(curFlags + "(?s:" + negInner + ")")
						if err != nil {
							return filterBranch{}, fmt.Errorf("unsupported negative scan %q: %w", negInner, err)
						}
						startAsserts = append(startAsserts, filterAssert{neg: true, re: re})
						beforePrefix = false
						writeActive("." + string(branch[end+1]))
						i = end + 1
						continue
					}
				}
			}

			if !hasTrailing {
				beforePrefix = false
			}
			writeActive(group)
			i = end
			continue
		}

		if !hasTrailing {
			beforePrefix = false
		}
		writeByte(c)
	}

	if !hasTrailing {
		remStr := remBuf.String()
		var remRe *regexp.Regexp
		if remStr != "" {
			var err error
			remRe, err = regexp.Compile(flags + remStr)
			if err != nil {
				return filterBranch{}, err
			}
		}
		return filterBranch{
			startAsserts: startAsserts,
			rem:          remRe,
		}, nil
	}

	prefixStr := remBuf.String()
	if prefixStr == "." || strings.HasSuffix(prefixStr, ".*") || strings.HasSuffix(prefixStr, ".+") || strings.HasSuffix(prefixStr, ".*?") || strings.HasSuffix(prefixStr, ".+?") {
		return filterBranch{}, fmt.Errorf("lookahead after wildcard prefix is not supported")
	}
	prefixRe, err := regexp.Compile(flags + prefixStr)
	if err != nil {
		return filterBranch{}, err
	}
	var suffixRe *regexp.Regexp
	if suf := suffixBuf.String(); suf != "" {
		suffixRe, err = regexp.Compile(curFlags + `\A(?:` + suf + `)`)
		if err != nil {
			return filterBranch{}, err
		}
	}
	return filterBranch{
		startAsserts: startAsserts,
		hasTrailing:  true,
		prefixRe:     prefixRe,
		trailAsserts: trailAsserts,
		suffixRe:     suffixRe,
	}, nil
}
