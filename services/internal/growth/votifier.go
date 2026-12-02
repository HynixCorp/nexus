package growth

import (
	"bufio"
	"context"
	"crypto/hmac"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/netip"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"
)

const v2Magic = 0x733A

type receivedVote struct {
	site     VoteSite
	username string
	player   string
	cast     time.Time
}

func voteTime(raw string) (time.Time, error) {
	n, err := strconv.ParseInt(raw, 10, 64)
	if err != nil || n <= 0 {
		return time.Time{}, errInvalid
	}
	if n >= 100_000_000_000 {
		return time.UnixMilli(n).UTC(), nil
	}
	return time.Unix(n, 0).UTC(), nil
}

func readV2(reader io.Reader, challenge string, sites map[string]VoteSite) (receivedVote, error) {
	var size uint16
	if err := binary.Read(reader, binary.BigEndian, &size); err != nil || size == 0 || size > 4096 {
		return receivedVote{}, errInvalid
	}
	body := make([]byte, size)
	if _, err := io.ReadFull(reader, body); err != nil {
		return receivedVote{}, errInvalid
	}
	var envelope struct{ Payload, Signature string }
	var vote struct {
		ServiceName, Username, Challenge, UUID string
		Timestamp                              json.RawMessage
	}
	if json.Unmarshal(body, &envelope) != nil || json.Unmarshal([]byte(envelope.Payload), &vote) != nil ||
		vote.Challenge != challenge || !namePattern.MatchString(vote.Username) {
		return receivedVote{}, errInvalid
	}
	site := sites[vote.ServiceName]
	if len(site.token) == 0 {
		return receivedVote{}, errInvalid
	}
	signature, err := base64.StdEncoding.DecodeString(envelope.Signature)
	mac := hmac.New(sha256.New, site.token)
	mac.Write([]byte(envelope.Payload))
	if err != nil || !hmac.Equal(signature, mac.Sum(nil)) {
		return receivedVote{}, errInvalid
	}
	player := playerID(vote.UUID)
	if vote.UUID != "" && player == "" {
		return receivedVote{}, errInvalid
	}
	raw := string(vote.Timestamp)
	if strings.HasPrefix(raw, "\"") && json.Unmarshal(vote.Timestamp, &raw) != nil {
		return receivedVote{}, errInvalid
	}
	at, err := voteTime(raw)
	return receivedVote{site, vote.Username, player, at}, err
}

func readV1(reader io.Reader, key *rsa.PrivateKey, peer netip.Addr, sites map[string]VoteSite) (receivedVote, error) {
	if key == nil || !peer.IsValid() || !slices.ContainsFunc(mapSites(sites), func(site VoteSite) bool {
		return slices.ContainsFunc(site.prefixes, func(prefix netip.Prefix) bool { return prefix.Contains(peer) })
	}) {
		return receivedVote{}, errInvalid
	}
	ciphertext := make([]byte, key.Size())
	if _, err := io.ReadFull(reader, ciphertext); err != nil {
		return receivedVote{}, errInvalid
	}
	// Votifier v1 mandates PKCS #1 v1.5. Only allowlisted server-list senders reach this point,
	// v1 is opt-in, and every failure returns the same errInvalid, which limits padding-oracle use.
	plain, err := rsa.DecryptPKCS1v15(nil, key, ciphertext) //nolint:staticcheck // Votifier v1 protocol requirement.
	if err != nil {
		return receivedVote{}, errInvalid
	}
	lines := strings.Split(strings.TrimRight(string(plain), "\x00\r\n"), "\n")
	if len(lines) != 5 || strings.TrimSuffix(lines[0], "\r") != "VOTE" {
		return receivedVote{}, errInvalid
	}
	site := sites[strings.TrimSuffix(lines[1], "\r")]
	username := strings.TrimSuffix(lines[2], "\r")
	if !namePattern.MatchString(username) || !slices.ContainsFunc(site.prefixes, func(prefix netip.Prefix) bool {
		return prefix.Contains(peer)
	}) {
		return receivedVote{}, errInvalid
	}
	at, err := voteTime(strings.TrimSuffix(lines[4], "\r"))
	return receivedVote{site, username, "", at}, err
}

