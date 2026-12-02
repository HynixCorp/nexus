package agent

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
)

type paperProcess interface {
	command(context.Context, string) error
	flush(context.Context) error
	done() <-chan struct{}
	err() error
	signal(os.Signal) error
}

type javaProcess struct {
	cmd       *exec.Cmd
	stdin     *os.File
	commandMu sync.Mutex
	console   *paperConsole
	exited    chan struct{}
	waitErr   error
}

func startPaper(cfg Config, args []string, relayActive bool) (*javaProcess, error) {
	args = javaArguments(cfg, args)
	child := exec.Command(args[0], args[1:]...)
	child.Dir = cfg.DataDir
	child.Env = slices.DeleteFunc(os.Environ(), func(entry string) bool {
		key, _, _ := strings.Cut(entry, "=")
		return key == "NEXUS_VELOCITY_SECRET" || strings.HasPrefix(key, "AWS_") || strings.HasPrefix(key, "NEXUS_TEMPLATE_AWS_") ||
			(key == "NEXUS_TOKEN" && (relayActive || !acceptsControlToken(cfg.Identity.Kind))) ||
			(key == "NEXUS_TOKEN_FILE" && relayActive)
	})
	child.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	child.WaitDelay = 2 * time.Second
	process := &javaProcess{cmd: child, exited: make(chan struct{}), console: &paperConsole{saved: make(chan struct{}, 1)}}
	if cfg.Hosting {
		process.console.hosting = newWorldConsole()
	}
	child.Stdout, child.Stderr = process.console, os.Stderr
	stdin, writer, err := os.Pipe()
	if err != nil {
		return nil, err
	}
	defer stdin.Close()
	child.Stdin, process.stdin = stdin, writer
	if err := child.Start(); err != nil {
		writer.Close()
		return nil, err
	}
	go func() {
		process.waitErr = child.Wait()
		writer.Close()
		close(process.exited)
	}()
	return process, nil
}

func javaArguments(cfg Config, args []string) []string {
	if filepath.Base(args[0]) != "java" {
		return args
	}
	heap := heapMB(cfg.MemoryMB)
	flags := []string{"-Xms" + strconv.Itoa(min(256, max(64, heap/2))) + "m", "-Xmx" + strconv.Itoa(heap) + "m",
		"-Dterminal.jline=false", "-Dterminal.ansi=false"}
	jvmOptions := make([]string, 0, len(args))
	for _, arg := range args[1:] {
		if !strings.HasPrefix(arg, "-") || arg == "-jar" || arg == "-m" || arg == "--module" {
			break
		}
		jvmOptions = append(jvmOptions, arg)
	}
	options := strings.Fields(os.Getenv("JAVA_TOOL_OPTIONS") + " " + os.Getenv("JDK_JAVA_OPTIONS"))
	explicitGC := slices.ContainsFunc(append(options, jvmOptions...), func(option string) bool {
		option = strings.Trim(option, "'\"")
		return strings.HasPrefix(option, "-XX:+Use") && strings.HasSuffix(option, "GC")
	})
	switch {
	case explicitGC:
	case strings.EqualFold(cfg.Identity.Settings["gc"], "zgc"):
		flags = append(flags, "-XX:+UseZGC")
	default:
		// Use Paper's G1 tuning with ergonomic region and survivor sizing on Java 25.
		flags = append(flags,
			"-XX:+UseG1GC", "-XX:+ParallelRefProcEnabled", "-XX:MaxGCPauseMillis=200",
			"-XX:+UnlockExperimentalVMOptions", "-XX:+DisableExplicitGC",
			"-XX:+AlwaysPreTouch", "-XX:G1NewSizePercent=30", "-XX:G1MaxNewSizePercent=40",
			"-XX:G1ReservePercent=20", "-XX:G1HeapWastePercent=5", "-XX:G1MixedGCCountTarget=4",
			"-XX:InitiatingHeapOccupancyPercent=15", "-XX:G1MixedGCLiveThresholdPercent=90",
			"-XX:G1RSetUpdatingPauseTimePercent=5", "-XX:+PerfDisableSharedMem", "-XX:MaxTenuringThreshold=1")
	}
	return slices.Insert(slices.Clone(args), 1, flags...)
}

