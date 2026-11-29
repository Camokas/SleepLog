# Builds sleeplog.apk using only the tools inside .toolchain.
#   .\build.ps1                        release APK
#   .\build.ps1 -Test                  run all tests first
#   .\build.ps1 -Test -Screenshots     also save screen images to app\build\screenshots
param([switch]$Test, [switch]$Screenshots)

$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$tc = Join-Path $root '.toolchain'

$env:JAVA_HOME = Join-Path $tc 'jdk'
$env:ANDROID_HOME = Join-Path $tc 'sdk'
$env:ANDROID_USER_HOME = Join-Path $tc 'android-home'
$env:GRADLE_USER_HOME = Join-Path $tc 'gradle-home'
$gradle = Join-Path $tc 'gradle\bin\gradle.bat'

$tasks = @()
if ($Test) { $tasks += ':app:testDebugUnitTest' }
$tasks += ':app:assembleRelease'
if ($Screenshots) { $tasks += '-Proborazzi.test.record=true' }

& $gradle -p $root --console=plain @tasks
if ($LASTEXITCODE -ne 0) { throw "Gradle failed with exit code $LASTEXITCODE" }

$apk = Join-Path $root 'app\build\outputs\apk\release\app-release.apk'
Copy-Item $apk (Join-Path $root 'sleeplog.apk') -Force
Write-Host "OK -> $(Join-Path $root 'sleeplog.apk')"
