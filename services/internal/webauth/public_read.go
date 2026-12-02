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

// ClientBucket returns the rate-limit identity obtained from trusted forwarding
// metadata when Middleware resolved it, or from the direct peer otherwise.
func ClientBucket(ctx context.Context, peer string) string {
	client, known := ctx.Value(publicClientKey{}).(string)
	if !known {
		host, _, err := net.SplitHostPort(peer)
		if err != nil {
			host = peer
		}
		ip, _ := netip.ParseAddr(host)
		client, _ = clientBuckets(ip.Unmap())
	}
	return client
}

// Allow accounts for a request from the client's network bucket.
func (l *PublicReadLimiter) Allow(ctx context.Context, peer string, now time.Time) error {
	return l.AllowClient(ClientBucket(ctx, peer), now)
}

// AllowClient accounts for a request from an already verified client identity.
func (l *PublicReadLimiter) AllowClient(client string, now time.Time) error {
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
