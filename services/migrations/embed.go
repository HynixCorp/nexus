// Package migrations embeds the control-plane PostgreSQL schema.
package migrations

import "embed"

// Files holds the migrations applied by the control plane at startup.
//
//go:embed *.sql
var Files embed.FS