func mapSites(sites map[string]VoteSite) []VoteSite {
	values := make([]VoteSite, 0, len(sites))
	for _, site := range sites {
		values = append(values, site)
	}
	return values
}

func (s *Service) receiveVote(ctx context.Context, conn net.Conn, sites map[string]VoteSite) {
	defer conn.Close()
	ctx, cancel := context.WithTimeout(ctx, 6*time.Second)
	defer cancel()
	stop := context.AfterFunc(ctx, func() { _ = conn.Close() })
	defer stop()
	_ = conn.SetDeadline(time.Now().Add(2 * time.Second))
	var random [24]byte
	rand.Read(random[:])
	challenge := base64.RawURLEncoding.EncodeToString(random[:])
	if _, err := fmt.Fprintf(conn, "VOTIFIER 2 %s\n", challenge); err != nil {
		return
	}
	reader := bufio.NewReader(conn)
	first, err := reader.Peek(2)
	if err != nil {
		return
	}
	_ = conn.SetDeadline(time.Now().Add(4 * time.Second))
	if binary.BigEndian.Uint16(first) == v2Magic {
		// Peek leaves the magic in the buffer. The decoder starts at the length.
		_, _ = reader.Discard(2)
		vote, err := readV2(reader, challenge, sites)
		if err == nil {
			err = s.acceptVote(ctx, vote)
		}
		if err != nil {
			_, _ = io.WriteString(conn, "{\"status\":\"error\",\"error\":\"vote rejected\"}\r\n")
			return
		}
		_, _ = io.WriteString(conn, "{\"status\":\"ok\"}\r\n")
		return
	}
	address, _ := netip.ParseAddrPort(conn.RemoteAddr().String())
	vote, err := readV1(reader, s.config.LegacyKey, address.Addr().Unmap(), sites)
	if err == nil {
		if err = s.acceptVote(ctx, vote); err != nil {
			s.log.DebugContext(ctx, "legacy vote could not be accepted", "error", err)
		}
	}
}

// RunVotifier serves one vote per TCP connection. Context cancellation closes
// the listener and waits for bounded in-flight reads.
func (s *Service) RunVotifier(ctx context.Context) error {
	if s.config.VoteListen == "" {
		return nil
	}
	listener, err := (&net.ListenConfig{}).Listen(ctx, "tcp", s.config.VoteListen)
	if err != nil {
		return err
	}
	defer listener.Close()
	return s.serveVotifier(ctx, listener)
}

func (s *Service) serveVotifier(ctx context.Context, listener net.Listener) error {
	stop := context.AfterFunc(ctx, func() { _ = listener.Close() })
	defer stop()

	sites := make(map[string]VoteSite, len(s.config.VoteSites))
	for _, site := range s.config.VoteSites {
		sites[site.Service] = site
	}
	const maxClients = 64
	const maxClientsPerIP = 4
	var mu sync.Mutex
	var active int
	byIP := make(map[netip.Addr]int)
	var workers sync.WaitGroup
	defer workers.Wait()
	for {
		conn, err := listener.Accept()
		if err != nil {
			if ctx.Err() != nil {
				return nil
			}
			return err
		}
		peer, err := netip.ParseAddrPort(conn.RemoteAddr().String())
		ip := peer.Addr().Unmap().WithZone("")
		mu.Lock()
		if err != nil || active == maxClients || byIP[ip] == maxClientsPerIP {
			mu.Unlock()
			_ = conn.Close()
			continue
		}
		active++
		byIP[ip]++
		mu.Unlock()
		workers.Go(func() {
			defer func() {
				mu.Lock()
				defer mu.Unlock()
				active--
				byIP[ip]--
				if byIP[ip] == 0 {
					delete(byIP, ip)
				}
			}()
			s.receiveVote(ctx, conn, sites)
		})
	}
}
