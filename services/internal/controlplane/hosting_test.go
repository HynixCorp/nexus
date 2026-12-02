package controlplane

import (
	"context"
	"crypto/ed25519"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"slices"
	"strings"
	"testing"
	"time"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/google/uuid"
	natsServer "github.com/nats-io/nats-server/v2/server"
	"github.com/nats-io/nats.go"
	"google.golang.org/protobuf/proto"
	core "k8s.io/api/core/v1"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/types"
)

const defaultHostingPolicy = "../../../deploy/helm/nexus/hosting/default.yaml"

func hostingFixture(t *testing.T, store Store) (*Service, *fakeBus, string) {
	t.Helper()
	config, err := LoadHostingConfig(defaultHostingPolicy)
	must(t, err)
	s, bus := testServiceWith(t, store)
	s.hosting = &hostingService{config: config, publicS3: "https://storage.example.test"}
	template := survivalTemplate()
	template.Name = "survival-vanilla"
	must(t, s.kube.Create(t.Context(), template))
	created, err := s.CreateServer(lobby(t), connect.NewRequest(&v1.CreateServerRequest{
		TemplateId: template.Name, ActorUuid: ownerID, DisplayName: "Hosting tests", Visibility: v1.Visibility_VISIBILITY_PRIVATE,
	}))
	must(t, err)
	id := created.Msg.GetServer().GetId()
	cr := kubeServer(t, s, id)
	cr.UID = types.UID(uuid.NewString())
	must(t, s.kube.Update(t.Context(), cr))
	phase(t, s, id, api.MinecraftServerStatus{Phase: api.PhaseReady})
	return s, bus, id
}

func hostingPlayer(t *testing.T, id string) context.Context {
	return asRole(t.Context(), "player", "player:"+id)
}

