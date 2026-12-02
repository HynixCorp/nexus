package growth

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"slices"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/webauth"
)

type discordClient struct {
	http                       *http.Client
	api, webhook, token, guild string
	clientID                   string
	roles                      map[string]string
}

func newDiscordClient(cfg Config) discordClient {
	return discordClient{
		http: &http.Client{Timeout: 5 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error {
			return http.ErrUseLastResponse
		}},
		api: "https://discord.com/api/v10", webhook: cfg.DiscordWebhook, token: cfg.DiscordBotToken,
		guild: cfg.DiscordGuild, roles: cfg.DiscordRoles, clientID: cfg.DiscordClientID,
	}
}

func (d discordClient) request(ctx context.Context, method, url, auth string, body []byte) (*http.Response, error) {
	req, err := http.NewRequestWithContext(ctx, method, url, bytes.NewReader(body))
	if err != nil {
		return nil, errors.New("Discord request is invalid")
	}
	if auth != "" {
		req.Header.Set("Authorization", auth)
	}
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	response, err := d.http.Do(req)
	if err != nil {
		return nil, errors.New("Discord request failed")
	}
	return response, nil
}

func (d discordClient) identity(ctx context.Context, token string) (string, error) {
	if len(token) < 16 || len(token) > 1024 || strings.ContainsAny(token, " \r\n\t") {
		return "", errInvalid
	}
	response, err := d.request(ctx, http.MethodGet, d.api+"/oauth2/@me", "Bearer "+token, nil)
	if err != nil {
		return "", err
	}
	defer response.Body.Close()
	if response.StatusCode == http.StatusUnauthorized || response.StatusCode == http.StatusForbidden {
		return "", connect.NewError(connect.CodeUnauthenticated, errors.New("Discord identify token is invalid"))
	}
	var authorization struct {
		Application struct{ ID string }
		User        struct{ ID string }
		Scopes      []string
	}
	if response.StatusCode != http.StatusOK || json.NewDecoder(io.LimitReader(response.Body, 16<<10)).Decode(&authorization) != nil {
		return "", errors.New("Discord identity lookup failed")
	}
	if d.clientID == "" || authorization.Application.ID != d.clientID ||
		!slices.Contains(authorization.Scopes, "identify") || !snowflake.MatchString(authorization.User.ID) {
		return "", connect.NewError(connect.CodeUnauthenticated, errors.New("Discord token is not authorized for this application"))
	}
	return authorization.User.ID, nil
}

type discordLinkLimiter struct {
	mu      sync.Mutex
	minute  int64
	clients map[string]int
}

func (l *discordLinkLimiter) allow(key string, now time.Time, limit int) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	minute := now.Unix() / 60
	if l.clients == nil || l.minute != minute {
		l.minute = minute
		l.clients = make(map[string]int)
	}
	used := l.clients[key]
	if used >= limit || used == 0 && len(l.clients) >= 4096 {
		return false
	}
	l.clients[key] = used + 1
	return true
}

type announcement struct {
	Title       string `json:"title"`
	Description string `json:"description"`
}

func (d discordClient) announce(ctx context.Context, a announcement) error {
	if d.webhook == "" {
		return nil
	}
	body, err := json.Marshal(map[string]any{
		"embeds":           []announcement{a},
		"allowed_mentions": map[string]any{"parse": []string{}},
	})
	if err != nil {
		return err
	}
	response, err := d.request(ctx, http.MethodPost, d.webhook, "", body)
	if err != nil {
		return err
	}
	defer response.Body.Close()
	if response.StatusCode < 200 || response.StatusCode >= 300 {
		return errors.New("Discord webhook rejected the announcement")
	}
	return nil
}

func (d discordClient) role(ctx context.Context, id, role, method string) (bool, error) {
	response, err := d.request(ctx, method, d.api+"/guilds/"+d.guild+"/members/"+id+"/roles/"+role, "Bot "+d.token, nil)
	if err != nil {
		return false, err
	}
	defer response.Body.Close()
	if response.StatusCode == http.StatusNotFound {
		var failure struct{ Code int }
		_ = json.NewDecoder(io.LimitReader(response.Body, 4096)).Decode(&failure)
		if failure.Code == 10007 || method == http.MethodDelete && failure.Code == 10011 {
			return false, nil
		}
	}
	if response.StatusCode != http.StatusNoContent {
		return false, errors.New("Discord role sync failed")
	}
	return true, nil
}

