# Get a Threads long-lived access token and save it to .env
# Run from the kd80 folder:  .\threads_token.ps1
# The App secret and tokens are never printed. .env is excluded from git.

$ErrorActionPreference = "Stop"
$envPath = Join-Path $PSScriptRoot ".env"

$appId  = (Read-Host "1. Threads App ID").Trim()
$secret = (Read-Host "2. Threads App secret").Trim()
$redir  = (Read-Host "3. Redirect URI (must match the one registered, e.g. https://localhost/)").Trim()

$encRedir = [uri]::EscapeDataString($redir)
$authUrl  = "https://threads.com/oauth/authorize?client_id=" + $appId + "&redirect_uri=" + $encRedir + "&scope=threads_basic,threads_content_publish,threads_manage_replies,threads_read_replies&response_type=code"

Write-Host ""
Write-Host "4. Open this URL in your browser, log in and click Allow:"
Write-Host $authUrl
Write-Host ""
Write-Host "After you allow, the browser address bar shows ...?code=XXXX . Copy the text after code= (before #_)."
$raw = Read-Host "5. Paste the code (or the whole address)"

if ($raw -match "code=([^&#]+)") { $code = $Matches[1] } else { $code = $raw.Trim() }

# Step A: short-lived token
$json = & curl.exe -s -X POST "https://graph.threads.com/oauth/access_token" -F ("client_id=" + $appId) -F ("client_secret=" + $secret) -F "grant_type=authorization_code" -F ("redirect_uri=" + $redir) -F ("code=" + $code)
try { $res = $json | ConvertFrom-Json } catch { throw "Could not read the response (token not saved)." }
if (-not $res.access_token) { throw "Short-lived token request failed (token not saved). Response: $json" }

# Step B: exchange for a long-lived token (valid 60 days)
$longUrl = "https://graph.threads.com/access_token?grant_type=th_exchange_token&client_secret=" + [uri]::EscapeDataString($secret) + "&access_token=" + [uri]::EscapeDataString($res.access_token)
$longJson = & curl.exe -s $longUrl
try { $long = $longJson | ConvertFrom-Json } catch { throw "Could not read the long-lived token response (token not saved)." }
if (-not $long.access_token) { throw "Long-lived token exchange failed (token not saved)." }

# Save to .env (replace old THREADS_ lines, keep everything else)
$lines = @()
if (Test-Path $envPath) { $lines = @(Get-Content $envPath | Where-Object { $_ -notmatch "^THREADS_(USER_ID|TOKEN)=" }) }
$lines += ("THREADS_USER_ID=" + $res.user_id)
$lines += ("THREADS_TOKEN=" + $long.access_token)
Set-Content -Path $envPath -Value $lines -Encoding ascii

Write-Host ""
Write-Host ("Done. Saved THREADS_USER_ID (" + $res.user_id + ") and THREADS_TOKEN to .env (token not shown).")
Write-Host "Next: docker compose --profile auto up -d --build scheduler"