func TestHostingWorkloadsCannotClaimAbsentOwners(t *testing.T) {
	stores(t, func(t *testing.T, store Store) {
		s, bus, id := hostingFixture(t, store)
		setPlan(t, s, ownerID, "plus")
		_, pod := hostingRuntime(t, s, id)
		lobbyCR := &api.MinecraftServer{
			ObjectMeta: metav1.ObjectMeta{Name: "hosting-lobby", Namespace: s.config.Namespace, UID: "hosting-lobby-uid"},
			Spec:       api.MinecraftServerSpec{Kind: api.KindLobby},
			Status:     api.MinecraftServerStatus{Phase: api.PhaseReady},
		}
		must(t, s.kube.Create(t.Context(), lobbyCR))
		claims := platform.Claims{Role: "lobby", Subject: "server:" + lobbyCR.Name, ServerUID: string(lobbyCR.UID)}
		if !s.CurrentWorkload(t.Context(), claims) {
			t.Fatal("test lobby credential is invalid")
		}
		public, private, err := ed25519.GenerateKey(nil)
		must(t, err)
		lobbyToken, err := platform.SignToken(private, claims)
		must(t, err)
		proxyToken, err := platform.SignToken(private, platform.Claims{Role: "proxy", Subject: "proxy:edge-1"})
		must(t, err)
		host := httptest.NewServer(s.Handler(public, nil))
		t.Cleanup(host.Close)
		bus.mu.Lock()
		bus.locations = map[string]string{ownerID: id}
		bus.mu.Unlock()

		snapshotID := uuid.NewString()
		for _, tc := range []struct{ method, extra string }{
			{"GetHosting", ""},
			{"SetHostedPlugin", `,"pluginId":"patpat","version":"1.2.5"`},
			{"GetHostingConsole", ""},
			{"RunHostingCommand", `,"command":"list"`},
			{"ListHostingSnapshots", ""},
			{"ChangeHostingSnapshot", fmt.Sprintf(`,"action":"HOSTING_SNAPSHOT_ACTION_RESTORE","snapshotId":%q`, snapshotID)},
			{"DownloadHostingSnapshot", fmt.Sprintf(`,"snapshotId":%q`, snapshotID)},
			{"BeginHostingUpload", `,"sizeBytes":"1024"`},
			{"ImportHostingUpload", fmt.Sprintf(`,"uploadId":%q`, uuid.NewString())},
		} {
			t.Run(tc.method, func(t *testing.T) {
				for _, token := range []string{lobbyToken, proxyToken} {
					req, err := http.NewRequestWithContext(t.Context(), http.MethodPost,
						host.URL+"/"+nexusv1connect.HostingServiceName+"/"+tc.method,
						strings.NewReader(fmt.Sprintf(`{"id":%q,"actorUuid":%q%s}`, id, ownerID, tc.extra)))
					must(t, err)
					req.Header.Set("Content-Type", "application/json")
					req.Header.Set("Authorization", "Bearer "+token)
					res, err := host.Client().Do(req)
					must(t, err)
					raw, err := io.ReadAll(res.Body)
					res.Body.Close()
					must(t, err)
					if res.StatusCode != http.StatusForbidden {
						t.Fatalf("status = %d, response = %s", res.StatusCode, raw)
					}
				}
			})
		}
		agent := nexusv1connect.NewAgentHostingServiceClient(host.Client(), host.URL)
		_, err = agent.GetHostingBoot(t.Context(), bearer(&v1.GetHostingBootRequest{Id: id, PodUid: string(pod.UID)}, lobbyToken))
		code(t, err, connect.CodePermissionDenied)
		_, err = agent.ReportHostingBoot(t.Context(), bearer(&v1.ReportHostingBootRequest{Id: id, PodUid: string(pod.UID)}, lobbyToken))
		code(t, err, connect.CodePermissionDenied)

		bus.mu.Lock()
		bus.locations[ownerID] = lobbyCR.Name
		bus.mu.Unlock()
		rpc := nexusv1connect.NewHostingServiceClient(host.Client(), host.URL)
		reply, err := rpc.GetHosting(t.Context(), bearer(&v1.GetHostingRequest{Id: id, ActorUuid: ownerID}, lobbyToken))
		must(t, err)
		if !reply.Msg.Owner {
			t.Fatal("lobby presence did not authorize the owner")
		}
		_, err = s.GetHosting(hostingPlayer(t, otherID), connect.NewRequest(&v1.GetHostingRequest{Id: id, ActorUuid: ownerID}))
		code(t, err, connect.CodePermissionDenied)
	})
}

