package agent

import (
	"context"
	"net/netip"
	"net/url"
	"os"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode"

	pb "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/google/uuid"
	"github.com/nats-io/nats.go"
	"golang.org/x/time/rate"
	"google.golang.org/protobuf/proto"
)

const consoleBufferLines = 256

type worldConsole struct {
	mu      sync.Mutex
	run     string
	line    uint64
	lines   [consoleBufferLines]string
	secrets []string
}

func newWorldConsole() *worldConsole {
	out := &worldConsole{run: uuid.NewString()}
	for _, entry := range os.Environ() {
		name, value, _ := strings.Cut(entry, "=")
		if secretKeyName.MatchString(name) && len(value) >= 4 {
			out.secrets = append(out.secrets, value)
		}
		if strings.HasSuffix(name, "_URL") {
			if u, err := url.Parse(value); err == nil && u.User != nil {
				if password, ok := u.User.Password(); ok && len(password) >= 4 {
					out.secrets = append(out.secrets, password, url.QueryEscape(password))
				}
			}
		}
	}
	return out
}

var (
	secretKeyName  = regexp.MustCompile(`(?i)(secret|password|token|credential|access[_-]?key|api[_-]?key|private[_-]?key|webhook)`)
	secretField    = regexp.MustCompile(`(?i)(secret|password|token|credential|access[_-]?key|api[_-]?key|private[_-]?key|authorization|webhook|bearer)`)
	privateValue   = regexp.MustCompile(`(?i)(https?://|nats://|eyJ[a-z0-9_-]{7,}\.|AKIA[A-Z0-9]{16}|ASIA[A-Z0-9]{16}|-----BEGIN)`)
	ansiSequence   = regexp.MustCompile("\x1b\\[[0-?]*[ -/]*[@-~]")
	paperLogPrefix = regexp.MustCompile(`^\[[^\]]+\]:\s*`)
	privateChat    = regexp.MustCompile(`(?i)^(\[[^\]]+\] )*(system chat: )?(\* \S|(?:\S+ whispers?|you whisper) to [^:]+:|(?:-> )?\[[^\]]+\] <[^>]+>)`)
	ipv4Literal    = regexp.MustCompile(`\b(?:[0-9]{1,3}\.){3}[0-9]{1,3}\b`)
	ipv6Candidate  = regexp.MustCompile(`[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*`)
	consoleSafe    = regexp.MustCompile(`^(list|say [ -~]{1,120}|time (query (daytime|gametime|day)|set (day|night|noon|midnight|[0-9]{1,5}))|weather (clear|rain|thunder)|difficulty( (peaceful|easy|normal|hard))?)$`)
)

func (c *worldConsole) redact(line string) string {
	line = ansiSequence.ReplaceAllString(line, "")
	line = strings.Map(func(r rune) rune {
		if unicode.IsControl(r) || unicode.In(r, unicode.Cf) {
			return -1
		}
		return r
	}, line)
	if len(line) > 2048 || secretField.MatchString(line) || privateValue.MatchString(line) {
		return "[redacted]"
	}
	for _, secret := range c.secrets {
		if strings.Contains(line, secret) {
			return "[redacted]"
		}
	}
	if strings.Contains(line, " issued server command:") || privateChat.MatchString(paperLogPrefix.ReplaceAllString(line, "")) {
		return "[redacted]"
	}
	line = ipv6Candidate.ReplaceAllStringFunc(line, func(candidate string) string {
		address := strings.TrimRight(candidate, ".")
		if ip, err := netip.ParseAddr(address); err == nil && ip.Is6() {
			return "[redacted IP]" + candidate[len(address):]
		}
		// A log label or punctuation may touch the address, as in ip:2001:db8::1.
		unwrapped := strings.TrimSuffix(strings.TrimPrefix(address, ":"), ":")
		if ip, err := netip.ParseAddr(unwrapped); err == nil && ip.Is6() {
			return strings.Replace(candidate, unwrapped, "[redacted IP]", 1)
		}
		return candidate
	})
	return ipv4Literal.ReplaceAllString(line, "[redacted IP]")
}

func (c *worldConsole) append(line string) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.lines[c.line%consoleBufferLines] = c.redact(line)
	c.line++
}

func (c *worldConsole) read(cursor string) *pb.HostingConsoleReply {
	c.mu.Lock()
	defer c.mu.Unlock()
	start := c.line - min(c.line, 32)
	if run, raw, ok := strings.Cut(cursor, ":"); ok && run == c.run {
		if seen, err := strconv.ParseUint(raw, 10, 64); err == nil && seen <= c.line {
			start = max(seen, c.line-min(c.line, consoleBufferLines))
		}
	}
	end := min(start+32, c.line)
	reply := &pb.HostingConsoleReply{Cursor: c.run + ":" + strconv.FormatUint(end, 10)}
	for at := start; at < end; at++ {
		reply.Lines = append(reply.Lines, c.lines[at%consoleBufferLines])
	}
	return reply
}

func serveWorldConsole(ctx context.Context, cfg Config, service *localService, process *javaProcess) (func(), error) {
	if service.events == nil || process.console.hosting == nil {
		return func() {}, nil
	}
	id := cfg.Identity.ServerId
	conn := service.events.conn
	logRequests := rate.NewLimiter(8, 16)
	sub, err := conn.Subscribe("nexus.hosting.console."+id, func(msg *nats.Msg) {
		replyID, ok := strings.CutPrefix(msg.Reply, "nexus.hosting.reply."+id+".")
		if !ok || len(msg.Data) > 2048 {
			return
		}
		if parsed, err := uuid.Parse(replyID); err != nil || parsed.String() != replyID {
			return
		}
		var request pb.HostingConsoleRequest
		if proto.Unmarshal(msg.Data, &request) != nil || request.PodUid != cfg.PodUID {
			return
		}
		var response *pb.HostingConsoleReply
		switch {
		case !service.isReady() || ctx.Err() != nil:
			response = &pb.HostingConsoleReply{Error: "world is not ready"}
		case request.Command == "":
			if logRequests.Allow() {
				response = process.console.hosting.read(request.Cursor)
			} else {
				response = &pb.HostingConsoleReply{Error: "rate limited"}
			}
		case len(request.Command) > 128 || !consoleSafe.MatchString(request.Command):
			response = &pb.HostingConsoleReply{Error: "command refused"}
		default:
			call, cancel := context.WithTimeout(ctx, time.Second)
			err := process.command(call, "minecraft:"+request.Command)
			cancel()
			response = &pb.HostingConsoleReply{}
			if err != nil {
				response.Error = "console write failed"
			}
		}
		if raw, err := proto.Marshal(response); err == nil {
			_ = conn.Publish(msg.Reply, raw)
		}
	})
	if err != nil {
		return nil, err
	}
	return func() { _ = sub.Unsubscribe() }, nil
}
