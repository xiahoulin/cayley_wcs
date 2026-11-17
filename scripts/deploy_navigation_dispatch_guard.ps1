param([string]$BackendImage='cayley_wcs-backend:navigation-dispatch-guard-20261116',[string]$FrontendImage='')
$ErrorActionPreference='Stop'
$wcsRoot=Split-Path $PSScriptRoot -Parent
Set-Location -LiteralPath $wcsRoot
function WcsInspect([string]$Name) {
    $wcsValue=docker inspect $Name
    if($LASTEXITCODE -ne 0){throw "Cannot inspect $Name"}
    return @($wcsValue|ConvertFrom-Json)[0]
}
function WcsConfigurationDigest {
    $wcsTables=@('wcs_application','wcs_protocol','wcs_protocol_point','wcs_protocol_revision','wcs_seer_function_binding','wcs_program','wcs_program_parameter','wcs_fault_code','wcs_app_binding')
    $wcsHashes=[ordered]@{}
    foreach($wcsTable in $wcsTables) {
        $wcsSql="select md5(coalesce(string_agg((to_jsonb(t)-'last_update_time'-'status')::text,',' order by (to_jsonb(t)-'last_update_time'-'status')::text),'')) from $wcsTable t"
        $wcsHash=docker exec cayleywcs-postgres sh -c 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -At -c "$1"' sh $wcsSql
        if($LASTEXITCODE -ne 0){throw "Cannot fingerprint $wcsTable"}
        $wcsHashes[$wcsTable]=[string]$wcsHash
    }
    return $wcsHashes
}
$wcsBackend=WcsInspect 'cayleywcs-backend'
$wcsFrontend=WcsInspect 'cayleywcs-frontend'
if(-not $FrontendImage){$FrontendImage=$wcsFrontend.Config.Image}
$wcsPostgres=WcsInspect 'cayleywcs-postgres'
$wcsRedis=WcsInspect 'cayleywcs-redis'
$wcsActive=docker exec cayleywcs-postgres sh -c 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -At -c "select count(*) from wcs_program_run where finished_at is null"'
if($LASTEXITCODE -ne 0 -or [int]$wcsActive -ne 0){throw 'An active program must be stopped before deployment'}
$wcsDataBefore=WcsConfigurationDigest
$wcsPrivate=Join-Path $env:LOCALAPPDATA 'CayleyWCS/deploy/20261116-navigation-dispatch-guard'
New-Item -ItemType Directory -Path $wcsPrivate -Force|Out-Null
@{backend=$wcsBackend;frontend=$wcsFrontend}|ConvertTo-Json -Depth 30|Set-Content -LiteralPath (Join-Path $wcsPrivate 'before.private.json') -Encoding utf8
$wcsOverride=Join-Path $wcsPrivate 'override.private.json'
@{services=@{backend=@{image=$BackendImage};frontend=@{image=$FrontendImage}}}|ConvertTo-Json -Depth 8|Set-Content -LiteralPath $wcsOverride -Encoding utf8
$wcsArgs=@('compose','-p',$wcsFrontend.Config.Labels.'com.docker.compose.project')
foreach($wcsFile in @($wcsFrontend.Config.Labels.'com.docker.compose.project.config_files'.Split(',')|Where-Object {$_ -ne $wcsOverride})) {
    if(-not(Test-Path -LiteralPath $wcsFile)){throw "Missing current compose file: $wcsFile"}
    $wcsArgs+=@('-f',$wcsFile)
}
$wcsArgs+=@('-f',$wcsOverride,'--profile','full')
# Package is built and verified locally; reuse the exact installed JVM/Node runtime.
docker build --build-arg "CURRENT_RUNTIME_IMAGE=$($wcsBackend.Config.Image)" --tag $BackendImage -f backend/Dockerfile.current-runtime backend
if($LASTEXITCODE -ne 0){throw 'Backend image build failed'}
docker image inspect $FrontendImage *> $null
if($LASTEXITCODE -ne 0){throw 'Frontend image has not been built'}
& docker @wcsArgs up -d --no-deps --no-build backend frontend
if($LASTEXITCODE -ne 0){throw 'WCS frontend/backend replacement failed'}
$wcsAfterBackend=WcsInspect 'cayleywcs-backend'
$wcsAfterFrontend=WcsInspect 'cayleywcs-frontend'
$wcsHealthy=$false
for($wcsAttempt=0;$wcsAttempt -lt 60;$wcsAttempt++) {
    try{$wcsHealth=Invoke-RestMethod -Uri 'http://127.0.0.1:20021/health' -TimeoutSec 3;if($wcsHealth.isSuccess -and $wcsHealth.data.status -eq 'UP'){$wcsHealthy=$true;break}}catch{}
    Start-Sleep -Seconds 1
}
if(-not $wcsHealthy){throw 'New WCS backend did not become healthy'}
$wcsFrontendHealth=Invoke-WebRequest -Uri 'http://127.0.0.1:5186/' -TimeoutSec 8
$wcsDataAfter=WcsConfigurationDigest
$wcsPreserved=($wcsDataBefore|ConvertTo-Json -Compress) -eq ($wcsDataAfter|ConvertTo-Json -Compress)
$wcsServicesPreserved=(WcsInspect 'cayleywcs-postgres').Id -eq $wcsPostgres.Id -and (WcsInspect 'cayleywcs-redis').Id -eq $wcsRedis.Id
$wcsSettingsPreserved=$true
foreach($wcsPair in @(@($wcsBackend,$wcsAfterBackend),@($wcsFrontend,$wcsAfterFrontend))) {
    foreach($wcsField in @('PortBindings','Memory','NanoCpus','PidsLimit')) {
        if(($wcsPair[0].HostConfig.$wcsField|ConvertTo-Json -Compress -Depth 12) -ne ($wcsPair[1].HostConfig.$wcsField|ConvertTo-Json -Compress -Depth 12)){$wcsSettingsPreserved=$false}
    }
    $wcsMountsBefore=@($wcsPair[0].Mounts|Sort-Object Destination|Select-Object Type,Name,Source,Destination,RW)
    $wcsMountsAfter=@($wcsPair[1].Mounts|Sort-Object Destination|Select-Object Type,Name,Source,Destination,RW)
    if(($wcsMountsBefore|ConvertTo-Json -Compress -Depth 12) -ne ($wcsMountsAfter|ConvertTo-Json -Compress -Depth 12)){$wcsSettingsPreserved=$false}
    $wcsEnvironmentBefore=@($wcsPair[0].Config.Env|Where-Object {$_ -match '^(CAYLEYWCS_|JAVA_TOOL_OPTIONS=|SPRING_)'}|Sort-Object)
    $wcsEnvironmentAfter=@($wcsPair[1].Config.Env|Where-Object {$_ -match '^(CAYLEYWCS_|JAVA_TOOL_OPTIONS=|SPRING_)'}|Sort-Object)
    if(($wcsEnvironmentBefore -join '|') -ne ($wcsEnvironmentAfter -join '|')){$wcsSettingsPreserved=$false}
}
$wcsReceipt=[ordered]@{taskId='TASK-20261116-C9E69171';backendImage=$BackendImage;frontendImage=$FrontendImage;backendContainer=$wcsAfterBackend.Id;frontendContainer=$wcsAfterFrontend.Id;backendStartedAt=$wcsAfterBackend.State.StartedAt;frontendStartedAt=$wcsAfterFrontend.State.StartedAt;backendHealthy=$wcsHealthy;frontendStatus=$wcsFrontendHealth.StatusCode;postgresRedisContainersPreserved=$wcsServicesPreserved;configurationPreserved=$wcsPreserved;runtimeSettingsPreserved=$wcsSettingsPreserved;configurationDigests=$wcsDataAfter;schemaChanged=$false;databaseBackup=$false}
$wcsReceipt|ConvertTo-Json -Depth 10|Set-Content -LiteralPath (Join-Path $wcsRoot 'docs/deployments/2026-11-16-navigation-dispatch-guard-receipt.json') -Encoding utf8
$wcsReceipt|ConvertTo-Json -Depth 10
if(-not($wcsPreserved -and $wcsServicesPreserved -and $wcsSettingsPreserved)){throw 'Deployment preservation check failed; inspect receipt'}
