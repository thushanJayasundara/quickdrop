// Package migrations embeds the SQL schema into the binary, so the service can migrate
// its own database at startup and in tests. No extra files to ship.
package migrations

import "embed"

//go:embed *.sql
var FS embed.FS