func (p *javaProcess) command(ctx context.Context, command string) error {
	p.commandMu.Lock()
	defer p.commandMu.Unlock()
	if err := ctx.Err(); err != nil {
		return err
	}
	deadline := time.Now().Add(time.Second)
	if end, ok := ctx.Deadline(); ok && end.Before(deadline) {
		deadline = end
	}
	if err := p.stdin.SetWriteDeadline(deadline); err != nil {
		return err
	}
	_, err := io.WriteString(p.stdin, command+"\n")
	return err
}

func (p *javaProcess) flush(ctx context.Context) error {
	select {
	case <-p.console.saved:
	default:
	}
	if err := p.command(ctx, "save-all flush"); err != nil {
		return err
	}
	select {
	case <-p.console.saved:
		return nil
	case <-p.exited:
		return fmt.Errorf("Paper exited while flushing")
	case <-ctx.Done():
		return ctx.Err()
	}
}

func (p *javaProcess) done() <-chan struct{} { return p.exited }
func (p *javaProcess) err() error            { return p.waitErr }

func (p *javaProcess) signal(signal os.Signal) error {
	sig, ok := signal.(syscall.Signal)
	if !ok {
		return fmt.Errorf("unsupported process signal %v", signal)
	}
	select {
	case <-p.exited:
		return os.ErrProcessDone
	default:
		return syscall.Kill(-p.cmd.Process.Pid, sig)
	}
}

type paperConsole struct {
	mu        sync.Mutex
	line      []byte
	saved     chan struct{}
	hosting   *worldConsole
	oversized bool
}

func (c *paperConsole) Write(chunk []byte) (int, error) {
	n, err := os.Stdout.Write(chunk)
	c.mu.Lock()
	defer c.mu.Unlock()
	for len(chunk) > 0 {
		line, rest, newline := bytes.Cut(chunk, []byte{'\n'})
		if len(c.line)+len(line) > 8<<10 {
			c.oversized = true
			c.line = nil
		} else if !c.oversized {
			c.line = append(c.line, line...)
		}
		if newline {
			if prefix, message, ok := bytes.Cut(bytes.TrimSpace(c.line), []byte("INFO]: ")); ok &&
				bytes.HasPrefix(prefix, []byte("[")) &&
				bytes.Equal(bytes.TrimPrefix(message, []byte("System chat: ")), []byte("Saved the game")) {
				select {
				case c.saved <- struct{}{}:
				default:
				}
			}
			if c.hosting != nil {
				if c.oversized {
					c.hosting.append("[redacted]")
				} else {
					c.hosting.append(string(c.line))
				}
			}
			c.line = c.line[:0]
			c.oversized = false
		}
		chunk = rest
	}
	return n, err
}

func backupPaper(ctx context.Context, paper paperProcess, save func(context.Context) error) (err error) {
	if err := paper.command(ctx, "save-off"); err != nil {
		return err
	}
	defer func() {
		// Canceling a backup must restore autosaves before shutdown continues.
		enableCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), time.Second)
		defer cancel()
		err = errors.Join(err, paper.command(enableCtx, "save-on"))
	}()
	flushCtx, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	if err := paper.flush(flushCtx); err != nil {
		return err
	}
	return save(ctx)
}

func stopPaper(ctx context.Context, paper paperProcess, logFlushFailure func(error)) error {
	deadline, _ := ctx.Deadline()
	saveCtx, cancel := context.WithTimeout(ctx, min(20*time.Second, time.Until(deadline)/2))
	if err := paper.flush(saveCtx); err != nil {
		logFlushFailure(err)
	}
	cancel()
	if err := paper.command(ctx, "stop"); err != nil {
		paper.signal(syscall.SIGTERM)
		return fmt.Errorf("send stop to Paper: %w", err)
	}
	select {
	case <-paper.done():
		return paper.err()
	case <-ctx.Done():
		return ctx.Err()
	}
}

func killPaper(paper paperProcess) {
	select {
	case <-paper.done():
		return
	default:
	}
	paper.signal(syscall.SIGTERM)
	timer := time.NewTimer(2 * time.Second)
	defer timer.Stop()
	select {
	case <-paper.done():
	case <-timer.C:
		paper.signal(syscall.SIGKILL)
		timer.Reset(time.Second)
		select {
		case <-paper.done():
		case <-timer.C:
		}
	}
}

// heapMB reserves a native budget of max(256 MiB, 25%) of the container limit for metaspace, code cache,
// threads and this agent; the operator's HeapMB uses the same formula.
func heapMB[T ~int | ~int32 | ~int64](limitMB T) T {
	return max(128, limitMB-max(256, limitMB/4))
}
