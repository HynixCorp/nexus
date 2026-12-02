#!/usr/bin/env bash
# Local, disposable physical-backup drill. Requires the PostgreSQL server/client
# tools of a compatible major version and a built nexusctl on PATH.
set -euo pipefail
repo=$(cd "$(dirname "$0")/../.." && pwd)
for command in initdb pg_ctl pg_basebackup psql nexusctl; do command -v "$command" >/dev/null; done
work=$(mktemp -d /tmp/nexus-pitr.XXXXXXXX)
cleanup() {
  for node in restored source; do
    if [[ -f "$work/$node/postmaster.pid" ]]; then pg_ctl -s -w -D "$work/$node" stop -m fast; fi
  done
  rm -rf -- "$work"
}
trap cleanup EXIT
cd "$work"
mkdir wal
initdb -D source -U drill -A trust >init.log
# Both instances listen only in the private temporary socket directory.
export PGHOST="$work" PGPORT=54321 PGDATABASE=postgres PGUSER=drill
pg_ctl -w -D source -l source.log -o "-c listen_addresses='' -k $work -p 54321 -c archive_mode=on -c archive_command='cp %p $work/wal/%f'" start
sed '/-- +goose Down/,$d' "$repo/services/internal/economy/migrations/00001_economy.sql" | psql -Xq -v ON_ERROR_STOP=1
psql -Xq -v ON_ERROR_STOP=1 <<'SQL'
BEGIN;
INSERT INTO economy_accounts (player_uuid,coins) VALUES ('00000000-0000-0000-0000-000000000001',13);
INSERT INTO economy_journal(player_uuid,operation_key,actor,reason,coins,gems,at)
SELECT player_uuid,'before','drill','base backup',coins,gems,now() FROM economy_accounts;
COMMIT;
SQL
pg_basebackup -D restored -X none -c fast
psql -Xq -v ON_ERROR_STOP=1 <<'SQL'
BEGIN;
UPDATE economy_accounts SET coins=15;
INSERT INTO economy_journal(player_uuid,operation_key,actor,reason,coins,gems,at)
SELECT player_uuid,'during','drill','archived WAL',2,0,now() FROM economy_accounts;
COMMIT;
SQL
target=$(psql -XAtc 'SELECT clock_timestamp()')
psql -Xq -v ON_ERROR_STOP=1 -c 'UPDATE economy_accounts SET coins=999'
# Wait for the switched segment to reach the archive before starting recovery.
segment=$(psql -XAtc 'SELECT pg_walfile_name(pg_current_wal_insert_lsn())')
psql -XAtc 'SELECT pg_switch_wal()'
for ((i=0; i<60; i++)); do [[ -f "wal/$segment" ]] && break; sleep 1; done
[[ -f "wal/$segment" ]]
cat >>restored/postgresql.auto.conf <<SETTINGS
restore_command = 'cp $work/wal/%f %p'
recovery_target_time = '$target'
recovery_target_action = 'promote'
SETTINGS
touch restored/recovery.signal
pg_ctl -w -D restored -l restored.log -o "-c listen_addresses='' -k $work -p 54322 -c archive_mode=off" start
export PGPORT=54322
for ((i=0; i<60; i++)); do [[ "$(psql -XAtc 'SELECT pg_is_in_recovery()')" == f ]] && break; sleep 1; done
[[ "$(psql -XAtc 'SELECT NOT pg_is_in_recovery() AND coins=15 FROM economy_accounts')" == t ]]
export NEXUS_DATABASE_URL="host=$work port=54322 user=drill dbname=postgres"
nexusctl economy verify-ledger
export NEXUS_DATABASE_URL="host=$work port=54321 user=drill dbname=postgres"
if nexusctl economy verify-ledger >source-check.log 2>&1; then echo "Verification accepted the damaged source" >&2; exit 1; fi
grep -q 'ledger mismatch: 1 wallet(s)' source-check.log
echo "PITR at $target recovered 15 coins and excluded the later mismatch."