type discordPreferences struct {
	ID             string
	Shoutouts      bool
	ShoutoutsSince time.Time
}

func (s *Service) discordStatus(ctx context.Context, player string, shoutouts *bool) (*v1.GetDiscordStatusResponse, error) {
	var prefs discordPreferences
	err := s.db.update(ctx, "discord", func(tx transaction) error {
		var err error
		key := "discord-player:" + player
		prefs, err = read[discordPreferences](tx, key)
		if err != nil || shoutouts == nil {
			return err
		}
		if prefs.Shoutouts != *shoutouts {
			prefs.Shoutouts = *shoutouts
			prefs.ShoutoutsSince = time.Time{}
			if prefs.Shoutouts {
				prefs.ShoutoutsSince = s.now()
			}
			return tx.put(key, prefs)
		}
		return nil
	})
	return &v1.GetDiscordStatusResponse{DiscordUserId: prefs.ID, PurchaseShoutouts: prefs.Shoutouts}, err
}

func (s *Service) GetDiscordStatus(ctx context.Context, _ *connect.Request[v1.GetDiscordStatusRequest]) (*connect.Response[v1.GetDiscordStatusResponse], error) {
	status, err := s.discordStatus(ctx, actor(ctx), nil)
	return connect.NewResponse(status), s.rpcError(ctx, err)
}

func (s *Service) SetPurchaseShoutouts(ctx context.Context, req *connect.Request[v1.SetPurchaseShoutoutsRequest]) (*connect.Response[v1.SetPurchaseShoutoutsResponse], error) {
	if req.Msg.Enabled && s.discord.webhook == "" {
		return nil, s.rpcError(ctx, errDisabled)
	}
	status, err := s.discordStatus(ctx, actor(ctx), &req.Msg.Enabled)
	return connect.NewResponse(&v1.SetPurchaseShoutoutsResponse{Status: status}), s.rpcError(ctx, err)
}

func (s *Service) LinkDiscord(ctx context.Context, req *connect.Request[v1.LinkDiscordRequest]) (*connect.Response[v1.LinkDiscordResponse], error) {
	if !s.config.DiscordEnabled || s.deps.RedeemLink == nil {
		return nil, s.rpcError(ctx, errDisabled)
	}
	code := strings.ToUpper(strings.TrimSpace(req.Msg.LinkCode))
	if len(code) != 6 || strings.Trim(code, "23456789ABCDEFGHJKLMNPQRSTUVWXYZ") != "" {
		return nil, s.rpcError(ctx, errInvalid)
	}
	if !s.discordIPLimit.allow(webauth.ClientBucket(ctx, req.Peer().Addr), s.now(), 12) {
		return nil, s.rpcError(ctx, errRate)
	}
	id, err := s.discord.identity(ctx, req.Msg.DiscordAccessToken)
	if err != nil {
		return nil, s.rpcError(ctx, err)
	}
	if !s.discordUserLimit.allow(id, s.now(), 6) {
		return nil, s.rpcError(ctx, errRate)
	}
	player, err := s.deps.RedeemLink(ctx, code, req.Peer().Addr, req.Header())
	if err != nil {
		return nil, s.rpcError(ctx, err)
	}
	if player = playerID(player); player == "" {
		return nil, s.rpcError(ctx, errIneligible)
	}
	status, err := s.linkDiscord(ctx, player, id)
	return connect.NewResponse(&v1.LinkDiscordResponse{Status: status}), s.rpcError(ctx, err)
}

func (s *Service) linkDiscord(ctx context.Context, player, id string) (*v1.GetDiscordStatusResponse, error) {
	var prefs discordPreferences
	err := s.db.update(ctx, "discord", func(tx transaction) error {
		key, index := "discord-player:"+player, "discord-link:"+id
		linked, err := read[string](tx, index)
		if err != nil {
			return err
		}
		prefs, err = read[discordPreferences](tx, key)
		if err != nil {
			return err
		}
		if linked != "" && linked != player || prefs.ID != "" && prefs.ID != id {
			return errConflict
		}
		prefs.ID = id
		if err := tx.put(index, player); err != nil {
			return err
		}
		if err := tx.put(key, prefs); err != nil {
			return err
		}
		return s.queueRole(tx, id)
	})
	return &v1.GetDiscordStatusResponse{DiscordUserId: prefs.ID, PurchaseShoutouts: prefs.Shoutouts}, err
}

