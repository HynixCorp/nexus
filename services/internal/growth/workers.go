package growth

import (
	"context"
	"encoding/json"
	"errors"
	"strings"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/economy"
	"github.com/prometheus/client_golang/prometheus"
	"golang.org/x/sync/errgroup"
	"google.golang.org/protobuf/proto"
)

var (
	deliveries = prometheus.NewCounterVec(prometheus.CounterOpts{
		Name: "nexus_growth_delivery_total", Help: "Growth outbox delivery attempts.",
	}, []string{"kind", "result"})
	activePlayers = prometheus.NewGaugeVec(prometheus.GaugeOpts{
		Name: "nexus_growth_active_players", Help: "Unique network players in trailing UTC-day windows.",
	}, []string{"window"})
	dailyActions = prometheus.NewGaugeVec(prometheus.GaugeOpts{
		Name: "nexus_growth_daily_actions", Help: "Growth activity recorded so far today UTC.",
	}, []string{"action"})
	revenueMinor = prometheus.NewGaugeVec(prometheus.GaugeOpts{
		Name: "nexus_growth_daily_revenue_minor", Help: "Current UTC-day confirmed net revenue in currency minor units.",
	}, []string{"currency"})
)

func init() { prometheus.MustRegister(deliveries, activePlayers, dailyActions, revenueMinor) }

type published struct {
	Subject string
	Data    []byte
}

func pause(ctx context.Context, delay time.Duration) bool {
	timer := time.NewTimer(delay)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-timer.C:
		return true
	}
}

// RunWorker delivers pending rewards and events, and reconciles projections.
func (s *Service) RunWorker(ctx context.Context) error {
	group, ctx := errgroup.WithContext(ctx)
	group.Go(func() error {
		for ctx.Err() == nil {
			if !s.deliver(ctx) && !pause(ctx, 250*time.Millisecond) {
				break
			}
		}
		return nil
	})
	group.Go(func() error {
		s.sweep(ctx, presenceKey, func(ctx context.Context, key string) error { return s.expirePresence(ctx, key) }, 30*time.Second)
		return nil
	})
	group.Go(func() error {
		for ctx.Err() == nil {
			attempt, cancel := context.WithTimeout(ctx, 2*time.Minute)
			if err := s.purgeAnalytics(attempt); err != nil && ctx.Err() == nil {
				s.log.WarnContext(ctx, "growth analytics purge will retry", "error", err)
			}
			cancel()
			if !pause(ctx, time.Hour) {
				break
			}
		}
		return nil
	})
	if s.config.ReferralGames > 0 && s.deps.GamesPlayed != nil && s.deps.ReferralRisk != nil && s.deps.Granter != nil {
		group.Go(func() error {
			s.sweep(ctx, pendingReferral, func(ctx context.Context, key string) error {
				return s.finishReferral(ctx, strings.TrimPrefix(key, pendingReferral))
			}, time.Minute)
			return nil
		})
	}
	if s.discord.token != "" {
		for _, prefix := range []string{"discord-link:", "discord-managed:"} {
			group.Go(func() error {
				s.sweep(ctx, prefix, func(ctx context.Context, key string) error {
					return s.db.update(ctx, "discord", func(tx transaction) error {
						return s.queueRole(tx, strings.TrimPrefix(key, prefix))
					})
				}, 10*time.Minute)
				return nil
			})
		}
	}
	group.Go(func() error {
		defer func() { activePlayers.Reset(); dailyActions.Reset(); revenueMinor.Reset() }()
		for ctx.Err() == nil {
			attempt, cancel := context.WithTimeout(ctx, 10*time.Second)
			if err := s.refreshMetrics(attempt); err != nil && ctx.Err() == nil {
				s.log.WarnContext(ctx, "growth metrics refresh failed", "error", err)
			}
			cancel()
			if !pause(ctx, time.Minute) {
				break
			}
		}
		return nil
	})
	return group.Wait()
}

func (s *Service) sweep(ctx context.Context, prefix string, fn func(context.Context, string) error, interval time.Duration) {
	for ctx.Err() == nil {
		var cursor string
		for ctx.Err() == nil {
			call, cancel := context.WithTimeout(ctx, 5*time.Second)
			keys, err := s.db.keys(call, prefix, cursor, 128)
			cancel()
			if err != nil || len(keys) == 0 {
				break
			}
			for _, key := range keys {
				call, cancel := context.WithTimeout(ctx, 5*time.Second)
				if err := fn(call, key); err != nil && ctx.Err() == nil {
					s.log.WarnContext(ctx, "growth reconciliation will retry", "group", prefix, "error", err)
				}
				cancel()
			}
			cursor = keys[len(keys)-1]
		}
		if !pause(ctx, interval) {
			break
		}
	}
}

