package nexusctl

import (
	"fmt"
	"io"
	"slices"
	"strconv"
	"strings"
	"text/tabwriter"
	"time"
	"unicode"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
)

func printResponse(out io.Writer, format string, message proto.Message) error {
	if format == "json" {
		data, err := (protojson.MarshalOptions{Indent: "  "}).Marshal(message)
		if err != nil {
			return err
		}
		_, err = fmt.Fprintln(out, string(data))
		return err
	}

	table := tabwriter.NewWriter(out, 0, 4, 2, ' ', 0)
	var writeErr error
	row := func(cells ...string) {
		if writeErr == nil {
			for i := range cells {
				cells[i] = strings.Map(func(r rune) rune {
					if unicode.IsControl(r) {
						return ' '
					}
					return r
				}, cells[i])
			}
			_, writeErr = fmt.Fprintln(table, strings.Join(cells, "\t"))
		}
	}
	serverRows := func(servers ...*v1.Server) {
		row("ID", "NAME", "GAME", "PHASE", "PLAYERS", "HOSTNAMES")
		for _, s := range servers {
			if s != nil {
				phase := strings.TrimPrefix(s.Phase.String(), "SERVER_PHASE_")
				if slices.Contains(s.Tags, "retiring") {
					phase += " (retiring)"
				}
				row(s.Id, s.DisplayName, s.GameType, phase,
					fmt.Sprintf("%d/%d", s.OnlinePlayers, s.MaxPlayers), strings.Join(s.Hostnames, ", "))
			}
		}
	}
	profileRows := func(p *v1.PlayerProfile) {
		row("UUID", "NAME", "PLAN", "ROLES", "LAST SEEN")
		if p != nil {
			row(p.Uuid, p.Name, p.Plan, roleList(p.Roles), timestamp(p.LastSeen))
		}
	}
	switch value := message.(type) {
	case *v1.GetGrowthAnalyticsResponse:
		row("DAY (UTC)", "DAU", "WAU", "MAU", "NEW", "CHECKOUTS", "PAYERS", "VOTES", "REFERRALS")
		for _, d := range value.Days {
			row(d.Day, growthNumber(d.Dau), growthNumber(d.Wau), growthNumber(d.Mau), growthNumber(d.FirstSeen),
				growthNumber(d.CheckoutPlayers), growthNumber(d.PayingPlayers), growthNumber(d.Votes), growthNumber(d.Referrals))
		}
		if len(value.Revenue) > 0 {
			row("")
			row("DAY (UTC)", "PRODUCT", "CURRENCY", "GROSS MINOR", "REFUNDED MINOR", "PURCHASES")
			for _, r := range value.Revenue {
				row(r.Day, r.ProductId, r.Currency, growthNumber(r.GrossMinor), growthNumber(r.RefundedMinor), growthNumber(r.PurchaseCount))
			}
		}
	case *v1.PublishGrowthAnnouncementResponse:
		row("Announcement queued")
	case *v1.DeleteGrowthPlayerDataResponse:
		row("Deleted growth data for", value.PlayerUuid)
	case *v1.GetProfileResponse:
		profileRows(value.Profile)
	case *v1.SetPlayerRolesResponse:
		profileRows(value.Profile)
	case *v1.ListStaffResponse:
		row("UUID", "NAME", "ROLES", "LAST SEEN", "CHANGED", "CHANGED BY")
		for _, m := range value.Staff {
			row(m.Uuid, m.Name, roleList(m.Roles), timestamp(m.LastSeen), timestamp(m.UpdatedAt), m.UpdatedBy)
		}
	case *v1.ListServersResponse:
		serverRows(value.Servers...)
		if value.NextPageToken != "" {
			row("Next page token: " + value.NextPageToken)
		}
	case *v1.GetServerResponse:
		serverRows(value.Server)
	case *v1.CreateServerResponse:
		serverRows(value.Server)
	case *v1.StartServerResponse:
		serverRows(value.Server)
	case *v1.StopServerResponse:
		serverRows(value.Server)
	case *v1.DeleteServerResponse:
		row("Deleted")
	case *v1.ResolveHostResponse:
		if value.Server != nil {
			serverRows(value.Server)
		}
		row("WAKING", "ETA (SECONDS)", "DENY REASON")
		row(strconv.FormatBool(value.Waking), number(value.EstimatedReadySeconds), value.DenyReason)
	case *v1.ListTemplatesResponse:
		row("ID", "NAME", "GAME", "PLAYERS", "PLAYER CREATABLE", "PLAN")
		for _, t := range value.Templates {
			row(t.Id, t.DisplayName, t.GameType, number(t.DefaultMaxPlayers), strconv.FormatBool(t.PlayerCreatable), t.RequiredPlan)
		}
	case *v1.GetQueuesResponse:
		row("GAME", "MODE", "QUEUED", "IN GAME", "OPEN SERVERS")
		for _, q := range value.Queues {
			row(q.GameType, q.Mode, number(q.PlayersQueued), number(q.PlayersInGame), number(q.OpenServers))
		}
	default:
		if !economyRows(message, row) && !progressionRows(message, row) && !tournamentRows(message, row) {
			return fmt.Errorf("no table output for %T", message)
		}
	}
	if writeErr != nil {
		return writeErr
	}
	return table.Flush()
}

func number(n int32) string { return strconv.FormatInt(int64(n), 10) }

func roleList(roles []string) string {
	if len(roles) == 0 {
		return "-"
	}
	return strings.Join(roles, ",")
}

func timestamp(at *timestamppb.Timestamp) string {
	if at == nil {
		return "-"
	}
	return at.AsTime().UTC().Format(time.RFC3339)
}