func (s *Service) UnlinkDiscord(ctx context.Context, _ *connect.Request[v1.UnlinkDiscordRequest]) (*connect.Response[v1.UnlinkDiscordResponse], error) {
	player := actor(ctx)
	err := s.db.update(ctx, "discord", func(tx transaction) error {
		key := "discord-player:" + player
		prefs, err := read[discordPreferences](tx, key)
		if err != nil || prefs.ID == "" {
			return err
		}
		if err := tx.remove("discord-link:" + prefs.ID); err != nil {
			return err
		}
		id := prefs.ID
		prefs.ID = ""
		if err := tx.put(key, prefs); err != nil {
			return err
		}
		return s.queueRole(tx, id)
	})
	return connect.NewResponse(&v1.UnlinkDiscordResponse{}), s.rpcError(ctx, err)
}

func (s *Service) queueRole(tx transaction, id string) error {
	if s.discord.token == "" {
		return nil
	}
	return enqueue(tx, "discord_role", "discord-role:"+id, "", id, s.now())
}

func (s *Service) syncDiscordRole(ctx context.Context, id string) error {
	if s.discord.token == "" || s.deps.SupporterRank == nil {
		return errDisabled
	}
	const appliedPrefix = "discord-managed:"
	var player, applied string
	err := s.db.update(ctx, "", func(tx transaction) error {
		var err error
		player, err = read[string](tx, "discord-link:"+id)
		if err != nil {
			return err
		}
		applied, err = read[string](tx, appliedPrefix+id)
		return err
	})
	if err != nil {
		return err
	}
	var want string
	if player != "" {
		rank, err := s.deps.SupporterRank(ctx, player)
		if err != nil {
			return err
		}
		want = s.discord.roles[rank]
	}
	if applied != "" && applied != want {
		if _, err := s.discord.role(ctx, id, applied, http.MethodDelete); err != nil {
			return err
		}
	}
	if want != "" {
		// Remember the role before sending the PUT so a crash after Discord
		// applied it cannot orphan the membership on an eventual unlink.
		if err := s.db.update(ctx, "discord", func(tx transaction) error { return tx.put(appliedPrefix+id, want) }); err != nil {
			return err
		}
		_, err := s.discord.role(ctx, id, want, http.MethodPut)
		return err
	}
	return s.db.update(ctx, "discord", func(tx transaction) error { return tx.remove(appliedPrefix + id) })
}

func (s *Service) PublishGrowthAnnouncement(ctx context.Context, req *connect.Request[v1.PublishGrowthAnnouncementRequest]) (*connect.Response[v1.PublishGrowthAnnouncementResponse], error) {
	if s.discord.webhook == "" {
		return nil, s.rpcError(ctx, errDisabled)
	}
	msg := req.Msg
	title, desc := strings.TrimSpace(msg.Title), strings.TrimSpace(msg.Description)
	if !label.MatchString(msg.IdempotencyKey) || title == "" || utf8.RuneCountInString(title) > 128 ||
		desc == "" || utf8.RuneCountInString(desc) > 1500 {
		return nil, s.rpcError(ctx, errInvalid)
	}
	switch msg.Kind {
	case v1.GrowthAnnouncementKind_GROWTH_ANNOUNCEMENT_KIND_HIGHLIGHT:
		title = "Highlight · " + title
	case v1.GrowthAnnouncementKind_GROWTH_ANNOUNCEMENT_KIND_SEASON:
		title = "New season · " + title
	default:
		return nil, s.rpcError(ctx, errInvalid)
	}
	a := announcement{title, desc}
	key := "announcement:" + msg.IdempotencyKey
	err := s.db.update(ctx, key, func(tx transaction) error {
		previous, err := read[announcement](tx, key)
		if err != nil {
			return err
		}
		if previous.Title != "" {
			if previous != a {
				return errConflict
			}
			return nil
		}
		if err := tx.put(key, a); err != nil {
			return err
		}
		return enqueue(tx, "announcement", key, "", a, s.now())
	})
	return connect.NewResponse(&v1.PublishGrowthAnnouncementResponse{}), s.rpcError(ctx, err)
}
