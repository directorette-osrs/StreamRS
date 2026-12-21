# Common StreamRS tasks. Run without arguments for usage.
# Deliberately has no param() block so that -P and --tests arguments reach Gradle unchanged.
$usage = @'
Usage: .\tools\dev.ps1 <command> [arguments]

  test [gradle args]                     Run the Java tests.
  check <config> [cases] [gradle args]   Compile a config offline and replay cases. Add -Ploopback for fixtures.
  serve <fixture> [gradle args]          Start the loopback fixture server.
  run [gradle args]                      Launch RuneLite against http://127.0.0.1:8765/config.
  jar-check                              Build the player jar and fail if test or dev code is in it.
  coverage [gradle args]                 Run the tests under JaCoCo and print src/main coverage per class.
  live-check                             Run the tests, then the TLS loopback live check.
  bump <version>                         Set the plugin version.

Quote -P arguments, for example "-PfixtureState=build/state".
'@

$command, $rest = $args
$rest = @($rest | Where-Object { $_ })
$root = Split-Path $PSScriptRoot

function Exit-Usage {
    [Console]::Error.WriteLine($usage)
    exit 2
}

# Resolves a path against the caller's directory. Gradle resolves anything else against the project root.
function Resolve-Input($path) {
    if (Test-Path -LiteralPath $path) { (Resolve-Path -LiteralPath $path).ProviderPath } else { $path }
}

# The one StreamRS output filter: errors go to stderr, and only matching lines are shown.
function Invoke-Filtered($pattern, $gradleArgs) {
    & .\gradlew.bat --quiet --console=plain @gradleArgs 2>&1 |
        ForEach-Object {
            if ($_ -is [System.Management.Automation.ErrorRecord]) {
                [Console]::Error.WriteLine($_.ToString())
            } elseif ($_ -match $pattern) {
                $_
            }
        }
}

# Plugin Hub players get the main source set only. Fails if anything test or dev related is in the jar.
function Test-PlayerJar {
    & .\gradlew.bat --console=plain --quiet clean jar
    if ($LASTEXITCODE -ne 0) { return }
    $forbidden = 'fixture|loopback|localhost|127\.0\.0\.1|\[::1\]|Launcher|ConfigStub|SubmissionRecorder|ConfigCheck|LiveCheck|Golden|sessionOverride|developer-mode'
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $jar = @(Get-ChildItem build\libs\*.jar)[0]
    $zip = [IO.Compression.ZipFile]::OpenRead($jar.FullName)
    $found = @()
    try {
        "StreamRS $($jar.Name) contents:"
        foreach ($entry in $zip.Entries) {
            "  $($entry.FullName)"
            # Class files hold their names and string constants as plain UTF-8, so a byte-for-byte text search works.
            $bytes = New-Object IO.MemoryStream
            $stream = $entry.Open()
            $stream.CopyTo($bytes)
            $stream.Dispose()
            $text = $entry.FullName + "`n" + [Text.Encoding]::GetEncoding(28591).GetString($bytes.ToArray())
            $found += [regex]::Matches($text, $forbidden, 'IgnoreCase') |
                ForEach-Object { "  $($entry.FullName): $($_.Value)" } | Sort-Object -Unique
        }
    } finally {
        $zip.Dispose()
    }
    if ($found) {
        [Console]::Error.WriteLine("StreamRS test or dev code found in the player jar:`n" + ($found -join "`n"))
        $global:LASTEXITCODE = 1
    } else {
        "StreamRS jar check passed: no matches for $forbidden"
    }
}

# Line and branch coverage of src/main, per top-level class, from the last coverage run.
function Show-Coverage {
    $rows = Import-Csv build\reports\jacoco\test\jacocoTestReport.csv
    $classes = $rows | Group-Object { $_.CLASS.Split('.')[0] } | Sort-Object Name
    foreach ($group in @($classes) + @{ Name = 'TOTAL'; Group = $rows }) {
        $sum = @{}
        foreach ($column in 'LINE_COVERED', 'LINE_MISSED', 'BRANCH_COVERED', 'BRANCH_MISSED') {
            $sum[$column] = ($group.Group | Measure-Object $column -Sum).Sum
        }
        '{0,-24} lines {1,5}/{2,-5} branches {3,5}/{4}' -f $group.Name, $sum.LINE_COVERED,
            ($sum.LINE_COVERED + $sum.LINE_MISSED), $sum.BRANCH_COVERED, ($sum.BRANCH_COVERED + $sum.BRANCH_MISSED)
    }
}

switch ($command) {
    'test' {
        $task = { & .\gradlew.bat --console=plain test @rest }
    }
    'check' {
        if (!$rest) { Exit-Usage }
        $config, $others = $rest
        $gradleArgs = @('--offline', '--quiet', '--console=plain', 'checkConfig', "-PconfigFile=$(Resolve-Input $config)")
        foreach ($other in $others) {
            if ("$other".StartsWith('-')) { $gradleArgs += $other }
            else { $gradleArgs += "-PcasesFile=$(Resolve-Input $other)" }
        }
        $task = { & .\gradlew.bat @gradleArgs }
    }
    'serve' {
        if (!$rest) { Exit-Usage }
        $fixture, $others = $rest
        $gradleArgs = @('configStub', "-PfixtureConfig=$(Resolve-Input $fixture)") + @($others | Where-Object { $_ })
        $task = { Invoke-Filtered '^(StreamRS |POST |Player completed )' $gradleArgs }
    }
    'run' {
        # A later -PfixtureUrl from the caller overrides the default.
        $gradleArgs = @('run', '-PfixtureUrl=http://127.0.0.1:8765/config') + $rest
        $task = { Invoke-Filtered '^StreamRS ' $gradleArgs }
    }
    'jar-check' {
        $task = { Test-PlayerJar }
    }
    'coverage' {
        $task = {
            & .\gradlew.bat --console=plain --quiet --init-script tools/coverage.init.gradle cleanTest test @rest jacocoTestReport
            if ($LASTEXITCODE -eq 0) { Show-Coverage }
        }
    }
    'live-check' {
        $task = { & .\gradlew.bat --console=plain test liveCheck @rest }
    }
    'bump' {
        if ($rest.Count -ne 1 -or $rest[0] -notmatch '^\d+\.\d+\.\d+(-[0-9A-Za-z.]+)?$') { Exit-Usage }
        $ErrorActionPreference = 'Stop'
        $file = Join-Path $root 'src\main\resources\io\streamrs\release.properties'
        $text = [IO.File]::ReadAllText($file)
        [IO.File]::WriteAllText($file, ($text -replace '(?m)^version=[^\r\n]*', "version=$($rest[0])"))
        "StreamRS version set to $($rest[0])"
        exit 0
    }
    default { Exit-Usage }
}

Push-Location $root
try {
    & $task
    exit $LASTEXITCODE
} finally {
    Pop-Location
}
