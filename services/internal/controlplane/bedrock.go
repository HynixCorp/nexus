package controlplane

import (
	"slices"
	"strings"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform/bedrock"
	"github.com/google/uuid"
)

func allowsBedrock(mode string, template, fleet map[string]string) bool {
	if allowed, ok := fleet["bedrock.allowed"]; ok {
		return allowed == "true"
	}
	if allowed, ok := template["bedrock.allowed"]; ok {
		return allowed == "true"
	}
	return mode != "ranked" && !strings.HasSuffix(mode, "-ranked")
}

func (s *Service) hasBedrockPlayer(roster []*v1.PlayerRef) bool {
	locations, _ := s.bus.(interface{ BedrockPlayer(string) bool })
	return slices.ContainsFunc(roster, func(player *v1.PlayerRef) bool {
		id, err := uuid.Parse(player.GetUuid())
		return err == nil && (bedrock.UnlinkedID(id) || locations != nil && locations.BedrockPlayer(id.String()))
	})
}
