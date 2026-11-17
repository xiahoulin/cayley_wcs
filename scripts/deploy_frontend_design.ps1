param([string]$Image = 'cayley_wcs-frontend:industrial-ui-20261115')
$ErrorActionPreference = 'Stop'
$wcsRoot = Split-Path $PSScriptRoot -Parent
Set-Location -LiteralPath $wcsRoot
$wcsBefore = @(docker inspect cayleywcs-frontend | ConvertFrom-Json)[0]
$wcsServicesBefore = @(docker inspect cayleywcs-backend cayleywcs-postgres cayleywcs-redis | ConvertFrom-Json)
if ($LASTEXITCODE -ne 0) { throw 'Cannot inspect existing WCS containers' }
$wcsPrivate = Join-Path $env:LOCALAPPDATA 'CayleyWCS/deploy/20261115-industrial-ui'
New-Item -ItemType Directory -Path $wcsPrivate -Force | Out-Null
$wcsOverride = Join-Path $wcsPrivate 'override.private.json'
@{services=@{frontend=@{image=$Image}}} | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath $wcsOverride -Encoding utf8
$wcsFiles = @($wcsBefore.Config.Labels.'com.docker.compose.project.config_files'.Split(',') | Where-Object { $_ -ne $wcsOverride })
$wcsArgs = @('compose')
foreach ($wcsFile in $wcsFiles) {
  if (-not (Test-Path -LiteralPath $wcsFile)) { throw "Missing current compose override: $wcsFile" }
  $wcsArgs += @('-f', $wcsFile)
}
$wcsArgs += @('-f',$wcsOverride,'--profile','full')
docker build --tag $Image frontend
if ($LASTEXITCODE -ne 0) { throw 'Frontend image build failed; current container remains running' }
& docker @wcsArgs up -d --no-deps --no-build frontend
if ($LASTEXITCODE -ne 0) { throw 'Frontend replacement failed' }
$wcsAfter = @(docker inspect cayleywcs-frontend | ConvertFrom-Json)[0]
$wcsServicesAfter = @(docker inspect cayleywcs-backend cayleywcs-postgres cayleywcs-redis | ConvertFrom-Json)
$wcsSameServices = (@($wcsServicesBefore | ForEach-Object { $_.Id }) -join ',') -eq (@($wcsServicesAfter | ForEach-Object { $_.Id }) -join ',')
$wcsSamePorts = ($wcsBefore.HostConfig.PortBindings | ConvertTo-Json -Compress -Depth 10) -eq ($wcsAfter.HostConfig.PortBindings | ConvertTo-Json -Compress -Depth 10)
$wcsBeforeEnv=@($wcsBefore.Config.Env | Where-Object {$_ -like 'CAYLEYWCS_*'} | Sort-Object)
$wcsAfterEnv=@($wcsAfter.Config.Env | Where-Object {$_ -like 'CAYLEYWCS_*'} | Sort-Object)
$wcsSameEnv=($wcsBeforeEnv -join '|') -eq ($wcsAfterEnv -join '|')
if (-not ($wcsSameServices -and $wcsSamePorts -and $wcsSameEnv)) { throw 'Deployment metadata differs from the existing WCS runtime' }
$wcsReceiptPath=Join-Path $wcsRoot 'docs/deployments/2026-11-15-industrial-ui-receipt.json'
$wcsInitialImage=$wcsBefore.Config.Image
if (Test-Path -LiteralPath $wcsReceiptPath) {
  $wcsPriorReceipt=Get-Content -LiteralPath $wcsReceiptPath -Raw | ConvertFrom-Json
  if ($wcsPriorReceipt.taskId -eq 'TASK-20261115-38A51339') { $wcsInitialImage=$wcsPriorReceipt.previousFrontendImage }
}
$wcsReceipt=[ordered]@{taskId='TASK-20261115-38A51339';frontendImage=$Image;previousFrontendImage=$wcsInitialImage;frontendStartedAt=$wcsAfter.State.StartedAt;frontendContainer=$wcsAfter.Id;frontendPortsPreserved=$wcsSamePorts;frontendEnvironmentPreserved=$wcsSameEnv;backendPostgresRedisPreserved=$wcsSameServices;databaseMigration=$false;databaseBackup=$false}
$wcsReceipt | ConvertTo-Json -Depth 8 | Set-Content -LiteralPath (Join-Path $wcsRoot 'docs/deployments/2026-11-15-industrial-ui-receipt.json') -Encoding utf8
$wcsReceipt | ConvertTo-Json -Depth 8
