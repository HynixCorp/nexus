package controlplane

import (
	"net/http"
	"strings"

	"connectrpc.com/connect"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
)

func (s *Service) mountHosting(mux *http.ServeMux, options connect.HandlerOption) {
	mux.Handle(nexusv1connect.NewHostingServiceHandler(s, options))
	mux.Handle(nexusv1connect.NewAgentHostingServiceHandler(s, options))
}

func hostingProcedureAllowed(claims platform.Claims, procedure string, message any) (bool, bool) {
	actor := claims.Role == "lobby" || claims.Role == "proxy" || claims.Role == "admin"
	request, hasID := message.(interface{ GetId() string })
	world := scopedPersistent(claims) && hasID && claims.Subject == "server:"+request.GetId()
	switch procedure {
	case nexusv1connect.HostingServiceGetHostingProcedure, nexusv1connect.HostingServiceGetHostingConsoleProcedure,
		nexusv1connect.HostingServiceRunHostingCommandProcedure:
		return actor || world, true
	case nexusv1connect.AgentHostingServiceGetHostingBootProcedure, nexusv1connect.AgentHostingServiceReportHostingBootProcedure:
		return world, true
	}
	if strings.HasPrefix(procedure, "/"+nexusv1connect.HostingServiceName+"/") {
		return actor, true
	}
	return false, false
}
