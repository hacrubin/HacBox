package topology

import (
	"fmt"
	"testing"
)

func largeCompileRequest() CompileRequest {
	req := CompileRequest{PolicyGroupsEnabled: true, ActiveGroupID: 1, ActiveProfileID: 1}
	for i := range 1500 {
		req.Profiles = append(req.Profiles, ProfileInput{ID: int64(i + 1), GroupID: 1, OrderIndex: i, Name: fmt.Sprintf("edge-%d", i+1), Protocol: "SOCKS5", Config: ProxyConfig{Protocol: "SOCKS5", Server: "example.test", ServerPort: 1080}})
	}
	for i := range 20 {
		req.PolicyGroups = append(req.PolicyGroups, PolicyGroupInput{ID: int64(i + 1), Tag: fmt.Sprintf("group-%d", i), Type: "selector", OrderIndex: i, SourceGroupIds: []int64{-1}, IncludeRegex: "^edge-[0-9]+$", ExcludeRegex: "expired"})
	}
	return req
}

func BenchmarkCompile1500x20(b *testing.B) {
	req := largeCompileRequest()
	b.ReportAllocs()
	for b.Loop() {
		res, err := Compile(req)
		if err != nil {
			b.Fatal(err)
		}
		if len(res.Outbounds) != 1520 {
			b.Fatal(len(res.Outbounds))
		}
	}
}
