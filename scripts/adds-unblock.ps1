# Lifts ADDS login-protection locks/blocks and restarts the failure counters. Never deletes attempt history:
# blocks get unblocked_at/unblocked_by = 'cli', and a row in login_counter_resets restarts the counters.
# Usage (Windows PowerShell 5.1, from the project folder; options can be combined):
#   .\scripts\adds-unblock.ps1 --email someone@example.com   # account lock + counters for that email
#   .\scripts\adds-unblock.ps1 --ip 203.0.113.7               # IP block + counters for that address
#   .\scripts\adds-unblock.ps1 --loopback                     # same as --ip 127.0.0.1 --ip ::1 (your own computer)
#   .\scripts\adds-unblock.ps1 --all                          # every active lock and block
#   add --db addsdb_test to work on the test database (default addsdb)
# Credentials come only from the DB_USER and DB_PASSWORD environment variables; nothing is printed or stored.

$db = 'addsdb'
$ips = New-Object System.Collections.Generic.List[string]
$emails = New-Object System.Collections.Generic.List[string]
$all = $false
function Show-Usage { Write-Host 'Usage: adds-unblock.ps1 (--all | --ip X | --email X | --loopback)... [--db addsdb|addsdb_test]' }
for ($i = 0; $i -lt $args.Count; $i++) {
    switch ($args[$i]) {
        '--db' { $i++; $db = [string]$args[$i] }
        '--all' { $all = $true }
        '--ip' { $i++; $ips.Add([string]$args[$i]) }
        '--email' { $i++; $emails.Add([string]$args[$i]) }
        '--loopback' { $ips.Add('127.0.0.1'); $ips.Add('::1') }
        default { Write-Host "Unknown option: $($args[$i])"; Show-Usage; exit 2 }
    }
}
if ($db -ne 'addsdb' -and $db -ne 'addsdb_test') { Write-Host 'Only addsdb or addsdb_test.'; exit 2 }
if (-not $all -and $ips.Count -eq 0 -and $emails.Count -eq 0) { Show-Usage; exit 2 }
if (-not $env:DB_USER -or -not $env:DB_PASSWORD) { Write-Host 'Set DB_USER and DB_PASSWORD first.'; exit 2 }
# Values reach SQL only through psql variables (:'name' quoting); they are also checked here first.
foreach ($ip in $ips) { if ($ip -notmatch '^[0-9A-Fa-f:.]{2,45}$') { Write-Host "Not an IP address: $ip"; exit 2 } }
foreach ($e in $emails) { if ($e -notmatch '^[^\s''"\\;]{1,254}$') { Write-Host "Not an email address: $e"; exit 2 } }

$active = "unblocked_at IS NULL AND (expires_at IS NULL OR expires_at > now())"
$sb = New-Object System.Text.StringBuilder
[void]$sb.AppendLine('\pset footer off')
[void]$sb.AppendLine('BEGIN;')
$vars = @()
$n = 0
if ($all) {
    [void]$sb.AppendLine("WITH u AS (UPDATE security_blocks SET unblocked_at = now(), unblocked_by = 'cli' WHERE $active RETURNING block_type, value),")
    [void]$sb.AppendLine("     r AS (INSERT INTO login_counter_resets (reset_type, value, reset_by) SELECT DISTINCT block_type, value, 'cli' FROM u RETURNING 1)")
    [void]$sb.AppendLine("SELECT 'all active' AS target, (SELECT count(*) FROM u) AS blocks_lifted, (SELECT count(*) FROM r) AS counters_reset;")
}
foreach ($ip in $ips) {
    $n++
    $vars += @('-v', "v$n=$ip")
    [void]$sb.AppendLine("WITH u AS (UPDATE security_blocks SET unblocked_at = now(), unblocked_by = 'cli' WHERE block_type = 'IP' AND value = host(:'v$n'::inet) AND $active RETURNING 1),")
    [void]$sb.AppendLine("     r AS (INSERT INTO login_counter_resets (reset_type, value, reset_by) VALUES ('IP', host(:'v$n'::inet), 'cli') RETURNING 1)")
    [void]$sb.AppendLine("SELECT 'ip ' || host(:'v$n'::inet) AS target, (SELECT count(*) FROM u) AS blocks_lifted, (SELECT count(*) FROM r) AS counters_reset;")
}
foreach ($e in $emails) {
    $n++
    $vars += @('-v', "v$n=$e")
    [void]$sb.AppendLine("WITH u AS (UPDATE security_blocks SET unblocked_at = now(), unblocked_by = 'cli' WHERE block_type = 'ACCOUNT' AND value = lower(btrim(:'v$n')) AND $active RETURNING 1),")
    [void]$sb.AppendLine("     r AS (INSERT INTO login_counter_resets (reset_type, value, reset_by) VALUES ('ACCOUNT', lower(btrim(:'v$n')), 'cli') RETURNING 1)")
    [void]$sb.AppendLine("SELECT 'email ' || lower(btrim(:'v$n')) AS target, (SELECT count(*) FROM u) AS blocks_lifted, (SELECT count(*) FROM r) AS counters_reset;")
}
[void]$sb.AppendLine('COMMIT;')

Write-Host "Unblocking on database $db :"
$env:PGPASSWORD = $env:DB_PASSWORD
try {
    $sb.ToString() | & psql -w -X -q -v ON_ERROR_STOP=1 -h localhost -U $env:DB_USER -d $db @vars
    $code = $LASTEXITCODE
} finally {
    Remove-Item Env:PGPASSWORD -ErrorAction SilentlyContinue
}
exit $code
