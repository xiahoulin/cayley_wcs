param([string]$Image='cayley_wcs-frontend:local-program-directory-20261116')
$ErrorActionPreference='Stop'
$wcsRoot=Split-Path $PSScriptRoot -Parent
Set-Location -LiteralPath $wcsRoot
$wcsFront=@(docker inspect cayleywcs-frontend|ConvertFrom-Json)[0]
$wcsProtected=@(docker inspect cayleywcs-backend cayleywcs-postgres cayleywcs-redis|ConvertFrom-Json)
if($LASTEXITCODE -ne 0){throw 'Cannot inspect current WCS containers'}
$wcsPrivate=Join-Path $env:LOCALAPPDATA 'CayleyWCS/deploy/20261116-local-program-directory'
New-Item -ItemType Directory -Path $wcsPrivate -Force|Out-Null
$wcsFront|ConvertTo-Json -Depth 30|Set-Content -LiteralPath (Join-Path $wcsPrivate 'frontend-before.private.json') -Encoding utf8
$wcsOverride=Join-Path $wcsPrivate 'override.private.json'
@{services=@{frontend=@{image=$Image}}}|ConvertTo-Json -Depth 6|Set-Content -LiteralPath $wcsOverride -Encoding utf8
$wcsArgs=@('compose','-p',$wcsFront.Config.Labels.'com.docker.compose.project')
foreach($wcsFile in @($wcsFront.Config.Labels.'com.docker.compose.project.config_files'.Split(',')|Where-Object {$_ -ne $wcsOverride})) {
    if(-not(Test-Path -LiteralPath $wcsFile)){throw "Missing Compose file: $wcsFile"}
    $wcsArgs+=@('-f',$wcsFile)
}
$wcsArgs+=@('-f',$wcsOverride,'--profile','full')
docker build --tag $Image frontend
if($LASTEXITCODE -ne 0){throw 'Frontend image build failed'}
& docker @wcsArgs up -d --no-deps --no-build frontend
if($LASTEXITCODE -ne 0){throw 'Frontend replacement failed'}
$wcsAfter=@(docker inspect cayleywcs-frontend|ConvertFrom-Json)[0]
$wcsProtectedAfter=@(docker inspect cayleywcs-backend cayleywcs-postgres cayleywcs-redis|ConvertFrom-Json)
$wcsServicesSame=(@($wcsProtected|ForEach-Object {$_.Id}) -join ',') -eq (@($wcsProtectedAfter|ForEach-Object {$_.Id}) -join ',')
$wcsPortsSame=($wcsFront.HostConfig.PortBindings|ConvertTo-Json -Depth 10 -Compress) -eq ($wcsAfter.HostConfig.PortBindings|ConvertTo-Json -Depth 10 -Compress)
$wcsEnvSame=(@($wcsFront.Config.Env|Sort-Object) -join '|') -eq (@($wcsAfter.Config.Env|Sort-Object) -join '|')
$wcsMountsSame=(@($wcsFront.Mounts|Sort-Object Destination|Select-Object Type,Name,Source,Destination,RW)|ConvertTo-Json -Depth 10 -Compress) -eq (@($wcsAfter.Mounts|Sort-Object Destination|Select-Object Type,Name,Source,Destination,RW)|ConvertTo-Json -Depth 10 -Compress)
$wcsStatus=(Invoke-WebRequest -Uri 'http://127.0.0.1:5186/' -TimeoutSec 8).StatusCode
$wcsReceipt=[ordered]@{taskId='TASK-20261116-1FDC56F8';frontendImage=$Image;frontendContainer=$wcsAfter.Id;frontendStartedAt=$wcsAfter.State.StartedAt;previousImage=$wcsFront.Config.Image;frontendStatus=$wcsStatus;backendPostgresRedisPreserved=$wcsServicesSame;frontendPortsPreserved=$wcsPortsSame;frontendEnvironmentPreserved=$wcsEnvSame;frontendMountsPreserved=$wcsMountsSame;databaseMigration=$false;databaseBackup=$false;testContainersCreated=0}
$wcsReceipt|ConvertTo-Json -Depth 8|Set-Content -LiteralPath (Join-Path $wcsRoot 'docs/deployments/2026-11-16-local-program-directory-receipt.json') -Encoding utf8
$wcsReceipt|ConvertTo-Json -Depth 8
if(-not($wcsServicesSame -and $wcsPortsSame -and $wcsEnvSame -and $wcsMountsSame -and $wcsStatus -eq 200)){throw 'Frontend deployment preservation check failed'}
