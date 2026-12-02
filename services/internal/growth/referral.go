package growth

import (
	"context"
	"crypto/rand"
	"encoding/base32"
	"errors"
	"strings"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

const pendingReferral = "referral-pending:"

var inviteAlphabet = base32.NewEncoding("23456789ABCDEFGHJKLMNPQRSTUVWXYZ").WithPadding(base32.NoPadding)

type referral struct {
	Referrer string
	Redeemed time.Time
	Rewarded bool
}

type referralCap struct {
	Lifetime, MonthCount int
	Month                string
}

func (s *Service) referralStatus(tx transaction, player string) (*v1.GetReferralCodeResponse, error) {
	state, err := read[referral](tx, "referral:"+player)
	if err != nil {
		return nil, err
	}
	key := "referral-code:" + player
	code, err := read[string](tx, key)
	if err != nil {
		return nil, err
	}
	if code == "" {
		var random [10]byte
		rand.Read(random[:])
		code = inviteAlphabet.EncodeToString(random[:])
		index := "referral-owner:" + code
		if existing, err := read[string](tx, index); err != nil || existing != "" {
			return nil, errors.Join(err, errConflict)
		}
		if err := tx.put(index, player); err != nil {
			return nil, err
		}
		if err := tx.put(key, code); err != nil {
			return nil, err
		}
	}
	return &v1.GetReferralCodeResponse{Code: code, Redeemed: state.Referrer != "", Rewarded: state.Rewarded,
		GamesRequired: s.config.ReferralGames}, nil
}

// GetReferralCode returns the player's permanent invite code and redemption status.
func (s *Service) GetReferralCode(ctx context.Context, _ *connect.Request[v1.GetReferralCodeRequest]) (*connect.Response[v1.GetReferralCodeResponse], error) {
	if s.config.ReferralGames == 0 {
		return nil, s.rpcError(ctx, errDisabled)
	}
	player := actor(ctx)
	var status *v1.GetReferralCodeResponse
	err := s.db.update(ctx, "referral", func(tx transaction) error {
		var err error
		status, err = s.referralStatus(tx, player)
		return err
	})
	return connect.NewResponse(status), s.rpcError(ctx, err)
}

// RedeemReferralCode binds a qualifying new account to one referrer.
func (s *Service) RedeemReferralCode(ctx context.Context, req *connect.Request[v1.RedeemReferralCodeRequest]) (*connect.Response[v1.RedeemReferralCodeResponse], error) {
	status, err := s.redeemReferral(ctx, actor(ctx), req.Msg.Code)
	return connect.NewResponse(&v1.RedeemReferralCodeResponse{Referral: status}), s.rpcError(ctx, err)
}

func (s *Service) redeemReferral(ctx context.Context, player, raw string) (*v1.GetReferralCodeResponse, error) {
	if s.config.ReferralGames == 0 || s.deps.Granter == nil || s.deps.Profile == nil || s.deps.ReferralRisk == nil || s.deps.GamesPlayed == nil {
		return nil, errDisabled
	}
	code := strings.ToUpper(strings.TrimSpace(raw))
	if _, err := inviteAlphabet.DecodeString(code); len(code) != 16 || err != nil {
		return nil, errInvalid
	}
	var referrer string
	var existing referral
	now := s.now().UTC()
	key := "referral:" + player
	err := s.db.update(ctx, "", func(tx transaction) error {
		var err error
		referrer, err = read[string](tx, "referral-owner:"+code)
		if err != nil {
			return err
		}
		existing, err = read[referral](tx, key)
		return err
	})
	if err != nil {
		return nil, err
	}
	if referrer == "" || referrer == player {
		return nil, errIneligible
	}
	if existing.Referrer == "" {
		if err := s.checkReferral(ctx, referrer, player, now); err != nil {
			return nil, err
		}
	} else if existing.Referrer != referrer {
		return nil, errConflict
	}
	var status *v1.GetReferralCodeResponse
	err = s.db.update(ctx, "referral", func(tx transaction) error {
		owner, err := read[string](tx, "referral-owner:"+code)
		if err != nil {
			return err
		}
		if owner != referrer {
			return errIneligible
		}
		current, err := read[referral](tx, key)
		if err != nil {
			return err
		}
		if current.Referrer != "" && current.Referrer != referrer {
			return errConflict
		}
		if current.Referrer == "" {
			current = referral{Referrer: referrer, Redeemed: now}
			if err := tx.put(key, current); err != nil {
				return err
			}
			if err := tx.put(pendingReferral+player, true); err != nil {
				return err
			}
		}
		status, err = s.referralStatus(tx, player)
		return err
	})
	return status, err
}

func (s *Service) checkReferral(ctx context.Context, referrer, referee string, now time.Time) error {
	old, err := s.deps.Profile(ctx, referrer)
	if err != nil {
		return err
	}
	newer, err := s.deps.Profile(ctx, referee)
	if err != nil {
		return err
	}
	if old.GetFirstSeen() == nil || newer.GetFirstSeen() == nil || newer.GetFirstSeen().AsTime().After(now) ||
		old.GetFirstSeen().AsTime().After(now.AddDate(0, 0, -s.config.ReferralAccountDays)) ||
		newer.GetFirstSeen().AsTime().Before(now.AddDate(0, 0, -s.config.ReferralRedeemDays)) {
		return errIneligible
	}
	games, err := s.deps.GamesPlayed(ctx, referee)
	if err != nil {
		return err
	}
	if games >= int64(s.config.ReferralGames) {
		return errIneligible
	}
	observed, shared, err := s.deps.ReferralRisk(ctx, referrer, referee, now.AddDate(0, 0, -s.config.ReferralDigestDays))
	if err != nil {
		return err
	}
	if !observed || shared {
		return errIneligible
	}
	return nil
}

func (s *Service) finishReferral(ctx context.Context, player string) error {
	now := s.now().UTC()
	key := "referral:" + player
	var state referral
	err := s.db.update(ctx, "", func(tx transaction) error {
		var err error
		state, err = read[referral](tx, key)
		return err
	})
	if err != nil || state.Referrer == "" || state.Rewarded {
		return err
	}
	if !now.Before(state.Redeemed.AddDate(0, 0, s.config.ReferralExpiryDays)) {
		return s.db.update(ctx, "referral", func(tx transaction) error {
			current, err := read[referral](tx, key)
			if err != nil || current != state {
				return err
			}
			return tx.remove(pendingReferral + player)
		})
	}
	games, err := s.deps.GamesPlayed(ctx, player)
	if err != nil || games < int64(s.config.ReferralGames) {
		return err
	}
	observed, shared, err := s.deps.ReferralRisk(ctx, state.Referrer, player, now.AddDate(0, 0, -s.config.ReferralDigestDays))
	if err != nil || !observed || shared {
		return err
	}
	return s.db.update(ctx, "referral", func(tx transaction) error {
		current, err := read[referral](tx, key)
		if err != nil || current != state {
			return err
		}
		capKey := "referral-cap:" + current.Referrer
		cap, err := read[referralCap](tx, capKey)
		if err != nil {
			return err
		}
		if month := now.UTC().Format("2006-01"); cap.Month != month {
			cap.Month, cap.MonthCount = month, 0
		}
		if cap.Lifetime >= s.config.ReferralLifetimeCap {
			return tx.remove(pendingReferral + player)
		}
		if cap.MonthCount >= s.config.ReferralMonthlyCap {
			return nil
		}
		current.Rewarded, cap.MonthCount, cap.Lifetime = true, cap.MonthCount+1, cap.Lifetime+1
		if err := tx.put(key, current); err != nil {
			return err
		}
		if err := tx.put(capKey, cap); err != nil {
			return err
		}
		if err := s.grant(tx, "referral", key+":new", player, s.config.ReferralCoins, now); err != nil {
			return err
		}
		if err := s.grant(tx, "referral", key+":invite", current.Referrer, s.config.ReferralCoins, now); err != nil {
			return err
		}
		if err := tx.record(event{ID: key, Kind: "referral", Player: player, At: now}); err != nil {
			return err
		}
		return tx.remove(pendingReferral + player)
	})
}
