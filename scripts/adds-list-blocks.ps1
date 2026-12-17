# Lists the active account locks and IP blocks of the ADDS login protection (read-only).
# Usage (Windows PowerShell 5.1, from the project folder):
#   .\scripts\adds-list-blocks.ps1                 # database addsdb
#   .\scripts\adds-list-blocks.ps1 --db addsdb_test
# Credentials come only from the DB_USER and DB_PASSWORD environment variables; nothing is printed or stored.

$db = 'addsdb'
for ($i = 0; $i -lt $args.Count; $i++) {
    switch ($args[$i]) {
        '--db' { $i++; $db = [string]$args[$i] }
        default { Write-Host "Unknown option: $($args[$i])"; Write-Host 'Usage: adds-list-blocks.ps1 [--db addsdb|addsdb_test]'; exit 2 }
    }
}
if ($db -ne 'addsdb' -and $db -ne 'addsdb_test') { Write-Host 'Only addsdb or addsdb_test.'; exit 2 }
if (-not $env:DB_USER -or -not $env:DB_PASSWORD) { Write-Host 'Set DB_USER and DB_PASSWORD first.'; exit 2 }

$sql = @'
\pset footer off
SELECT id, block_type AS type, value, source, reason,
       to_char(created_at, 'YYYY-MM-DD HH24:MI:SS') AS since,
       CASE WHEN expires_at IS NULL THEN 'until unblocked'
            ELSE to_char(justify_hours(expires_at - now()), 'FMDD"d" HH24:MI:SS') END AS time_left
FROM security_blocks
WHERE unblocked_at IS NULL AND (expires_at IS NULL OR expires_at > now())
ORDER BY created_at DESC, id DESC;
SELECT count(*) AS active_blocks FROM security_blocks
WHERE unblocked_at IS NULL AND (expires_at IS NULL OR expires_at > now());
'@

Write-Host "Active locks and blocks on database $db :"
$env:PGPASSWORD = $env:DB_PASSWORD
try {
    $sql | & psql -w -X -q -v ON_ERROR_STOP=1 -h localhost -U $env:DB_USER -d $db
    $code = $LASTEXITCODE
} finally {
    Remove-Item Env:PGPASSWORD -ErrorAction SilentlyContinue
}
exit $code
