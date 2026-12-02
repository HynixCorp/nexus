package main

import (
	"net/http"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	cp "github.com/HynixCorp/nexus/services/internal/controlplane"
)

func (ext extensions) staffHandler() (string, http.Handler) {
	audits := map[v1.StaffAuditSource]cp.StaffAuditReader{
		v1.StaffAuditSource_STAFF_AUDIT_SOURCE_MODERATION: ext.moderation.StaffAudit,
	}
	if ext.progression != nil {
		audits[v1.StaffAuditSource_STAFF_AUDIT_SOURCE_RANKED_REVIEWS] = ext.progression.StaffAudit
	}
	if ext.tournaments != nil {
		audits[v1.StaffAuditSource_STAFF_AUDIT_SOURCE_TOURNAMENTS] = ext.tournaments.StaffAudit
	}
	return ext.service.StaffHandler(ext.staffHelperMute, audits)
}
