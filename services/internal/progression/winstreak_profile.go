package progression

import (
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

func profileWinstreaks(tx transaction, id, seasonID string, games map[string]*v1.ProgressionGameStats) error {
	lifetime, err := loadAll[streakState](tx, streakKind(allTime, ""), id)
	if err != nil {
		return err
	}
	modes := make(map[string]*v1.ProgressionModeWinstreak)
	for _, state := range lifetime {
		stats := games[state.Game]
		if stats == nil {
			stats = &v1.ProgressionGameStats{GameType: state.Game, Lifetime: make(map[string]int64)}
			games[state.Game] = stats
		}
		if state.Mode == "" {
			stats.Lifetime[currentStreak], stats.Lifetime[bestStreak] = state.Current, state.Best
			continue
		}
		mode := &v1.ProgressionModeWinstreak{
			Mode: state.Mode, CurrentWinstreak: state.Current, BestWinstreak: state.Best,
		}
		modes[state.Game+":"+state.Mode] = mode
		stats.ModeWinstreaks = append(stats.ModeWinstreaks, mode)
	}
	if seasonID == "" {
		return nil
	}
	seasons, err := loadAll[streakState](tx, streakKind(seasonal, seasonID), id)
	if err != nil {
		return err
	}
	for _, state := range seasons {
		if state.Mode != "" {
			mode := modes[state.Game+":"+state.Mode]
			mode.SeasonCurrentWinstreak, mode.SeasonBestWinstreak = state.Current, state.Best
			continue
		}
		stats := games[state.Game]
		if stats.Season == nil {
			stats.Season = make(map[string]int64)
		}
		stats.Season[currentStreak], stats.Season[bestStreak] = state.Current, state.Best
	}
	return nil
}
