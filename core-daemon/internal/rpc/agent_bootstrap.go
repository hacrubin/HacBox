package rpc

import "time"

const (
	bootstrapPending uint32 = iota
	bootstrapClaimed
	bootstrapExpired
)

// A desktop authentication or a successful start takes permanent ownership.
// Agent authentication alone does not mean the requested operation succeeded.
func (s *Server) claimBootstrap() bool {
	return s.bootstrap.CompareAndSwap(bootstrapPending, bootstrapClaimed) ||
		s.bootstrap.Load() == bootstrapClaimed
}

func (s *Server) expireBootstrap() bool {
	// A start may take longer than the deadline. Let it finish and claim
	// ownership before deciding whether the daemon should exit.
	s.opMu.Lock()
	defer s.opMu.Unlock()
	return s.bootstrap.CompareAndSwap(bootstrapPending, bootstrapExpired)
}

// ExpireUnusedBootstrap bounds the lifetime of an unclaimed CLI launch.
func (s *Server) ExpireUnusedBootstrap(timeout time.Duration) {
	timer := time.NewTimer(timeout)
	go func() {
		defer timer.Stop()
		select {
		case <-s.stopCh:
			return
		case <-timer.C:
			if s.expireBootstrap() {
				s.Shutdown()
			}
		}
	}()
}

// ShutdownHeadless also handles setup failures and early signals. An unused
// bootstrap has no active runtime or system proxy to tear down.
func (s *Server) ShutdownHeadless() {
	s.expireBootstrap()
	s.Shutdown()
}