func TestHostingPlanAndPluginTransitions(t *testing.T) {
	stores(t, func(t *testing.T, store Store) {
		s, _, id := hostingFixture(t, store)
		set := func(actor context.Context, plugin, version string) error {
			_, err := s.SetHostedPlugin(actor, connect.NewRequest(&v1.SetHostedPluginRequest{
				Id: id, ActorUuid: ownerID, PluginId: plugin, Version: version,
			}))
			return err
		}
		code(t, set(hostingPlayer(t, friendID), "patpat", "1.2.5"), connect.CodePermissionDenied)
		owner := hostingPlayer(t, ownerID)
		code(t, set(owner, "patpat", "1.2.5"), connect.CodeResourceExhausted)
		s.UseSupporterEntitlements(func(_ context.Context, ids []string, _ time.Time) (map[string]*v1.EconomyEntitlements, error) {
			return map[string]*v1.EconomyEntitlements{ids[0]: {Supporter: &v1.SupporterPerks{RankId: "lantern"}}}, nil
		})
		must(t, set(owner, "patpat", "1.2.5"))
		code(t, set(owner, "patpat", "999"), connect.CodeFailedPrecondition)
		code(t, set(owner, "minimotd", "2.2.5"), connect.CodeFailedPrecondition)
		reply, err := s.GetHosting(owner, connect.NewRequest(&v1.GetHostingRequest{Id: id, ActorUuid: friendID}))
		must(t, err)
		plugin := reply.Msg.Plugins[0]
		if plugin.DesiredVersion != "1.2.5" || plugin.ActiveVersion != "" || reply.Msg.Limits.GetConsole() ||
			reply.Msg.Limits.GetPluginSlots() != 1 || reply.Msg.Limits.GetUploadBytes() != 64<<20 {
			t.Fatalf("wrong initial selection or entitlement: %v", reply.Msg)
		}
		token, pod := hostingRuntime(t, s, id)
		boot, err := s.GetHostingBoot(token, connect.NewRequest(&v1.GetHostingBootRequest{Id: id, PodUid: string(pod.UID)}))
		must(t, err)
		if len(boot.Msg.Plugins) != 1 || boot.Msg.Plugins[0].Release.GetVersion() != "1.2.5" {
			t.Fatalf("unexpected boot policy: %v", boot.Msg)
		}
		_, err = s.ReportHostingBoot(token, connect.NewRequest(&v1.ReportHostingBootRequest{
			Id: id, PodUid: string(pod.UID), Plugins: map[string]string{"patpat": "1.2.5"},
		}))
		must(t, err)
		must(t, set(owner, "patpat", ""))
		after, err := s.GetHosting(owner, connect.NewRequest(&v1.GetHostingRequest{Id: id}))
		must(t, err)
		if after.Msg.Plugins[0].DesiredVersion != "" || after.Msg.Plugins[0].ActiveVersion != "1.2.5" {
			t.Fatalf("removal should be pending: %v", after.Msg.Plugins)
		}
		s.supporters = nil
		setPlan(t, s, ownerID, "plus")
		must(t, set(owner, "minimotd", "2.2.5"))
		must(t, set(owner, "patpat", "1.2.5"))
		setPlan(t, s, ownerID, "free")
		boot, err = s.GetHostingBoot(token, connect.NewRequest(&v1.GetHostingBootRequest{Id: id, PodUid: string(pod.UID)}))
		must(t, err)
		if len(boot.Msg.Plugins) != 0 {
			t.Fatalf("downgrade still booted disallowed plugins: %v", boot.Msg)
		}
	})
}

func hostingRuntime(t *testing.T, s *Service, id string) (context.Context, *core.Pod) {
	t.Helper()
	cr := kubeServer(t, s, id)
	controller := true
	pod := &core.Pod{ObjectMeta: metav1.ObjectMeta{
		Name: id, Namespace: cr.Namespace, UID: types.UID(uuid.NewString()),
		OwnerReferences: []metav1.OwnerReference{{Name: id, UID: cr.UID, Kind: "MinecraftServer", Controller: &controller}},
	}}
	must(t, s.kube.Create(t.Context(), pod))
	return context.WithValue(t.Context(), identityKey{}, platform.Claims{Role: "server", Subject: "server:" + id, ServerUID: string(cr.UID)}), pod
}

