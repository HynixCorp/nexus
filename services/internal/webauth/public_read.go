package webauth

import (
	"context"
	"net"
	"net/netip"
	"sync"
	"time"

	"connectrpc.com/connect"
)

type publicClientKey struct{}

// PublicReadLimiter bounds browser traffic to one public, read-only procedure.
// It retains at most 1,200 client buckets and resets them each minute.
type PublicReadLimiter struct {
	mu      sync.Mutex
	minute  int64
	total   int
	clients map[string]int
}

// Allow accounts for a request without a trusted service bearer credential.
func (l *PublicReadLimiter) Allow(ctx context.Context, peer string, now time.Time) error {
	client, known := ctx.Value(publicClientKey{}).(string)
	if !known {
		host, _, err := net.SplitHostPort(peer)
		if err != nil {
			host = peer
		}
		ip, _ := netip.ParseAddr(host)
		client, _ = clientBuckets(ip.Unmap())
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	minute := now.Unix() / 60
	if l.clients == nil || minute != l.minute {
		l.minute, l.total = minute, 0
		l.clients = make(map[string]int)
	}
	if l.total >= 1200 || l.clients[client] >= 60 {
		return rpcError(connect.CodeResourceExhausted, "too many public reads, please retry shortly")
	}
	l.total++
	l.clients[client]++
	return nil
}