func (s *Service) deliver(ctx context.Context) bool {
	attempt, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	j, err := s.db.take(attempt, s.now())
	if err != nil || j == nil {
		return false
	}
	err = s.dispatch(attempt, *j)
	status := "success"
	var retry time.Time
	if err != nil {
		status = "error"
		retry = s.now().Add((1 << min(j.Attempts, 10)) * time.Second)
		s.log.WarnContext(ctx, "growth delivery will retry", "kind", j.Kind, "attempts", j.Attempts, "error", err)
	}
	deliveries.WithLabelValues(j.Kind, status).Inc()
	ack, stop := context.WithTimeout(ctx, 2*time.Second)
	defer stop()
	if err := s.db.finish(ack, *j, retry); err != nil && ctx.Err() == nil {
		s.log.WarnContext(ctx, "could not finish growth delivery", "kind", j.Kind, "error", err)
	}
	return true
}

func (s *Service) dispatch(ctx context.Context, j job) error {
	switch j.Kind {
	case "reward":
		if s.deps.Granter == nil {
			return errDisabled
		}
		var reward economy.GrantRequest
		if err := json.Unmarshal(j.Payload, &reward); err != nil {
			return err
		}
		return s.deps.Granter.Grant(ctx, reward)
	case "nats":
		var publication published
		if err := json.Unmarshal(j.Payload, &publication); err != nil {
			return err
		}
		if s.deps.Publish == nil {
			return errDisabled
		}
		if publication.Subject == reminderSubject {
			var reminder v1.GrowthVoteEvent
			if err := proto.Unmarshal(publication.Data, &reminder); err != nil {
				return err
			}
			if date(s.now()) != date(reminder.At.AsTime()) {
				return nil
			}
			if s.deps.Online == nil || !s.deps.Online(j.Player) {
				if s.now().Sub(reminder.At.AsTime()) < 30*time.Second {
					return errors.New("player presence is not synchronized")
				}
				return nil
			}
			text, err := proto.Marshal(&v1.PlayerMessageEvent{PlayerUuids: []string{j.Player}, Minimessage: s.config.VoteReminder})
			if err != nil {
				return err
			}
			if err := s.deps.Publish(ctx, "nexus.player.message", text); err != nil {
				return err
			}
		}
		return s.deps.Publish(ctx, publication.Subject, publication.Data)
	case "announcement":
		var a announcement
		if err := json.Unmarshal(j.Payload, &a); err != nil {
			return err
		}
		return s.discord.announce(ctx, a)
	case "discord_role":
		var discordID string
		if err := json.Unmarshal(j.Payload, &discordID); err != nil {
			return err
		}
		return s.syncDiscordRole(ctx, discordID)
	case "economy":
		var fact event
		if err := json.Unmarshal(j.Payload, &fact); err != nil {
			return err
		}
		return s.recordEconomy(ctx, fact, j.ID)
	case "shoutout":
		return s.shoutout(ctx, j)
	default:
		return errors.New("unknown growth outbox job")
	}
}

func (s *Service) refreshMetrics(ctx context.Context) error {
	today := day(s.now())
	r, err := s.db.report(ctx, today, today.AddDate(0, 0, 1), today)
	if err != nil {
		return err
	}
	d := r.days[0]
	activePlayers.WithLabelValues("1d").Set(float64(d.Dau))
	activePlayers.WithLabelValues("7d").Set(float64(d.Wau))
	activePlayers.WithLabelValues("30d").Set(float64(d.Mau))
	dailyActions.WithLabelValues("votes").Set(float64(d.Votes))
	dailyActions.WithLabelValues("referrals").Set(float64(d.Referrals))
	dailyActions.WithLabelValues("checkout_players").Set(float64(d.CheckoutPlayers))
	dailyActions.WithLabelValues("paying_players").Set(float64(d.PayingPlayers))
	dailyActions.WithLabelValues("game_join_players").Set(float64(d.GameJoinPlayers))
	currencies := make(map[string]int64)
	for _, line := range r.revenue {
		currencies[line.Currency] += line.GrossMinor - line.RefundedMinor
	}
	revenueMinor.Reset()
	for currency, net := range currencies {
		revenueMinor.WithLabelValues(currency).Set(float64(net))
	}
	return nil
}