func TestHostingConsoleAuthorizationAndAudit(t *testing.T) {
	stores(t, func(t *testing.T, store Store) {
		s, bus, id := hostingFixture(t, store)
		setPlan(t, s, ownerID, "plus")
		_, err := s.UpdateServer(lobby(t), connect.NewRequest(&v1.UpdateServerRequest{
			Id: id, ActorUuid: ownerID, AddMemberUuids: []string{friendID}, AddAdminMemberUuids: []string{friendID},
		}))
		must(t, err)
		token, pod := hostingRuntime(t, s, id)
		ns, err := natsServer.NewServer(&natsServer.Options{Host: "127.0.0.1", Port: -1, NoLog: true, NoSigs: true})
		must(t, err)
		go ns.Start()
		t.Cleanup(ns.WaitForShutdown)
		t.Cleanup(ns.Shutdown)
		if !ns.ReadyForConnections(3 * time.Second) {
			t.Fatal("broker did not start")
		}
		conn, err := nats.Connect(ns.ClientURL())
		must(t, err)
		t.Cleanup(conn.Close)
		s.hosting.broker = conn
		s.hosting.config.Console.CommandsPerMinute = 1
		s.hosting.config.Console.Deny = append(s.hosting.config.Console.Deny, "say")
		now := time.Now()
		s.now = func() time.Time { return now }
		_, err = conn.Subscribe(hostingConsoleSubject+id, func(message *nats.Msg) {
			var req v1.HostingConsoleRequest
			if err := proto.Unmarshal(message.Data, &req); err != nil || req.PodUid != string(pod.UID) {
				t.Error("console request did not bind the pod")
				return
			}
			body, _ := proto.Marshal(&v1.HostingConsoleReply{Lines: []string{"ready"}, Cursor: "run:1"})
			if err := message.Respond(body); err != nil {
				t.Error(err)
			}
		})
		must(t, err)
		must(t, conn.Flush())
		send := func(ctx context.Context, command string) error {
			_, err := s.RunHostingCommand(ctx, connect.NewRequest(&v1.RunHostingCommandRequest{Id: id, ActorUuid: friendID, Command: command}))
			return err
		}
		code(t, send(hostingPlayer(t, otherID), "list"), connect.CodePermissionDenied)
		code(t, send(token, "list"), connect.CodePermissionDenied)
		bus.locations = map[string]string{friendID: id}
		log, err := s.GetHostingConsole(token, connect.NewRequest(&v1.GetHostingConsoleRequest{Id: id, ActorUuid: friendID}))
		must(t, err)
		if log.Msg.Cursor != "run:1" {
			t.Fatalf("unexpected console tail: %v", log.Msg)
		}
		for _, command := range []string{"say denied", "op guest", "execute as @a run list", "list\nstop", "weather clear 99999999"} {
			code(t, send(hostingPlayer(t, friendID), command), connect.CodePermissionDenied)
		}
		must(t, send(hostingPlayer(t, friendID), "list"))
		code(t, send(hostingPlayer(t, ownerID), "list"), connect.CodeResourceExhausted)
		now = now.Add(time.Minute)
		must(t, send(token, "list"))
		must(t, store.Read(t.Context(), func(tx transaction) error {
			audit, err := scan[consoleAuditRecord](tx, hostingAudit, id)
			if len(audit) != 2 || slices.ContainsFunc(audit, func(row record[consoleAuditRecord]) bool {
				return row.value.Actor != friendID || row.value.Command != "list" || row.value.Result != "sent"
			}) {
				t.Errorf("unexpected audit: %+v", audit)
			}
			return err
		}))
	})
}

func hostingS3(t *testing.T, s *Service, id string) (*httptest.Server, hostingStorage) {
	t.Helper()
	objects := map[string][]byte{}
	host := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		key := strings.TrimPrefix(r.URL.Path, "/worlds/")
		switch r.Method {
		case http.MethodPut:
			objects[key], _ = io.ReadAll(r.Body)
		case http.MethodHead:
			body, ok := objects[key]
			if !ok {
				w.WriteHeader(http.StatusNotFound)
				return
			}
			w.Header().Set("Content-Length", fmt.Sprint(len(body)))
			w.Header().Set("ETag", `"etag"`)
		case http.MethodGet:
			if prefix := r.URL.Query().Get("prefix"); prefix != "" {
				_, _ = fmt.Fprint(w, "<ListBucketResult>")
				for object := range objects {
					if strings.HasPrefix(object, prefix) {
						_, _ = fmt.Fprintf(w, "<Contents><Key>%s</Key></Contents>", object)
					}
				}
				_, _ = fmt.Fprint(w, "</ListBucketResult>")
				return
			}
			if body, ok := objects[key]; ok {
				_, _ = w.Write(body)
			} else {
				w.WriteHeader(http.StatusNotFound)
				_, _ = fmt.Fprint(w, "<Error><Code>NoSuchKey</Code></Error>")
			}
		}
	}))
	t.Cleanup(host.Close)
	cr := kubeServer(t, s, id)
	secret := &core.Secret{
		ObjectMeta: metav1.ObjectMeta{Name: "nexus-snapshot-" + id, Namespace: "nexus", OwnerReferences: []metav1.OwnerReference{
			{APIVersion: api.GroupVersion.String(), Kind: "MinecraftServer", Name: id, UID: cr.UID},
		}},
		Data: map[string][]byte{"AWS_ACCESS_KEY_ID": []byte("access"), "AWS_SECRET_ACCESS_KEY": []byte("private")},
	}
	must(t, s.kube.Create(t.Context(), secret))
	s.snapshotTarget = SnapshotTarget{Endpoint: host.URL, Region: "us-east-1", Bucket: "worlds"}
	a, err := s.hostingRead(hostingPlayer(t, ownerID), id, "", true)
	must(t, err)
	storage, err := s.hostingStorage(t.Context(), a.server)
	must(t, err)
	return host, storage
}

