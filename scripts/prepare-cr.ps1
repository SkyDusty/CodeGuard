param([switch]$PackageOnly)
$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
$env:JAVA_HOME = Join-Path $env:LOCALAPPDATA 'CodeGuard/jdk17/jdk-17.0.21.0.2+1'
$mavenExe = 'C:/Program Files/JetBrains/IntelliJ IDEA 2026.1.3/plugins/maven/lib/maven3/bin/mvn.cmd'
# Prepare CodeGuard build dependencies only, never build fixture code on the host.
if (-not $PackageOnly) {
    & $mavenExe -B -ntp "-Dmaven.repo.local=$projectRoot/.maven-repository" -f "$projectRoot/backend/pom.xml" '-Dtest=ContractReviewTest' test
    if ($LASTEXITCODE -ne 0) { throw 'Dependency resolution or ContractReviewTest failed. Keep the last error output.' }
}
& $mavenExe -B -ntp "-Dmaven.repo.local=$projectRoot/.maven-repository" -f "$projectRoot/backend/pom.xml" '-DskipTests' package
if ($LASTEXITCODE -ne 0) { throw 'Package failed. Keep the last error output.' }
