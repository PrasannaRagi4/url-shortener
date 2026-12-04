# Builds (if needed) and runs the SDLC orchestrator. Requires JDK 17+ (JAVA_HOME or PATH).
# Usage: .\orchestrator\orchestrate.ps1 run --requirement orchestrator\requirements\02-brownfield.md --approvals my-approvals.properties
#        .\orchestrator\orchestrate.ps1 test        # run the orchestrator's own test suite
$ErrorActionPreference = 'Stop'
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$bin = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin' } else { '' }
$javac = if ($bin) { Join-Path $bin 'javac.exe' } else { 'javac' }
$java = if ($bin) { Join-Path $bin 'java.exe' } else { 'java' }
$classes = Join-Path $here 'build\classes'

$sources = Get-ChildItem -Recurse -Filter *.java (Join-Path $here 'src') | ForEach-Object { $_.FullName }
$newest = ($sources | ForEach-Object { (Get-Item $_).LastWriteTimeUtc } | Measure-Object -Maximum).Maximum
$stamp = Join-Path $classes '.stamp'
if (-not (Test-Path $stamp) -or (Get-Item $stamp).LastWriteTimeUtc -lt $newest) {
    New-Item -ItemType Directory -Force $classes | Out-Null
    & $javac -encoding UTF-8 --release 17 -d $classes @sources
    if ($LASTEXITCODE -ne 0) { Write-Error 'compilation failed (JDK 17+ required)'; exit 1 }
    Set-Content -Path $stamp -Value (Get-Date -Format o)
}

if ($args.Count -gt 0 -and $args[0] -eq 'test') {
    & $java -cp $classes com.url.orchestrator.OrchestratorTest
} else {
    & $java -cp $classes com.url.orchestrator.Main @args
}
exit $LASTEXITCODE