func writeHostingObject(t *testing.T, host *httptest.Server, key string, body io.Reader) {
	t.Helper()
	req, err := http.NewRequestWithContext(t.Context(), http.MethodPut, host.URL+"/worlds/"+key, body)
	must(t, err)
	res, err := host.Client().Do(req)
	must(t, err)
	res.Body.Close()
	if res.StatusCode != 200 {
		t.Fatalf("write test object: %s", res.Status)
	}
}

func TestHostingRestoreAndPresignScope(t *testing.T) {
	stores(t, func(t *testing.T, store Store) {
		s, _, id := hostingFixture(t, store)
		owner := hostingPlayer(t, ownerID)
		host, storage := hostingS3(t, s, id)
		at := time.Date(2026, 11, 15, 0, 0, 0, 0, time.UTC)
		snapshotID := at.Format(time.RFC3339Nano)
		key := storage.archiveKey(snapshotID)
		manifest := hostingManifest{Key: key, Size: 8, SHA256: strings.Repeat("0", 64), CreatedAt: at}
		raw, err := json.Marshal(manifest)
		must(t, err)
		writeHostingObject(t, host, key, strings.NewReader("archive!"))
		writeHostingObject(t, host, key+".json", strings.NewReader(string(raw)))
		writeHostingObject(t, host, storage.prefix+"latest.json", strings.NewReader(string(raw)))

		download, err := s.DownloadHostingSnapshot(owner, connect.NewRequest(&v1.DownloadHostingSnapshotRequest{Id: id, SnapshotId: snapshotID}))
		must(t, err)
		link, err := url.Parse(download.Msg.Url)
		must(t, err)
		if link.Host != "storage.example.test" || link.Path != "/worlds/"+key || link.Query().Get("X-Amz-Expires") != "300" {
			t.Fatalf("download was not scoped to one world, object and expiry: %s", link.Redacted())
		}
		_, err = s.DownloadHostingSnapshot(owner, connect.NewRequest(&v1.DownloadHostingSnapshotRequest{Id: id, SnapshotId: "../other-world"}))
		code(t, err, connect.CodeInvalidArgument)
		put, err := storage.upload(t.Context(), storage.prefix+"uploads/"+uuid.NewString()+".zip", 123)
		must(t, err)
		signed, err := url.Parse(put)
		must(t, err)
		if !strings.Contains(signed.Query().Get("X-Amz-SignedHeaders"), "content-length") || signed.Query().Get("X-Amz-Expires") != "300" {
			t.Fatal("upload signature did not include its exact size limit")
		}

		request := connect.NewRequest(&v1.ChangeHostingSnapshotRequest{Id: id, SnapshotId: snapshotID, Action: v1.HostingSnapshotAction_HOSTING_SNAPSHOT_ACTION_RESTORE})
		job, err := s.ChangeHostingSnapshot(owner, request)
		must(t, err)
		if job.Msg.Job.Phase != hostingStopping || kubeServer(t, s, id).Spec.Lifecycle.DesiredState != api.DesiredHibernated {
			t.Fatal("restore did not request an orderly stop")
		}
		must(t, s.advanceHosting(t.Context()))
		a, err := s.hostingRead(owner, id, "", true)
		must(t, err)
		if a.state.Job.Phase != hostingStopping {
			t.Fatal("restore advanced without a retirement receipt")
		}
		_, err = s.StartServer(owner, connect.NewRequest(&v1.StartServerRequest{Id: id, ActorUuid: ownerID}))
		code(t, err, connect.CodeFailedPrecondition)
		phase(t, s, id, api.MinecraftServerStatus{Phase: api.PhaseHibernated})
		must(t, s.advanceHosting(t.Context()))
		must(t, s.advanceHosting(t.Context()))
		a, err = s.hostingRead(owner, id, "", true)
		must(t, err)
		if a.state.Job.Phase != hostingStarting || kubeServer(t, s, id).Spec.Lifecycle.DesiredState != api.DesiredRunning {
			t.Fatalf("restore did not start the replacement: %+v", a.state.Job)
		}
		pin, _, err := storage.resolveSnapshot(t.Context(), "rollback")
		must(t, err)
		if pin.Key != key {
			t.Fatal("the previous world was not pinned")
		}
		token, pod := hostingRuntime(t, s, id)
		boot, err := s.GetHostingBoot(token, connect.NewRequest(&v1.GetHostingBootRequest{Id: id, PodUid: string(pod.UID)}))
		must(t, err)
		if boot.Msg.Activation.GetSnapshot().GetKey() != key {
			t.Fatalf("replacement did not receive its verified target: %v", boot.Msg)
		}
		phase(t, s, id, api.MinecraftServerStatus{Phase: api.PhaseReady})
		must(t, s.advanceHosting(t.Context()))
		a, err = s.hostingRead(owner, id, "", true)
		must(t, err)
		if a.state.Job.Phase != hostingStarting {
			t.Fatal("restore completed without the agent's commit result")
		}
		_, err = s.ReportHostingBoot(token, connect.NewRequest(&v1.ReportHostingBootRequest{Id: id, PodUid: string(pod.UID), JobId: job.Msg.Job.Id}))
		must(t, err)
		must(t, s.advanceHosting(t.Context()))
		a, err = s.hostingRead(owner, id, "", true)
		must(t, err)
		if a.state.Job.Phase != hostingComplete {
			t.Fatalf("job phase = %s", a.state.Job.Phase)
		}
	})
}

