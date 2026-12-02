package growth

import (
	"crypto/rsa"
	"crypto/x509"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"net/netip"
	"net/url"
	"os"
	"regexp"
	"time"
)

var (
	label       = regexp.MustCompile(`^[a-z0-9][a-z0-9_-]{0,47}$`)
	namePattern = regexp.MustCompile(`^[A-Za-z0-9_]{1,16}$`)
	snowflake   = regexp.MustCompile(`^[1-9][0-9]{0,19}$`)
)

// VoteSite configures a registered server list and its accepted protocol credentials.
type VoteSite struct {
	ID, Service, DisplayName, URL string
	TokenEnv                      string
	LegacyCIDRs                   []string
	CooldownMinutes               int
	RewardCoins                   int64
	token                         []byte
	prefixes                      []netip.Prefix
}

// Config contains fixed rewards and integration settings.
type Config struct {
	DailyCoins             []int64
	VoteSites              []VoteSite
	VoteListen             string          `json:"-"`
	LegacyKey              *rsa.PrivateKey `json:"-"`
	VotePartyThreshold     int64
	VotePartyCoins         int64
	VoteMaxAgeMinutes      int
	VoteReminder           string
	VotePartyMessage       string
	ReferralGames          int32
	ReferralCoins          int64
	ReferralAccountDays    int
	ReferralRedeemDays     int
	ReferralExpiryDays     int
	ReferralMonthlyCap     int
	ReferralLifetimeCap    int
	ReferralDigestDays     int
	AnalyticsRetentionDays int
	DiscordEnabled         bool
	DiscordClientID        string
	DiscordWebhook         string `json:"-"`
	DiscordBotToken        string `json:"-"`
	DiscordGuild           string
	DiscordRoles           map[string]string
}

// DefaultConfig defines the standalone service defaults.
func DefaultConfig() Config {
	return Config{
		DailyCoins: []int64{10, 15, 20, 25, 30, 40, 60}, VotePartyThreshold: 50, VotePartyCoins: 25,
		VoteMaxAgeMinutes: 60, ReferralGames: 10, ReferralCoins: 100, ReferralAccountDays: 7,
		ReferralRedeemDays: 2, ReferralExpiryDays: 30, ReferralMonthlyCap: 5, ReferralLifetimeCap: 30, ReferralDigestDays: 30,
		AnalyticsRetentionDays: 120,
	}
}

// ConfigFromEnv reads NEXUS_GROWTH_CONFIG and resolves Secret-backed credentials.
func ConfigFromEnv() (Config, error) {
	cfg := DefaultConfig()
	if raw := os.Getenv("NEXUS_GROWTH_CONFIG"); raw != "" {
		if err := json.Unmarshal([]byte(raw), &cfg); err != nil {
			return cfg, fmt.Errorf("parse NEXUS_GROWTH_CONFIG: %w", err)
		}
	}
	cfg.VoteListen = os.Getenv("NEXUS_GROWTH_VOTE_LISTEN")
	cfg.DiscordWebhook = os.Getenv("NEXUS_GROWTH_DISCORD_WEBHOOK")
	cfg.DiscordBotToken = os.Getenv("NEXUS_GROWTH_DISCORD_BOT_TOKEN")
	if path := os.Getenv("NEXUS_GROWTH_V1_KEY_FILE"); path != "" {
		data, err := os.ReadFile(path)
		if err != nil {
			return cfg, err
		}
		defer clear(data)
		cfg.LegacyKey, err = parseLegacyKey(data)
		if err != nil {
			return cfg, err
		}
	}
	return cfg, cfg.validate()
}

func parseLegacyKey(data []byte) (*rsa.PrivateKey, error) {
	block, _ := pem.Decode(data)
	if block != nil {
		if key, err := x509.ParsePKCS1PrivateKey(block.Bytes); err == nil && key.Size() == 256 {
			return key, key.Validate()
		}
		if key, err := x509.ParsePKCS8PrivateKey(block.Bytes); err == nil {
			if rsaKey, ok := key.(*rsa.PrivateKey); ok && rsaKey.Size() == 256 {
				return rsaKey, rsaKey.Validate()
			}
		}
	}
	return nil, errors.New("Votifier v1 requires an RSA-2048 private key in PKCS#1 or PKCS#8 PEM")
}

func validHTTPS(raw string) bool {
	u, err := url.Parse(raw)
	return err == nil && u.Scheme == "https" && u.Hostname() != "" && u.User == nil
}

