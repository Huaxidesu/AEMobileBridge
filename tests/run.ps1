# Compile the plugin together with the tests, then run the three suites in order.
# The plugin targets Java 8, so the suites also run on Java 8.
# The BungeeCord API jar comes from BC_API_JAR (default: the local HexaCord build);
# gson is bundled inside that jar, so no extra classpath entry is needed.
param(
  [string]$ApiJar = $env:BC_API_JAR,
  [string]$JavaHome = $env:JAVA_HOME
)

$ErrorActionPreference = "Stop"
$zulu8 = "D:/Library/DevelopmentKit/Java/Zulu/zulu8"

if (-not $ApiJar) { $ApiJar = "D:\Game\Minecraft\Server\BC\HexaCord-v148.jar" }
if (-not (Test-Path -LiteralPath $ApiJar)) {
  throw "BC API jar not found: $ApiJar (set BC_API_JAR)"
}
if (-not $JavaHome) { $JavaHome = $zulu8 }

$javac = Join-Path $JavaHome "bin\javac.exe"
$java = Join-Path $JavaHome "bin\java.exe"
if (-not (Test-Path -LiteralPath $java)) { throw "java not found: $java" }

# Reject a runtime newer than 8: the classes are compiled with -source 8 -target 8.
$banner = (& $java -version 2>&1 | Select-Object -First 1)
if ($banner -notmatch "1\.8") {
  if (Test-Path -LiteralPath (Join-Path $zulu8 "bin\java.exe")) {
    $JavaHome = $zulu8
    $javac = Join-Path $JavaHome "bin\javac.exe"
    $java = Join-Path $JavaHome "bin\java.exe"
  } else {
    throw "Java 8 required, found: $banner (set JAVA_HOME)"
  }
}
Write-Output "java home: $JavaHome"

$repo = Split-Path -Parent $PSScriptRoot
# A fresh output directory per run: recursive deletes are blocked by policy.
$out = Join-Path $repo ("build\tests-" + [DateTime]::Now.ToString("yyyyMMdd-HHmmss"))
New-Item -ItemType Directory -Force $out | Out-Null

$sources = @()
$sources += (Get-ChildItem -Path (Join-Path $repo "src\main\java") -Recurse -Filter *.java | ForEach-Object { $_.FullName })
$sources += (Get-ChildItem -Path (Join-Path $repo "tests") -Filter *.java | ForEach-Object { $_.FullName })
$argFile = Join-Path $out "sources.txt"
Set-Content -LiteralPath $argFile -Value $sources -Encoding ASCII

& $javac -source 8 -target 8 -encoding UTF-8 -cp $ApiJar -d $out "@$argFile"
if ($LASTEXITCODE -ne 0) { throw "javac failed" }
Write-Output ("compiled " + $sources.Count + " sources")

$classpath = "$out;$ApiJar"
$tests = @(
  "dev.dsmnh.horizon.bridge.MaintenanceGateTest",
  "dev.dsmnh.horizon.bridge.ServerBindingsTest",
  "dev.dsmnh.horizon.bridge.TabLabelsTest"
)
foreach ($entry in $tests) {
  Write-Output "run $entry"
  & $java -cp $classpath $entry
  if ($LASTEXITCODE -ne 0) { throw "test failed: $entry" }
}
Write-Output "all tests passed"