func TestHostingCatalogChecksums(t *testing.T) {
	filename := os.Getenv("NEXUS_HOSTING_CONFIG")
	if filename == "" {
		filename = defaultHostingPolicy
	}
	cfg, err := LoadHostingConfig(filename)
	must(t, err)
	if len(cfg.Plugins) == 0 {
		t.Fatal("no curated artifacts")
	}
	if os.Getenv("NEXUS_VERIFY_HOSTING_CATALOG") != "1" {
		t.Skip("set NEXUS_VERIFY_HOSTING_CATALOG=1 to verify artifacts from their source")
	}
	client := &http.Client{Timeout: 30 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error {
		return http.ErrUseLastResponse
	}}
	for _, plugin := range cfg.Plugins {
		for _, release := range plugin.Releases {
			t.Run(plugin.ID+"/"+release.Version, func(t *testing.T) {
				req, err := http.NewRequestWithContext(t.Context(), http.MethodGet, release.URL, nil)
				must(t, err)
				res, err := client.Do(req)
				must(t, err)
				defer res.Body.Close()
				if res.StatusCode != http.StatusOK {
					t.Fatalf("source returned %s", res.Status)
				}
				hash := sha256.New()
				n, err := io.Copy(hash, io.LimitReader(res.Body, (32<<20)+1))
				must(t, err)
				if n > 32<<20 || !strings.EqualFold(hex.EncodeToString(hash.Sum(nil)), release.SHA256) {
					t.Fatal("published artifact does not match catalog size or SHA-256")
				}
			})
		}
	}
}