func (c *Config) validate() error {
	if c.AnalyticsRetentionDays < 60 || c.AnalyticsRetentionDays > 3660 {
		return errors.New("analyticsRetentionDays must be between 60 and 3660")
	}
	const maxCoins = 1_000_000
	if len(c.DailyCoins) == 0 || len(c.DailyCoins) > 31 {
		return errors.New("dailyCoins requires 1–31 reward tiers")
	}
	for i, amount := range c.DailyCoins {
		if amount <= 0 || amount > maxCoins || i > 0 && amount < c.DailyCoins[i-1] {
			return errors.New("dailyCoins requires positive, nondecreasing amounts up to 1000000")
		}
	}
	if c.VotePartyThreshold < 0 || c.VotePartyThreshold > 1000 || c.VotePartyCoins < 0 || c.VotePartyCoins > maxCoins ||
		c.VoteMaxAgeMinutes < 1 || c.VoteMaxAgeMinutes > int((24*time.Hour)/time.Minute) || (len(c.VoteReminder) > 512 || len(c.VotePartyMessage) > 512) {
		return errors.New("invalid vote party, reminder or maximum vote age")
	}
	ids, services := map[string]bool{}, map[string]bool{}
	for i := range c.VoteSites {
		site := &c.VoteSites[i]
		if !label.MatchString(site.ID) || ids[site.ID] || site.Service == "" || len(site.Service) > 96 ||
			services[site.Service] || site.DisplayName == "" || len(site.DisplayName) > 96 || !validHTTPS(site.URL) ||
			site.RewardCoins <= 0 || site.RewardCoins > maxCoins || site.CooldownMinutes < 60 || site.CooldownMinutes > 10080 {
			return fmt.Errorf("invalid vote site at index %d", i)
		}
		ids[site.ID], services[site.Service] = true, true
		if site.TokenEnv != "" {
			if len(os.Getenv(site.TokenEnv)) < 16 {
				return fmt.Errorf("vote site %s requires a token with at least 16 characters", site.ID)
			}
			site.token = []byte(os.Getenv(site.TokenEnv))
		}
		site.prefixes = nil
		for _, raw := range site.LegacyCIDRs {
			prefix, err := netip.ParsePrefix(raw)
			// V1 uses the TCP peer as its sender authentication.
			if err != nil || prefix.Bits() == 0 || prefix.Addr().Is4In6() || c.LegacyKey == nil {
				return fmt.Errorf("vote site %s requires a legacy key and specific sender CIDRs", site.ID)
			}
			site.prefixes = append(site.prefixes, prefix.Masked())
		}
		if len(site.token) == 0 && len(site.prefixes) == 0 {
			return fmt.Errorf("vote site %s requires a v2 token or v1 sender CIDR", site.ID)
		}
	}
	if c.VoteListen != "" && len(c.VoteSites) == 0 {
		return errors.New("the Votifier listener requires at least one vote site")
	}
	if c.ReferralGames < 0 || c.ReferralCoins < 0 || c.ReferralCoins > maxCoins ||
		c.ReferralGames > 0 && (c.ReferralCoins == 0 || c.ReferralRedeemDays < 1 || c.ReferralAccountDays <= c.ReferralRedeemDays ||
			c.ReferralExpiryDays <= c.ReferralRedeemDays || c.ReferralMonthlyCap < 1 || c.ReferralLifetimeCap < c.ReferralMonthlyCap ||
			c.ReferralDigestDays < 1 || c.ReferralDigestDays > 365) {
		return errors.New("invalid referral milestone, reward, age, expiry or caps")
	}
	if c.DiscordWebhook != "" {
		u, err := url.Parse(c.DiscordWebhook)
		if err != nil || !validHTTPS(c.DiscordWebhook) || u.Host != "discord.com" ||
			len(regexp.MustCompile(`^/api(?:/v[0-9]+)?/webhooks/[0-9]+/[A-Za-z0-9_.-]+$`).FindString(u.Path)) == 0 {
			return errors.New("Discord webhook must be an HTTPS discord.com webhook URL")
		}
	}
	if c.DiscordEnabled && !snowflake.MatchString(c.DiscordClientID) {
		return errors.New("Discord linking requires a Discord OAuth client ID")
	}
	if c.DiscordBotToken != "" || len(c.DiscordRoles) != 0 {
		if !c.DiscordEnabled || c.DiscordBotToken == "" || !snowflake.MatchString(c.DiscordGuild) || len(c.DiscordRoles) == 0 {
			return errors.New("Discord role sync requires linking, a guild, role mappings and a bot token")
		}
		for rank, role := range c.DiscordRoles {
			if !label.MatchString(rank) || !snowflake.MatchString(role) || role == c.DiscordGuild {
				return errors.New("invalid Discord rank or role")
			}
		}
	}
	return nil
}
