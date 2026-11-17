param([string]$BackendImage='cayley_wcs-backend:shared-gateway-20261116',[string]$FrontendImage='cayley_wcs-frontend:shared-gateway-20261116')
$ErrorActionPreference='Stop'
$wcsRoot=Split-Path $PSScriptRoot -Parent
Set-Location -LiteralPath $wcsRoot
function WcsInspect([string]$Name) {
    $wcsValue=docker inspect $Name
    if($LASTEXITCODE -ne 0){throw "Cannot inspect $Name"}
    return @($wcsValue|ConvertFrom-Json)[0]
}
function WcsSql([string]$Sql) {
    $wcsResult=docker exec cayleywcs-postgres sh -c 'psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" -At -c "$1"' sh $Sql
    if($LASTEXITCODE -ne 0){throw 'Database preservation query failed'}
    return $wcsResult
}
function WcsConfigurationHashes {
    $wcsTables=[ordered]@{
        wcs_application='id::text';wcs_protocol='id::text';wcs_protocol_point='id::text';wcs_protocol_revision='id::text';
        wcs_seer_function_binding="app_id::text||':'||api::text";wcs_program='id::text';
        wcs_program_parameter="tenant_id::text||':'||scope_id||':'||name";wcs_program_run='id::text';wcs_program_event="run_id||':'||seq::text";wcs_task='id::text';wcs_task_chain='id::text';
        wcs_fault_code='id::text';wcs_app_binding='id::text';wcs_sensor_gateway='id::text';
        wcs_sensor_application='app_id::text';wcs_collection_binding='id::text';wcs_collection_binding_point="binding_id::text||':'||point_id::text";wcs_telemetry_cycle='id::text';wcs_telemetry_latest='id::text';wcs_dashboard_point_selection="tenant_id::text||':'||user_id::text||':'||app_id::text"
    }
    $wcsHashes=[ordered]@{}
    foreach($wcsTable in $wcsTables.Keys) {
        $wcsKey=$wcsTables[$wcsTable]
        $wcsIgnored="array['last_update_time','collection_configured','collection_epoch','merged_into_app_id','application_id']"
        if($wcsTable -eq 'wcs_application'){$wcsIgnored+=" || case when t.device_type in ('vibration_sensor','noise_sensor','infrared_sensor') and t.id in(select app_id from wcs_sensor_application) then array['desired_state'] else array[]::text[] end"}
        $wcsRows=WcsSql "select coalesce(jsonb_object_agg($wcsKey,md5((to_jsonb(t)-($wcsIgnored))::text)),'{}'::jsonb) from $wcsTable t"
        $wcsHashes[$wcsTable]=$wcsRows|ConvertFrom-Json -AsHashtable
    }
    return $wcsHashes
}
$wcsBackend=WcsInspect 'cayleywcs-backend';$wcsFrontend=WcsInspect 'cayleywcs-frontend'
$wcsPostgres=WcsInspect 'cayleywcs-postgres';$wcsRedis=WcsInspect 'cayleywcs-redis'
if([int](WcsSql 'select count(*) from wcs_program_run where finished_at is null') -ne 0){throw 'An active program must be stopped before deployment'}
$wcsBefore=WcsConfigurationHashes
$wcsCommandCount=[int](WcsSql 'select count(*) from wcs_agv_navigation_command')
$wcsPrivate=Join-Path $env:LOCALAPPDATA 'CayleyWCS/deploy/20261116-shared-gateway'
New-Item -ItemType Directory -Path $wcsPrivate -Force|Out-Null
@{backend=$wcsBackend;frontend=$wcsFrontend}|ConvertTo-Json -Depth 35|Set-Content -LiteralPath (Join-Path $wcsPrivate 'before.private.json') -Encoding utf8
$wcsOverride=Join-Path $wcsPrivate 'override.private.json'
@{services=@{backend=@{image=$BackendImage};frontend=@{image=$FrontendImage}}}|ConvertTo-Json -Depth 8|Set-Content -LiteralPath $wcsOverride -Encoding utf8
$wcsArgs=@('compose','-p',$wcsFrontend.Config.Labels.'com.docker.compose.project')
foreach($wcsFile in @($wcsFrontend.Config.Labels.'com.docker.compose.project.config_files'.Split(',')|Where-Object {$_ -ne $wcsOverride})) {
    if(-not(Test-Path -LiteralPath $wcsFile)){throw "Missing current compose file: $wcsFile"}
    $wcsArgs+=@('-f',$wcsFile)
}
$wcsArgs+=@('-f',$wcsOverride,'--profile','full')
docker build --build-arg "CURRENT_RUNTIME_IMAGE=$($wcsBackend.Config.Image)" --tag $BackendImage -f backend/Dockerfile.current-runtime backend
if($LASTEXITCODE -ne 0){throw 'Backend image build failed'}
docker build --tag $FrontendImage frontend
if($LASTEXITCODE -ne 0){throw 'Frontend image build failed'}
if([int](WcsSql 'select count(*) from wcs_program_run where finished_at is null') -ne 0){throw 'A program started while building images; deployment deferred'}
& docker @wcsArgs up -d --no-deps --no-build backend frontend
if($LASTEXITCODE -ne 0){throw 'WCS frontend/backend replacement failed'}
$wcsAfterBackend=WcsInspect 'cayleywcs-backend';$wcsAfterFrontend=WcsInspect 'cayleywcs-frontend'
$wcsHealthy=$false
for($wcsAttempt=0;$wcsAttempt -lt 60;$wcsAttempt++) {
    try{$wcsHealth=Invoke-RestMethod -Uri 'http://127.0.0.1:20021/health' -TimeoutSec 3;if($wcsHealth.isSuccess -and $wcsHealth.data.status -eq 'UP'){$wcsHealthy=$true;break}}catch{}
    Start-Sleep -Seconds 1
}
if(-not $wcsHealthy){throw 'New WCS backend did not become healthy'}
$wcsMigrationReady=$false
for($wcsAttempt=0;$wcsAttempt -lt 30;$wcsAttempt++) {
    if([int](WcsSql 'select count(*) from wcs_application where is_valid=true and merged_into_app_id is null and collection_configured=false') -eq 0){$wcsMigrationReady=$true;break}
    Start-Sleep -Seconds 1
}
if(-not $wcsMigrationReady){throw 'Collection initialization did not finish'}
$wcsFrontendHealth=Invoke-WebRequest -Uri 'http://127.0.0.1:5186/api/health' -TimeoutSec 8
$wcsAfter=WcsConfigurationHashes
$wcsDifferences=@();$wcsCounts=[ordered]@{}
foreach($wcsTable in $wcsBefore.Keys) {
    foreach($wcsKey in $wcsBefore[$wcsTable].Keys) {
        if(-not $wcsAfter[$wcsTable].ContainsKey($wcsKey) -or $wcsBefore[$wcsTable][$wcsKey] -ne $wcsAfter[$wcsTable][$wcsKey]){$wcsDifferences+="$wcsTable/$wcsKey"}
    }
    $wcsCounts[$wcsTable]=@{before=$wcsBefore[$wcsTable].Count;after=$wcsAfter[$wcsTable].Count;existingRowsPreserved=-not [bool]($wcsDifferences|Where-Object {$_ -like "$wcsTable/*"})}
}
$wcsSettingsPreserved=$true
foreach($wcsPair in @(@($wcsBackend,$wcsAfterBackend),@($wcsFrontend,$wcsAfterFrontend))) {
    foreach($wcsField in @('PortBindings','Memory','NanoCpus','PidsLimit')) {
        if(($wcsPair[0].HostConfig.$wcsField|ConvertTo-Json -Compress -Depth 12) -ne ($wcsPair[1].HostConfig.$wcsField|ConvertTo-Json -Compress -Depth 12)){$wcsSettingsPreserved=$false}
    }
    $wcsMountsBefore=@($wcsPair[0].Mounts|Sort-Object Destination|Select-Object Type,Name,Source,Destination,RW)
    $wcsMountsAfter=@($wcsPair[1].Mounts|Sort-Object Destination|Select-Object Type,Name,Source,Destination,RW)
    if(($wcsMountsBefore|ConvertTo-Json -Compress -Depth 12) -ne ($wcsMountsAfter|ConvertTo-Json -Compress -Depth 12)){$wcsSettingsPreserved=$false}
    $wcsEnvBefore=@($wcsPair[0].Config.Env|Where-Object {$_ -match '^(CAYLEYWCS_|JAVA_TOOL_OPTIONS=|SPRING_)'}|Sort-Object)
    $wcsEnvAfter=@($wcsPair[1].Config.Env|Where-Object {$_ -match '^(CAYLEYWCS_|JAVA_TOOL_OPTIONS=|SPRING_)'}|Sort-Object)
    if(($wcsEnvBefore -join '|') -ne ($wcsEnvAfter -join '|')){$wcsSettingsPreserved=$false}
}
$wcsReceipt=[ordered]@{
    taskId='TASK-20261116-869FD225';backendImage=$BackendImage;frontendImage=$FrontendImage;
    backendContainer=$wcsAfterBackend.Id;frontendContainer=$wcsAfterFrontend.Id;
    backendStartedAt=$wcsAfterBackend.State.StartedAt;frontendStartedAt=$wcsAfterFrontend.State.StartedAt;
    backendHealthy=$wcsHealthy;frontendProxyStatus=$wcsFrontendHealth.StatusCode;
    postgresRedisContainersPreserved=((WcsInspect 'cayleywcs-postgres').Id -eq $wcsPostgres.Id -and (WcsInspect 'cayleywcs-redis').Id -eq $wcsRedis.Id);
    configurationPreserved=($wcsDifferences.Count -eq 0);configurationDifferences=$wcsDifferences;configurationRows=$wcsCounts;runtimeSettingsPreserved=$wcsSettingsPreserved;
    flywayVersion=(WcsSql 'select version from flyway_schema_history where success=true order by installed_rank desc limit 1');
    mergedLegacyApplications=[int](WcsSql 'select count(*) from wcs_application where merged_into_app_id is not null');visibleApplications=[int](WcsSql 'select count(*) from wcs_application where is_valid=true and merged_into_app_id is null');
    collectionBindings=[int](WcsSql 'select count(*) from wcs_collection_binding');collectionPointReferences=[int](WcsSql 'select count(*) from wcs_collection_binding_point');
    navigationCommandsBefore=$wcsCommandCount;navigationCommandsAfter=[int](WcsSql 'select count(*) from wcs_agv_navigation_command');
    activePrograms=[int](WcsSql 'select count(*) from wcs_program_run where finished_at is null');databaseBackup=$false
}
$wcsReceipt|ConvertTo-Json -Depth 12|Set-Content -LiteralPath (Join-Path $wcsRoot 'docs/deployments/2026-11-16-shared-gateway-receipt.json') -Encoding utf8
$wcsReceipt|ConvertTo-Json -Depth 12
if(-not($wcsReceipt.configurationPreserved -and $wcsReceipt.postgresRedisContainersPreserved -and $wcsSettingsPreserved -and $wcsReceipt.flywayVersion -eq '35' -and $wcsReceipt.navigationCommandsBefore -eq $wcsReceipt.navigationCommandsAfter)){throw 'Deployment preservation check failed; inspect receipt'}
