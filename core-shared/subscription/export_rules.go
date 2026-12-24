package subscription

import "strings"

// A port, process or network condition constrains the target list. Emitting an
// independent line for each would turn AND into OR and broaden DIRECT rules.
func exportRule(rule ParsedRule, refs clashRefs) ([]string, error) {
	target := firstNonEmpty(refs.target(rule.Outbound), "REJECT")
	var match, ports, processes, networks []string
	var conditionErr error
	add := func(dst *[]string, kind, values string) {
		for _, v := range strings.FieldsFunc(values, func(r rune) bool { return r == ',' || r == '\n' || r == '\r' || r == ';' }) {
			value := strings.TrimSpace(v)
			if value == "" {
				continue
			}
			k := kind
			switch kind {
			case "IP-CIDR":
				if strings.Contains(value, ":") {
					k = "IP-CIDR6"
				}
			case "DOMAIN-SUFFIX":
				value = strings.TrimPrefix(value, ".")
			case "RULE-SET":
				value = strings.ToLower(value)
				prefix, tag, ok := strings.Cut(value, "-")
				if !ok || MapBuiltinRuleSetTag(prefix, tag) != value {
					conditionErr = ErrUnsupportedRoutingCondition
					return
				}
				k, value = strings.ToUpper(prefix), tag
			case "NETWORK":
				if !strings.EqualFold(value, "tcp") && !strings.EqualFold(value, "udp") {
					continue
				}
				value = strings.ToUpper(value)
			}
			*dst = append(*dst, k+","+value)
		}
	}
	add(&match, "DOMAIN", rule.Domains)
	add(&match, "DOMAIN-SUFFIX", rule.DomainSuffixes)
	add(&match, "DOMAIN-KEYWORD", rule.DomainKeywords)
	add(&match, "DOMAIN-REGEX", rule.DomainRegexes)
	add(&match, "IP-CIDR", rule.IpCidrs)
	add(&match, "RULE-SET", rule.RuleSets)
	add(&ports, "DST-PORT", rule.Ports)
	add(&processes, "PROCESS-NAME", rule.Packages)
	add(&networks, "NETWORK", rule.Network)
	if conditionErr != nil {
		return nil, conditionErr
	}
	var dimensions [][]string
	for _, dim := range [][]string{match, ports, processes, networks} {
		if len(dim) > 0 {
			dimensions = append(dimensions, dim)
		}
	}
	if len(dimensions) == 0 {
		return nil, nil
	}
	if len(dimensions) == 1 {
		lines := dimensions[0]
		for i := range lines {
			lines[i] += "," + target
		}
		return lines, nil
	}
	var terms []string
	for _, dim := range dimensions {
		if len(dim) == 1 {
			terms = append(terms, dim[0])
		} else {
			terms = append(terms, "OR,(("+strings.Join(dim, "),(")+"))")
		}
	}
	line := "AND,((" + strings.Join(terms, "),(") + "))," + target
	if _, ok := parseCombinedRule(line); !ok {
		return nil, ErrUnsupportedRoutingCondition
	}
	return []string{line}, nil
}

// Parse only the AND of disjoint dimensions produced above. Never degrade an
// unsupported logical expression into a less restrictive rule.
func parseCombinedRule(line string) (ParsedRule, bool) {
	var rule ParsedRule
	body, ok := strings.CutPrefix(line, "AND,((")
	if !ok {
		return rule, false
	}
	end := strings.LastIndex(body, ")),")
	if end <= 0 {
		return rule, false
	}
	rule.Outbound = strings.TrimSpace(body[end+3:])
	if rule.Outbound == "" || strings.Contains(rule.Outbound, ",") {
		return rule, false
	}
	rule.Name, rule.Enabled = rule.Outbound, true
	seen := map[string]bool{}
	for rest := body[:end]; rest != ""; {
		or := strings.HasPrefix(rest, "OR,((")
		if or {
			rest = rest[5:]
		}
		sep := "),("
		if or {
			sep = "))),("
		}
		term, tail, more := strings.Cut(rest, sep)
		if or && !more {
			var closed bool
			term, closed = strings.CutSuffix(term, "))")
			if !closed {
				return rule, false
			}
		}
		rest = tail
		dimension := ""
		for _, atom := range strings.Split(term, "),(") {
			kind, v, _ := strings.Cut(atom, ",")
			if v == "" || strings.ContainsAny(v, "(),;") {
				return rule, false
			}
			next := "target"
			var dst *string
			switch kind {
			case "DOMAIN":
				dst = &rule.Domains
			case "DOMAIN-SUFFIX":
				dst = &rule.DomainSuffixes
			case "DOMAIN-KEYWORD":
				dst = &rule.DomainKeywords
			case "DOMAIN-REGEX":
				dst = &rule.DomainRegexes
			case "IP-CIDR", "IP-CIDR6":
				dst = &rule.IpCidrs
			case "GEOIP", "GEOSITE":
				dst = &rule.RuleSets
				v = MapBuiltinRuleSetTag(kind, v)
				if v == "" {
					return rule, false
				}
			case "DST-PORT":
				next, dst = "port", &rule.Ports
			case "PROCESS-NAME":
				next, dst = "process", &rule.Packages
			case "NETWORK":
				if or || v != "TCP" && v != "UDP" {
					return rule, false
				}
				next, dst, v = "network", &rule.Network, strings.ToLower(v)
			default:
				return rule, false
			}
			if dimension != "" && dimension != next || seen[next] {
				return rule, false
			}
			dimension = next
			if *dst != "" {
				*dst += ","
			}
			*dst += v
		}
		seen[dimension] = true
	}
	return rule, len(seen) > 1
}
