package social

import (
	"fmt"
	"os"
	"strings"
	"time"

	"go.yaml.in/yaml/v3"
)

// Config defines group limits, privacy filters, message budgets and guild progression.
type Config struct {
	PartySize             int            `yaml:"partySize"`
	SupporterPartySizes   map[string]int `yaml:"supporterPartySizes"`
	GuildSize             int            `yaml:"guildSize"`
	MaxFriends            int            `yaml:"maxFriends"`
	InviteTTL             time.Duration  `yaml:"inviteTTL"`
	EvidenceRetention     time.Duration  `yaml:"evidenceRetention"`
	MessageWindow         time.Duration  `yaml:"messageWindow"`
	MessageLimit          int            `yaml:"messageLimit"`
	RequestLimit          int            `yaml:"requestLimit"`
	GuildXPMinimumSeconds int64          `yaml:"guildXPMinimumSeconds"`
	GuildXPPerMatch       int64          `yaml:"guildXPPerMatch"`
	GuildXPPerWin         int64          `yaml:"guildXPPerWin"`
	GuildXPPerLevel       int64          `yaml:"guildXPPerLevel"`
	ReservedWords         []string       `yaml:"reservedWords"`
	Profanity             []string       `yaml:"profanity"`
}

// DefaultConfig returns the social defaults used when no overrides are supplied.
func DefaultConfig() Config {
	return Config{
		PartySize: 8, GuildSize: 100, MaxFriends: 200,
		SupporterPartySizes: map[string]int{"lantern": 12, "beacon": 16},
		InviteTTL:           5 * time.Minute, EvidenceRetention: 14 * 24 * time.Hour,
		MessageWindow: 10 * time.Second, MessageLimit: 6, RequestLimit: 10,
		GuildXPMinimumSeconds: 30, GuildXPPerMatch: 10, GuildXPPerWin: 5, GuildXPPerLevel: 500,
		ReservedWords: []string{"admin", "moderator", "nexus", "staff"},
	}
}

// ConfigFromEnv decodes a YAML or JSON object containing operator overrides.
func ConfigFromEnv() (Config, error) {
	cfg := DefaultConfig()
	if raw := os.Getenv("NEXUS_SOCIAL_CONFIG"); raw != "" {
		decoder := yaml.NewDecoder(strings.NewReader(raw))
		decoder.KnownFields(true)
		fallback := cfg.SupporterPartySizes
		cfg.SupporterPartySizes = nil
		if err := decoder.Decode(&cfg); err != nil {
			return Config{}, fmt.Errorf("invalid NEXUS_SOCIAL_CONFIG: %w", err)
		}
		if cfg.SupporterPartySizes == nil {
			cfg.SupporterPartySizes = fallback
		}
	}
	return cfg, cfg.validate()
}

func (c Config) validate() error {
	if c.PartySize < 1 || c.PartySize > 64 || c.GuildSize < 1 || c.GuildSize > 500 ||
		c.MaxFriends < 1 || c.MaxFriends > 500 || c.InviteTTL < time.Second ||
		c.EvidenceRetention < time.Minute || c.MessageWindow < time.Second ||
		c.MessageLimit < 1 || c.MessageLimit > 100 || c.RequestLimit < 1 || c.RequestLimit > 100 ||
		c.GuildXPMinimumSeconds < 15 || c.GuildXPPerMatch < 1 || c.GuildXPPerMatch > 100000 || c.GuildXPPerWin < 0 ||
		c.GuildXPPerWin > 100000 || c.GuildXPPerLevel < 1 {
		return fmt.Errorf("invalid social limits or durations")
	}
	for rank, size := range c.SupporterPartySizes {
		if rank == "" || size < 1 || size > 64 {
			return fmt.Errorf("invalid supporter party size for %q", rank)
		}
	}
	return nil
}