func TestHostingUploadLeaseAndPlanLimit(t *testing.T) {
	stores(t, func(t *testing.T, store Store) {
		s, _, id := hostingFixture(t, store)
		owner := hostingPlayer(t, ownerID)
		host, storage := hostingS3(t, s, id)
		begin := func(size int64) (*v1.BeginHostingUploadResponse, error) {
			out, err := s.BeginHostingUpload(owner, connect.NewRequest(&v1.BeginHostingUploadRequest{Id: id, SizeBytes: size}))
			if err != nil {
				return nil, err
			}
			return out.Msg, nil
		}
		_, err := begin(123)
		code(t, err, connect.CodeResourceExhausted)
		setPlan(t, s, ownerID, "plus")
		_, err = begin(128<<20 + 1)
		code(t, err, connect.CodeResourceExhausted)
		ticket, err := begin(123)
		must(t, err)
		_, err = begin(123)
		code(t, err, connect.CodeFailedPrecondition)
		signed, err := url.Parse(ticket.Url)
		must(t, err)
		key := storage.prefix + "uploads/" + ticket.UploadId + ".zip"
		if signed.Path != "/worlds/"+key {
			t.Fatalf("signed upload names an unexpected object")
		}
		importUpload := func(upload string) (*connect.Response[v1.ImportHostingUploadResponse], error) {
			return s.ImportHostingUpload(owner, connect.NewRequest(&v1.ImportHostingUploadRequest{Id: id, UploadId: upload}))
		}
		_, err = importUpload(uuid.NewString())
		code(t, err, connect.CodeFailedPrecondition)
		writeHostingObject(t, host, key, strings.NewReader("too small"))
		_, err = importUpload(ticket.UploadId)
		code(t, err, connect.CodeFailedPrecondition)
		writeHostingObject(t, host, key, strings.NewReader(strings.Repeat("z", 123)))
		queued, err := importUpload(ticket.UploadId)
		must(t, err)
		if queued.Msg.GetJob().GetPhase() != hostingStopping {
			t.Fatalf("import phase = %s", queued.Msg.GetJob().GetPhase())
		}
		a, err := s.hostingRead(owner, id, "", true)
		must(t, err)
		if a.state.Job.Activation.UploadEtag != `"etag"` || a.state.Job.Activation.UploadBytes != 123 {
			t.Fatal("the import did not bind the observed size and ETag")
		}
	})
}

func TestHostingManualRestorePointLimit(t *testing.T) {
	stores(t, func(t *testing.T, store Store) {
		s, _, id := hostingFixture(t, store)
		owner := hostingPlayer(t, ownerID)
		host, storage := hostingS3(t, s, id)
		now := time.Now().UTC()
		key := storage.archiveKey(now.Format(time.RFC3339Nano))
		manifest, err := json.Marshal(hostingManifest{
			Key: key, Size: 8, SHA256: strings.Repeat("1", 64), CreatedAt: now,
		})
		must(t, err)
		writeHostingObject(t, host, storage.prefix+"latest.json", strings.NewReader(string(manifest)))
		phase(t, s, id, api.MinecraftServerStatus{Phase: api.PhaseHibernated})
		cr := kubeServer(t, s, id)
		cr.Spec.Lifecycle.DesiredState = api.DesiredHibernated
		must(t, s.kube.Update(t.Context(), cr))
		phase(t, s, id, api.MinecraftServerStatus{Phase: api.PhaseHibernated})
		request := connect.NewRequest(&v1.ChangeHostingSnapshotRequest{Id: id, Action: v1.HostingSnapshotAction_HOSTING_SNAPSHOT_ACTION_CREATE_POINT})
		point, err := s.ChangeHostingSnapshot(owner, request)
		must(t, err)
		must(t, s.advanceHosting(t.Context()))
		must(t, s.advanceHosting(t.Context()))
		pinned, _, err := storage.resolveSnapshot(t.Context(), point.Msg.Job.Id)
		must(t, err)
		if pinned.Key != key || kubeServer(t, s, id).Spec.Lifecycle.DesiredState != api.DesiredHibernated {
			t.Fatal("point did not pin the confirmed world or unexpectedly woke it")
		}
		_, err = s.ChangeHostingSnapshot(owner, request)
		code(t, err, connect.CodeResourceExhausted)
	})
}
