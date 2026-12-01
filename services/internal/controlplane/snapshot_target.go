package controlplane

import (
	"context"
	"slices"

	v1 "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
)

// snapshotTarget identifies the object store that holds a world's archives.
// It is recorded on the server at creation so that cleanup keeps addressing
// the original store after the deployment is pointed at another bucket.
type snapshotTarget struct {
	Endpoint string `json:"endpoint,omitempty"`
	Region   string `json:"region,omitempty"`
	Bucket   string `json:"bucket,omitempty"`
}

// snapshotPurgeFunc permanently removes every object version beneath prefix.
// It must be idempotent: the cleanup worker repeats it until it succeeds.
type snapshotPurgeFunc func(ctx context.Context, target snapshotTarget, prefix string) error

// overQuotaTag marks a server whose owner's plan no longer covers it.
const overQuotaTag = "over-quota"

func projectOverQuota(server *v1.Server, over bool) {
	server.Tags = slices.DeleteFunc(server.Tags, func(tag string) bool { return tag == overQuotaTag })
	if over {
		server.Tags = append(server.Tags, overQuotaTag)
	}
}
