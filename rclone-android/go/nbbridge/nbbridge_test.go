package nbbridge

import (
	"encoding/json"
	"fmt"
	"net"
	"os"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"

	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"

	"sh.haven/rcbridge/socks5"
)

// The on-device repro (see #637) showed netbird's linked-in bind package
// rejects wireguard-go UDP binds on Android unless NB_USE_NETSTACK_MODE is
// set before any bind happens. This package's init sets it; this test fails
// if that init is removed or renamed. It cannot reproduce the failure itself
// on linux — the Android control registration is behind GOOS=android build
// tags — so the env assertion is the regression guard here.
func TestNetstackModeSetForNetbirdClient(t *testing.T) {
	if got := os.Getenv("NB_USE_NETSTACK_MODE"); got != "true" {
		t.Fatalf("NB_USE_NETSTACK_MODE = %q, want %q (set by this package's init)", got, "true")
	}
}

// setRosenpassInConfig must set the flag without disturbing the rest of the
// config: a reconnect's persisted PrivateKey is the peer identity, and clobbering
// it would re-register the peer and burn the setup key again. This guards the
// merge, not the end-to-end engine behaviour (that needs a live NetBird network
// on Android and is verified on-device, not here).
func TestSetRosenpassInConfig(t *testing.T) {
	path := t.TempDir() + "/config.json"

	read := func() map[string]json.RawMessage {
		b, err := os.ReadFile(path)
		if err != nil {
			t.Fatalf("read config: %v", err)
		}
		var m map[string]json.RawMessage
		if err := json.Unmarshal(b, &m); err != nil {
			t.Fatalf("unmarshal config: %v", err)
		}
		return m
	}

	// Absent file: created with the flag set, no other keys invented.
	if err := setRosenpassInConfig(path, true); err != nil {
		t.Fatalf("create: %v", err)
	}
	if got := string(read()["RosenpassEnabled"]); got != "true" {
		t.Fatalf("RosenpassEnabled = %s, want true", got)
	}

	// Existing identity preserved across a toggle to false.
	seed := []byte(`{"PrivateKey":"SECRETKEY","RosenpassEnabled":true}`)
	if err := os.WriteFile(path, seed, 0o600); err != nil {
		t.Fatalf("seed: %v", err)
	}
	if err := setRosenpassInConfig(path, false); err != nil {
		t.Fatalf("toggle off: %v", err)
	}
	m := read()
	if got := string(m["RosenpassEnabled"]); got != "false" {
		t.Fatalf("after toggle off RosenpassEnabled = %s, want false", got)
	}
	if got := string(m["PrivateKey"]); got != `"SECRETKEY"` {
		t.Fatalf("PrivateKey clobbered: %s", got)
	}
}

// Verifies that StartTunnelWithProxy routes NetBird's management gRPC dial
// through Haven's carrier SOCKS5 listener while preserving split-horizon
// hostnames via SOCKS5 ATYP=DOMAINNAME (#876).
func TestStartTunnelWithProxyDialsManagementViaCarrierSocks5(t *testing.T) {
	mgmLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen fake management gRPC: %v", err)
	}
	defer mgmLn.Close()
	mgmPort := mgmLn.Addr().(*net.TCPAddr).Port

	var grpcRequests atomic.Int32
	grpcSrv := grpc.NewServer(
		grpc.UnknownServiceHandler(func(_ any, _ grpc.ServerStream) error {
			grpcRequests.Add(1)
			return status.Error(codes.PermissionDenied, "test stop")
		}),
	)
	defer grpcSrv.Stop()
	go func() { _ = grpcSrv.Serve(mgmLn) }()

	socksLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen carrier socks5: %v", err)
	}
	defer socksLn.Close()

	var socksConnects atomic.Int32
	const internalHost = "netbird.internal.invalid"
	go socks5.Serve(socksLn, func(host string, port int) (net.Conn, error) {
		socksConnects.Add(1)
		if host != internalHost || port != mgmPort {
			return nil, fmt.Errorf("unexpected SOCKS5 target %s:%d", host, port)
		}
		return net.Dial("tcp", net.JoinHostPort("127.0.0.1", strconv.Itoa(mgmPort)))
	})

	mgmURL := fmt.Sprintf("http://%s:%d", internalHost, mgmPort)

	// Invalid SOCKS5 address is rejected synchronously before dialing.
	if _, err := StartTunnelWithProxy("00000000-0000-0000-0000-000000000001", t.TempDir(), "haven-test", mgmURL, "not-a-host-port", false); err == nil {
		t.Fatal("expected invalid socks5Proxy to fail")
	}

	// With carrier SOCKS5 set, management gRPC reaches the internal-only server
	// (whose .invalid hostname cannot resolve on the host network) via SOCKS5.
	_, err = StartTunnelWithProxy(
		"00000000-0000-0000-0000-000000000001",
		t.TempDir(),
		"haven-test",
		mgmURL,
		socksLn.Addr().String(),
		false,
	)
	if socksConnects.Load() == 0 {
		t.Fatalf("expected SOCKS5 dial to %s, got 0 connects (err=%v)", internalHost, err)
	}
	if grpcRequests.Load() == 0 {
		t.Fatalf("expected management gRPC RPC to reach internal server via SOCKS5, got 0 requests (err=%v)", err)
	}
	if err != nil && strings.Contains(err.Error(), "no such host") {
		t.Fatalf("management hostname leaked to host DNS instead of SOCKS5: %v", err)
	}
}
