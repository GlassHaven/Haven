package openvpn3

import (
	"sync/atomic"
	"testing"
	"time"
)

func TestSessionLifecycleNeverCallsStopOrReconnectAfterCleanup(t *testing.T) {
	// 1. Stop called AFTER start returns and cleanup runs must never touch freed state.
	for i := 0; i < 200; i++ {
		stopCh := make(chan struct{})
		reconnectCh := make(chan int, 1)
		var cleaned atomic.Bool
		var uaf atomic.Bool

		err := runSessionLifecycle(
			stopCh,
			reconnectCh,
			func() error { return ErrConnectFailed },
			func() {
				if cleaned.Load() {
					uaf.Store(true)
				}
			},
			func(int) {
				if cleaned.Load() {
					uaf.Store(true)
				}
			},
			func() { cleaned.Store(true) },
		)
		if err != ErrConnectFailed {
			t.Fatalf("expected ErrConnectFailed, got %v", err)
		}
		close(stopCh)
		reconnectCh <- 5
		time.Sleep(100 * time.Microsecond)
		if uaf.Load() {
			t.Fatalf("use-after-free: stop/reconnect called after cleanup (iter %d)", i)
		}
	}

	// 2. Concurrent Stop racing with start exit must never invoke stop after cleanup.
	for i := 0; i < 500; i++ {
		stopCh := make(chan struct{})
		reconnectCh := make(chan int, 1)
		var cleaned atomic.Bool
		var uaf atomic.Bool

		go func() {
			close(stopCh)
		}()
		_ = runSessionLifecycle(
			stopCh,
			reconnectCh,
			func() error { return nil },
			func() {
				if cleaned.Load() {
					uaf.Store(true)
				}
			},
			func(int) {
				if cleaned.Load() {
					uaf.Store(true)
				}
			},
			func() { cleaned.Store(true) },
		)
		if uaf.Load() {
			t.Fatalf("use-after-free under concurrent stop/exit race (iter %d)", i)
		}
	}
}

func TestSessionStopIsIdempotent(t *testing.T) {
	s := NewSession(Config{}, UserCredentials{}, nil)
	s.Stop()
	s.Stop()
	if err := s.Reconnect(1); err != nil {
		t.Fatalf("Reconnect after Stop should not fail: %v", err)
	}
}
