package economy

import (
	"context"
	"encoding/json"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

type holding struct {
	Slot    string
	Sources map[string]time.Time
}

type entitlement struct {
	RankID, SeasonID, SubscriptionID string
	Expires                          time.Time
}

type account struct {
	Coins, Gems    int64 `json:"-"`
	CreatorCode    string
	Items          map[string]holding
	Equipped       map[string]string
	Entitlements   map[string]entitlement
	GemDebt        int64
	CoinDebt       int64
	PremiumRewards map[string]premiumReward
	PassSeasons    map[string]bool
	StipendMonth   time.Time
	StipendGems    int64
	Pending        map[string]CheckoutOrder
}

func (a *account) prepare() {
	if a.PremiumRewards == nil {
		a.PremiumRewards = make(map[string]premiumReward)
	}
	if a.PassSeasons == nil {
		a.PassSeasons = make(map[string]bool)
	}
	if a.Pending == nil {
		a.Pending = make(map[string]CheckoutOrder)
	}
	if a.Items == nil {
		a.Items = make(map[string]holding)
	}
	if a.Equipped == nil {
		a.Equipped = make(map[string]string)
	}
	if a.Entitlements == nil {
		a.Entitlements = make(map[string]entitlement)
	}
}

type operation struct {
	Fingerprint string
	Receipt     json.RawMessage
}

type journalEntry struct {
	Player, Key, Actor, Reason string
	Coins, Gems                int64
	At                         time.Time
}

type purchase struct {
	*v1.EconomyPurchase
	CreatorCode      string
	CreatorBPS       int64
	CreatorPayout    int64
	PackGems         int64
	ClawedGems       int64
	GemRecovery      gemRecovery
	RecoveredGems    int64
	RevokedItems     map[string]string
	StipendGems      int64
	RankID, SeasonID string
	SubscriptionID   string
	ProviderPayment  string
	Expires          time.Time
}

type attribution struct {
	PurchaseID, Code, Currency string
	Gross, Refunded, Payout    int64
	At                         time.Time
}

type event struct {
	ID              int64
	Subject, Player string
}

type transaction interface {
	account(string) *account
	operation(string, string) (operation, error)
	saveOperation(string, string, operation) error
	journal(journalEntry) error
	earned(string, string, int64) (int64, error)
	claimMatch(string, time.Time) (bool, error)
	purchase(string, string) (*purchase, error)
	gemPurchases(string) ([]*purchase, error)
	savePurchase(*purchase) error
	rewardEntries(string, string) ([]journalEntry, error)
	paymentException(Payment, CheckoutOrder, string, time.Time) (bool, error)
	attribute(attribution) error
	emit(string, string) error
	schedule(string, time.Time) error
}

// Store persists accounts, audit journals, purchases and refresh events.
type Store interface {
	transact(context.Context, []string, func(transaction) error) error
	read(context.Context, string) (*account, error)
	readSupporters(context.Context, []string) (map[string]*account, error)
	history(context.Context, string, string, int) ([]*v1.EconomyPurchase, error)
	payouts(context.Context, time.Time, time.Time, string) ([]*v1.CreatorPayout, error)
	events(context.Context) ([]event, error)
	ack(context.Context, int64) error
	expired(context.Context, time.Time) ([]string, error)
	pruneMatchClaims(context.Context, time.Time) error
}
