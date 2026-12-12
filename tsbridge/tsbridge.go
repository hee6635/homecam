// Package tsbridge puts a small Tailscale node inside the HomeCam app (tsnet, userspace: no
// Android VPN, nothing else on the phone goes through it). When the phone is away from home the
// app reaches the camera through it: Forward opens a port on 127.0.0.1 that carries each TCP
// connection over the tailnet to the camera's home address (the home network is shared by a
// Tailscale subnet router, e.g. 192.168.50.0/24).
//
// Built with gomobile bind into tsbridge.aar; Java/Kotlin sees the package as tsbridge.Tsbridge.
package tsbridge

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"regexp"
	"runtime/debug"
	"strings"
	"sync"
	"time"

	"tailscale.com/ipn"
	"tailscale.com/net/netmon"
	"tailscale.com/tsnet"
)

var (
	mu       sync.Mutex
	srv      *tsnet.Server
	startErr string
	forwards = map[string]int{} // target -> local port
)

// last log lines of the node, for Logs() (shown in the app when something fails)
var (
	logMu  sync.Mutex
	logBuf []string
	keyRe  = regexp.MustCompile(`tskey-[A-Za-z0-9_-]+`)
	logFile *os.File
)

// SetLogFile: every log line is also appended to this file (started over when past 256 KB).
func SetLogFile(path string) {
	logMu.Lock()
	defer logMu.Unlock()
	if logFile != nil {
		return
	}
	if fi, err := os.Stat(path); err == nil && fi.Size() > 256<<10 {
		os.Remove(path)
	}
	f, err := os.OpenFile(path, os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0o600)
	if err == nil {
		logFile = f
	}
}

// Note adds a line from the app to the log (to see how far it got before something died).
func Note(s string) { logf("app: %s", s) }

func logf(format string, args ...any) {
	line := time.Now().Format("15:04:05 ") + strings.TrimRight(fmt.Sprintf(format, args...), "\n")
	line = keyRe.ReplaceAllString(line, "tskey-…") // never keep a key in the log
	logMu.Lock()
	if logFile != nil {
		logFile.WriteString(line + "\n") // survives the process dying (read on the next start)
	}
	logBuf = append(logBuf, line)
	if len(logBuf) > 400 {
		logBuf = logBuf[len(logBuf)-400:]
	}
	logMu.Unlock()
}

// Logs returns the last log lines (newest last).
func Logs() string {
	logMu.Lock()
	defer logMu.Unlock()
	return strings.Join(logBuf, "\n")
}

// InterfaceSource is implemented by the app (Kotlin): Android 11+ forbids the netlink calls Go
// uses to list network interfaces, but Java's NetworkInterface still works. One line per
// interface: "name|index|mtu|up(0/1)|loopback(0/1)|addr/prefix,addr/prefix".
type InterfaceSource interface {
	Interfaces() string
}

var (
	ifMu  sync.Mutex
	ifSrc InterfaceSource
)

// SetInterfaceSource must be called before Start.
func SetInterfaceSource(s InterfaceSource) {
	ifMu.Lock()
	ifSrc = s
	ifMu.Unlock()
}

func androidInterfaces() ([]netmon.Interface, error) {
	ifMu.Lock()
	s := ifSrc
	ifMu.Unlock()
	if s == nil {
		return nil, errors.New("no interface source")
	}
	var out []netmon.Interface
	for _, line := range strings.Split(s.Interfaces(), "\n") {
		f := strings.Split(line, "|")
		if len(f) < 6 {
			continue
		}
		var idx, mtu int
		fmt.Sscan(f[1], &idx)
		fmt.Sscan(f[2], &mtu)
		ifc := &net.Interface{Index: idx, MTU: mtu, Name: f[0]}
		if f[3] == "1" {
			ifc.Flags |= net.FlagUp | net.FlagRunning
		}
		if f[4] == "1" {
			ifc.Flags |= net.FlagLoopback
		} else {
			ifc.Flags |= net.FlagBroadcast | net.FlagMulticast
		}
		var addrs []net.Addr
		for _, a := range strings.Split(f[5], ",") {
			if ip, nw, err := net.ParseCIDR(a); err == nil {
				addrs = append(addrs, &net.IPNet{IP: ip, Mask: nw.Mask})
			}
		}
		out = append(out, netmon.Interface{Interface: ifc, AltAddrs: addrs})
	}
	return out, nil
}

func init() {
	netmon.RegisterInterfaceGetter(androidInterfaces)
}

// SetCrashFile: if the Go side ever crashes, the reason is written to this file (the app sends
// it to the camera on the next start).
func SetCrashFile(path string) {
	f, err := os.OpenFile(path, os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0o600)
	if err != nil {
		return
	}
	debug.SetCrashOutput(f, debug.CrashOptions{})
	f.Close()
}
// setLogsDir gives Tailscale a folder for its log state: on Android it finds none by itself and
// panics ("no safe place found to store log state"). Kept next to dir, not inside it (dir is
// wiped by LoginWithKey).
func setLogsDir(dir string) {
	d := filepath.Join(filepath.Dir(dir), "tslogs")
	if err := os.MkdirAll(d, 0o700); err == nil {
		os.Setenv("TS_LOGS_DIR", d)
	}
}

// Start starts the node (once). dir: a private folder that keeps the login. hostname: the
// name shown in the Tailscale admin page.
func Start(dir, hostname string) error {
	mu.Lock()
	defer mu.Unlock()
	if srv != nil {
		return nil
	}
	os.Setenv("TS_NO_LOGS_NO_SUPPORT", "true") // no log upload
	setLogsDir(dir)
	s := &tsnet.Server{
		Dir:      dir,
		Hostname: hostname,
		Logf:     logf,
		UserLogf: logf,
	}
	if err := s.Start(); err != nil {
		startErr = err.Error()
		return err
	}
	srv = s
	go acceptRoutes()
	return nil
}

