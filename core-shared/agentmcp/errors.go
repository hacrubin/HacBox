package agentmcp

import (
	"encoding/json"
	"errors"
	"net/http"
)

// Only codes cross the host boundary. Raw error text may include configuration,
// provider responses, or a host exception with a stack trace.
type operationError struct {
	Code    string `json:"code"`
	Message string `json:"message"`
	RPCCode int    `json:"rpcCode"`
}

func (e operationError) Error() string { return e.Message }

var operationErrors = [...]operationError{
	{"operation_failed", "operation failed", -32000},
	{"permission_denied", "permission denied", -32003},
	{"config_rejected", "configuration rejected", -32005},
	{"desktop_required", "desktop client required", -32006},
	{"ambiguous_name", "ambiguous name, specify an ID", -32010},
	{"port_conflict", "port conflict", -32011},
	{"core_stopped", "core is stopped", -32012},
	{"invalid_parameters", "invalid parameters", -32602},
}

func RPCFailure(code int) error {
	for _, e := range operationErrors {
		if code == e.RPCCode {
			return e
		}
	}
	return operationErrors[0]
}

func HostFailure(code string) error {
	for _, e := range operationErrors {
		if code == e.Code {
			return e
		}
	}
	return operationErrors[0]
}

func operationFailed(w http.ResponseWriter, id any, method string, err error) {
	var failure operationError
	if errors.Is(err, ErrInvalid) {
		err = RPCFailure(-32602)
	}
	if !errors.As(err, &failure) {
		failure = operationErrors[0]
	}
	if method == "resources/read" {
		rpcError(w, id, failure.RPCCode, failure.Message)
		return
	}
	b, _ := json.Marshal(failure)
	result := object{"content": []object{{"type": "text", "text": string(b)}}, "isError": true}
	_ = json.NewEncoder(w).Encode(object{"jsonrpc": "2.0", "id": id, "result": result})
}
