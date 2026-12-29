package neiwangtong

import (
	"context"
	"net/netip"
	"sync"
	"testing"
	"time"
)

type traceCapture struct {
	mu    sync.Mutex
	lines []string
}

func (c *traceCapture) add(s string) {
	c.mu.Lock()
	c.lines = append(c.lines, s)
	c.mu.Unlock()
}

func (c *traceCapture) dump() string {
	c.mu.Lock()
	defer c.mu.Unlock()
	out := ""
	for _, l := range c.lines {
		out += l + "\n"
	}
	return out
}

// The phone's process is frozen by the system (Doze / App Standby). Its UDP
// socket survives but all packets are dropped while frozen; when it resumes
// every ENet session is stale. The service must notify the far side (ENet
// DISCONNECT) when expiring an idle session, then dial it again. Without the
// notification the stock client keeps the old session active and rejects the
// new CONNECT with a higher cookie, so the phone stays offline for everyone.
func TestExpireNotifiesPeerAndFreshConnectReachesIt(t *testing.T) {
	stock := startStockClient(t, [16]byte{0x51, 0x61})
	mainAddr := netip.AddrPortFrom(loopback, uint16(stock.main.localAddr.Port))
	svc, err := Start(Config{
		Name: "Service", BindIP: loopback, DisableBroadcast: true,
		DiscoveryPort: freePort(t, "udp"), ControlPort: freePort(t, "udp"), TransferPort: freePort(t, "tcp"),
	})
	if err != nil {
		t.Fatal(err)
	}
	defer svc.Close()
	trace := &traceCapture{}
	stock.main.trace = trace.add
	svc.enet.trace = trace.add

	ctx, cancel := context.WithTimeout(context.Background(), 1500*time.Millisecond)
	defer cancel()
	if err := svc.enet.Connect(ctx, mainAddr); err != nil {
		t.Fatalf("first connect: %v\n%s", err, trace.dump())
	}
	svc.enet.mu.Lock()
	stale := svc.enet.sessions[mainAddr]
	svc.enet.mu.Unlock()
	if stale == nil {
		t.Fatal("first connect did not create a session")
	}
	// Pretend the phone was frozen longer than any session lease.
	stale.mu.Lock()
	stale.lastSeen = time.Now().Add(-enetTimeout - time.Second)
	stale.mu.Unlock()
	svc.enet.expire(time.Now())
	if svc.enet.connected(mainAddr) {
		t.Fatal("expire did not drop the stale session")
	}
	// The stock main transport must have received the ENet disconnect and
	// now accept a fresh CONNECT from the same address.
	trace.lines = nil
	ctx2, cancel2 := context.WithTimeout(context.Background(), 1500*time.Millisecond)
	defer cancel2()
	if err := svc.enet.Connect(ctx2, mainAddr); err != nil {
		t.Fatalf("reconnect after expire failed: %v\n%s", err, trace.dump())
	}
}

// After the process was frozen, the service must notice a peer whose lease
// has expired without any incoming frames, mark it offline, and dial the
// remembered control address again by itself.
func TestLinkSweepRedialsAfterSilentFreeze(t *testing.T) {
	stock := startStockClient(t, [16]byte{0x51, 0x62})
	mainAddr := netip.AddrPortFrom(loopback, uint16(stock.main.localAddr.Port))
	svc, err := Start(Config{
		Name: "Service", BindIP: loopback, DisableBroadcast: true,
		DiscoveryPort: freePort(t, "udp"), ControlPort: freePort(t, "udp"), TransferPort: freePort(t, "tcp"),
	})
	if err != nil {
		t.Fatal(err)
	}
	defer svc.Close()
	id, ok := svc.recordDiscovery(stock.card(Reply), netip.AddrPort{}, mainAddr, AvatarPort)
	if !ok {
		t.Fatal("could not seed discovery")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 1500*time.Millisecond)
	defer cancel()
	if err := svc.enet.Connect(ctx, mainAddr); err != nil {
		t.Fatal(err)
	}
	// A completed profile exchange makes the peer online.
	svc.receiveProfile(id, mainAddr, wireProfile{Name: "Stock"}, nil)
	svc.mu.Lock()
	p := svc.peers[id]
	onlineBefore := p.peer.Online
	svc.mu.Unlock()
	if !onlineBefore {
		t.Fatal("peer did not come online after profile exchange")
	}
	// Stock 3.4.3055 may stay quiet on the application layer indefinitely
	// while the session is healthy. A sweep must never invalidate an online
	// peer merely because no inbound app frame arrived recently.
	for i := 0; i < 3; i++ {
		svc.linkSweep()
		svc.mu.Lock()
		online := svc.peers[id].peer.Online
		svc.mu.Unlock()
		if !online {
			t.Fatal("linkSweep wrongly marked a healthy, quiet stock peer offline")
		}
		time.Sleep(20 * time.Millisecond)
	}

	// Now simulate the phone having been frozen: the ENet session expires
	// after the OS dropped its packets. Expiry drops the peer and the sweeper
	// must re-dial the remembered control address and finish a handshake.
	svc.enet.mu.Lock()
	stale := svc.enet.sessions[mainAddr]
	svc.enet.mu.Unlock()
	stale.mu.Lock()
	stale.lastSeen = time.Now().Add(-enetTimeout - time.Second)
	stale.mu.Unlock()
	svc.enet.expire(time.Now())
	svc.mu.Lock()
	offlineAfterExpire := !svc.peers[id].peer.Online
	svc.mu.Unlock()
	if !offlineAfterExpire {
		t.Fatal("expiring the lost session did not mark the peer offline")
	}
	svc.linkSweep()
	deadline := time.Now().Add(4 * time.Second)
	for time.Now().Before(deadline) {
		svc.mu.Lock()
		online := svc.peers[id].peer.Online
		svc.mu.Unlock()
		if online && svc.enet.connected(mainAddr) {
			return
		}
		time.Sleep(30 * time.Millisecond)
	}
	t.Fatalf("peer %s was not re-dialled after its ENet session expired", id)
}