// acceptRoutes turns on "use subnet routes" (off by default in tsnet), so the home network
// shared by the subnet router can be reached.
func acceptRoutes() {
	for i := 0; i < 600; i++ {
		lc, err := srv.LocalClient()
		if err == nil {
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			_, err = lc.EditPrefs(ctx, &ipn.MaskedPrefs{Prefs: ipn.Prefs{RouteAll: true}, RouteAllSet: true})
			cancel()
			if err == nil {
				return
			}
		}
		time.Sleep(time.Second)
	}
}

// State: "Off", "Starting", "NeedsLogin", "NeedsMachineAuth", "Running", "Stopped", or
// "Error: ..." when the node could not start.
func State() string {
	mu.Lock()
	s := srv
	e := startErr
	mu.Unlock()
	if s == nil {
		if e != "" {
			return "Error: " + e
		}
		return "Off"
	}
	lc, err := s.LocalClient()
	if err != nil {
		return "Starting"
	}
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	st, err := lc.StatusWithoutPeers(ctx)
	if err != nil {
		return "Starting"
	}
	if st.BackendState == "NoState" {
		return "Starting"
	}
	return st.BackendState
}

// LoginURL returns the page where this phone is approved with the Tailscale account (opened
// in the browser once). Empty when already logged in. Waits up to 15 s for the URL.
func LoginURL() (string, error) {
	mu.Lock()
	s := srv
	mu.Unlock()
	if s == nil {
		return "", errors.New("not started")
	}
	lc, err := s.LocalClient()
	if err != nil {
		return "", err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	asked := false
	for {
		st, err := lc.StatusWithoutPeers(ctx)
		if err == nil {
			if st.BackendState == "Running" {
				return "", nil
			}
			if st.AuthURL != "" {
				return st.AuthURL, nil
			}
			if !asked && st.BackendState == "NeedsLogin" {
				asked = true
				_ = lc.StartLoginInteractive(ctx)
			}
		}
		select {
		case <-ctx.Done():
			return "", errors.New("no login page from Tailscale (check the internet connection)")
		case <-time.After(300 * time.Millisecond):
		}
	}
}

// LoginWithKey logs in with an auth key made in the Tailscale admin page (Settings → Keys),
// with no browser. Restarts the node with the key and waits up to 40 s until it is connected.
// The key is not kept anywhere: after this the login lives in dir like a normal login.
func LoginWithKey(dir, hostname, key string) error {
	logf("login: begin")
	mu.Lock()
	if srv != nil {
		logf("login: closing old node")
		srv.Close()
		srv = nil
	}
	// start clean: a half-done browser login left in dir can keep the key from being used
	if ents, err := os.ReadDir(dir); err == nil {
		for _, e := range ents {
			os.RemoveAll(filepath.Join(dir, e.Name()))
		}
	}
	logf("login: dir cleared, starting node with auth key")
	os.Setenv("TS_NO_LOGS_NO_SUPPORT", "true") // no log upload
	setLogsDir(dir)
	s := &tsnet.Server{
		Dir:      dir,
		Hostname: hostname,
		AuthKey:  key,
		Logf:     logf,
		UserLogf: logf,
	}
	if err := s.Start(); err != nil {
		startErr = err.Error()
		logf("start: %v", err)
		mu.Unlock()
		return err
	}
	logf("login: node started")
	srv = s
	startErr = ""
	mu.Unlock()
	go acceptRoutes()

	until := time.Now().Add(40 * time.Second)
	st, last := "", ""
	for time.Now().Before(until) {
		st = State()
		if st != last {
			logf("login: state %s", st)
			last = st
		}
		if st == "Running" {
			return nil
		}
		time.Sleep(500 * time.Millisecond)
	}
	return errors.New("not connected (state " + st + "): check the key")
}

// Logout signs this phone out of the tailnet.
func Logout() error {
	mu.Lock()
	s := srv
	mu.Unlock()
	if s == nil {
		return nil
	}
	lc, err := s.LocalClient()
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return lc.Logout(ctx)
}

// Forward listens on 127.0.0.1 (a free port, returned) and carries every connection to target
// ("192.168.50.37:8554") over the tailnet. Same target again returns the same port.
func Forward(target string) (int, error) {
	mu.Lock()
	defer mu.Unlock()
	if p, ok := forwards[target]; ok {
		return p, nil
	}
	if srv == nil {
		return 0, errors.New("not started")
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return 0, err
	}
	port := ln.Addr().(*net.TCPAddr).Port
	forwards[target] = port
	go serve(ln, target)
	return port, nil
}

func serve(ln net.Listener, target string) {
	for {
		c, err := ln.Accept()
		if err != nil {
			return
		}
		go pipe(c, target)
	}
}

func pipe(c net.Conn, target string) {
	defer c.Close()
	mu.Lock()
	s := srv
	mu.Unlock()
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	r, err := s.Dial(ctx, "tcp", target)
	cancel()
	if err != nil {
		return
	}
	defer r.Close()
	if tc, ok := c.(*net.TCPConn); ok {
		tc.SetNoDelay(true)
	}
	done := make(chan struct{}, 2)
	go func() { io.Copy(r, c); done <- struct{}{} }()
	go func() { io.Copy(c, r); done <- struct{}{} }()
	<-done
}
