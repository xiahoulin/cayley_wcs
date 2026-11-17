param([string]$Tests = 'SharedGatewayMigrationTest,SharedGatewayPointsTest,UnifiedCollectionIntegrationTest,SensorProfileTest,ReadOnlyTransportTest,PointTypeRegistryTest,CurrentProtocolMaintenanceTest,AgvNavigationIntegrationTest,AdapterPointDirectionTest,ApplicationAdapterRoutingTest,PointMessageTransportTest,CollectionMqttTransportTest')
$ErrorActionPreference = 'Stop'
$wcsRoot = Split-Path $PSScriptRoot -Parent
$wcsTask = 'TASK-20261116-869FD225'
$wcsNames = @('wcs-shared-gateway-pg-869fd225','wcs-shared-gateway-redis-869fd225','wcs-shared-gateway-mqtt-869fd225')
$wcsProtected = @('cayleywcs-backend','cayleywcs-frontend','cayleywcs-postgres','cayleywcs-redis')
$wcsBefore = @(docker inspect @wcsProtected | ConvertFrom-Json) | ForEach-Object { $_.Id }
$wcsResult = 1
$wcsRemoved = @()
$wcsEnvironmentNames = @('WCS_TEST_DB_URL','WCS_TEST_DB_USER','WCS_TEST_DB_PASSWORD','WCS_TEST_REDIS_PORT','WCS_COLLECTION_MQTT_URL')
$wcsOldEnvironment = @{}
foreach ($wcsKey in $wcsEnvironmentNames) { $wcsOldEnvironment[$wcsKey] = [Environment]::GetEnvironmentVariable($wcsKey,'Process') }
try {
    foreach ($wcsName in $wcsNames) {
        docker container inspect $wcsName 2>$null | Out-Null
        if ($LASTEXITCODE -eq 0) { throw "Test container already exists: $wcsName" }
    }
    $wcsPassword = [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(24))
    docker run -d --name $wcsNames[0] --label "com.cayleywcs.task=$wcsTask" --memory 768m --tmpfs /var/lib/postgresql/data:rw,size=512m -p 127.0.0.1::5432 -e POSTGRES_DB=wcs_collection_test -e POSTGRES_USER=wcs_test -e "POSTGRES_PASSWORD=$wcsPassword" postgres:17 | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Could not start isolated PostgreSQL' }
    docker run -d --name $wcsNames[1] --label "com.cayleywcs.task=$wcsTask" --memory 128m --tmpfs /data:rw,size=64m -p 127.0.0.1::6379 redis:7.4 | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Could not start isolated Redis' }
    docker run -d --name $wcsNames[2] --label "com.cayleywcs.task=$wcsTask" --memory 96m --tmpfs /mosquitto/data:rw,size=16m --tmpfs /mosquitto/log:rw,size=16m -p 127.0.0.1::1883 --entrypoint sh eclipse-mosquitto:2.0.22 -c 'printf "listener 1883\nallow_anonymous true\n" > /tmp/wcs-test.conf; exec mosquitto -c /tmp/wcs-test.conf' | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'Could not start isolated MQTT broker' }
    $wcsPg = @(docker inspect $wcsNames[0] | ConvertFrom-Json)[0]
    $wcsRedis = @(docker inspect $wcsNames[1] | ConvertFrom-Json)[0]
    $wcsMqtt = @(docker inspect $wcsNames[2] | ConvertFrom-Json)[0]
    $env:WCS_COLLECTION_MQTT_URL = "tcp://127.0.0.1:$($wcsMqtt.NetworkSettings.Ports.'1883/tcp'[0].HostPort)"
    $env:WCS_TEST_DB_URL = "jdbc:postgresql://127.0.0.1:$($wcsPg.NetworkSettings.Ports.'5432/tcp'[0].HostPort)/wcs_collection_test?stringtype=unspecified"
    $env:WCS_TEST_DB_USER = 'wcs_test'
    $env:WCS_TEST_DB_PASSWORD = $wcsPassword
    $env:WCS_TEST_REDIS_PORT = $wcsRedis.NetworkSettings.Ports.'6379/tcp'[0].HostPort
    $wcsReady = $false
    for ($wcsAttempt = 0; $wcsAttempt -lt 20; $wcsAttempt++) {
        docker exec $wcsNames[0] pg_isready -U wcs_test -d wcs_collection_test *> $null
        if ($LASTEXITCODE -eq 0) { $wcsReady = $true; break }
        Start-Sleep -Seconds 1
    }
    if (-not $wcsReady) { throw 'Isolated PostgreSQL was not ready' }
    Push-Location (Join-Path $wcsRoot 'backend')
    try {
        mvn -q "-Dtest=$Tests" test *> target/shared-gateway-pg-test.log
        $wcsResult = $LASTEXITCODE
        Get-Content target/shared-gateway-pg-test.log -Tail 15 | Where-Object {$_ -notmatch 'password'}
    } finally { Pop-Location }
} finally {
    foreach ($wcsName in $wcsNames) {
        $wcsInspection = docker inspect $wcsName 2>$null
        if ($LASTEXITCODE -eq 0) {
            $wcsContainer = @($wcsInspection | ConvertFrom-Json)[0]
            if ($wcsContainer.Config.Labels.'com.cayleywcs.task' -ne $wcsTask) { throw "Refusing to remove unowned container: $wcsName" }
            docker rm -fv $wcsName | Out-Null
            if ($LASTEXITCODE -ne 0) { throw "Could not remove test container: $wcsName" }
            $wcsRemoved += $wcsName
        }
    }
    foreach ($wcsKey in $wcsEnvironmentNames) { [Environment]::SetEnvironmentVariable($wcsKey,$wcsOldEnvironment[$wcsKey],'Process') }
    $wcsAfter = @(docker inspect @wcsProtected | ConvertFrom-Json) | ForEach-Object { $_.Id }
    $wcsRemaining = @(docker ps -a --filter "label=com.cayleywcs.task=$wcsTask" --format '{{.Names}}')
    $wcsReceipt = [ordered]@{taskId=$wcsTask;testExitCode=$wcsResult;removedContainers=$wcsRemoved;remainingTaskContainers=$wcsRemaining;productionContainersPreserved=(($wcsBefore -join ',') -eq ($wcsAfter -join ','));persistentVolumesCreated=$false}
    $wcsReceipt | ConvertTo-Json -Depth 6 | Set-Content -LiteralPath (Join-Path $wcsRoot 'docs/deployments/2026-11-16-shared-gateway-test-cleanup.json') -Encoding utf8
    if ($wcsRemaining.Count -ne 0 -or -not $wcsReceipt.productionContainersPreserved) { throw 'Test cleanup verification failed' }
}
exit $wcsResult
