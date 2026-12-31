param(
    [int]$Limit = 8,
    [string]$Repo = 'q2333gh/NekoBoxForAndroid',
    [switch]$LocalOnly,
    [switch]$CiOnly,
    [switch]$Json,
    [string]$OutFile = ''
)

$ErrorActionPreference = 'Stop'
$repoRoot = Split-Path -Parent $PSScriptRoot
$output = [ordered]@{
    generated_at = (Get-Date).ToString('o')
    ci_runs = @()
    local_e2e = @()
}

function Get-StepMs($job, [string]$stepName) {
    $step = @($job.steps | Where-Object { $_.name -eq $stepName }) | Select-Object -First 1
    if (-not $step -or -not $step.startedAt -or -not $step.completedAt) { return $null }
    try {
        return [int](([datetime]$step.completedAt - [datetime]$step.startedAt).TotalMilliseconds)
    } catch { return $null }
}

if (-not $LocalOnly) {
    try {
        $raw = & gh api "repos/$Repo/actions/runs?per_page=$Limit" 2>$null | Out-String
        $runs = ($raw | ConvertFrom-Json -Depth 20).workflow_runs
        foreach ($run in @($runs)) {
            $jobsRaw = & gh api "repos/$Repo/actions/runs/$($run.id)/jobs" 2>$null | Out-String
            $jobs = @(($jobsRaw | ConvertFrom-Json -Depth 30).jobs)
            $row = [ordered]@{
                workflow = $run.name
                id = $run.id
                event = $run.event
                sha = if ($run.head_sha) { $run.head_sha.Substring(0, [Math]::Min(7, $run.head_sha.Length)) } else { '' }
                status = $run.status
                conclusion = $run.conclusion
                created_at = $run.created_at
                total_s = if ($run.updated_at) { [int](([datetime]$run.updated_at - [datetime]$run.created_at).TotalSeconds) } else { $null }
                jobs = @()
            }
            foreach ($job in $jobs) {
                $durationS = $null
                if ($job.started_at -and $job.completed_at) {
                    $durationS = [int](([datetime]$job.completed_at - [datetime]$job.started_at).TotalSeconds)
                }
                $row.jobs += [ordered]@{
                    name = $job.name
                    conclusion = $job.conclusion
                    duration_s = $durationS
                    gradle_build_s = if ($null -ne (Get-StepMs $job 'Gradle Build')) { [Math]::Round((Get-StepMs $job 'Gradle Build') / 1000.0, 1) } else { $null }
                    reuse_step_s = if ($null -ne (Get-StepMs $job 'Try reuse APK from Build APK run for same commit')) { [Math]::Round((Get-StepMs $job 'Try reuse APK from Build APK run for same commit') / 1000.0, 1) } else { $null }
                }
            }
            $output.ci_runs += $row
        }
    } catch {
        $output.ci_error = "$($_.Exception.Message)"
    }
}

if (-not $CiOnly) {
    $e2eRoot = Join-Path (Join-Path $repoRoot 'artifacts') 'emulator-e2e'
    $results = @()
    if (Test-Path $e2eRoot) {
        $results = Get-ChildItem $e2eRoot -Directory | Sort-Object Name -Descending | ForEach-Object {
            $f = Join-Path $_.FullName 'result.json'
            if (Test-Path $f) {
                try {
                    $r = Get-Content $f -Raw | ConvertFrom-Json -Depth 10
                    $stepSum = 0
                    foreach ($s in @($r.steps)) { if ($s.ms) { $stepSum += [int]$s.ms } }
                    [ordered]@{
                        timestamp = $r.timestamp
                        ok = $r.ok
                        total_ms = if ($r.total_ms) { [int]$r.total_ms } else { $stepSum }
                        fast = $r.fast
                        steps = @($r.steps | ForEach-Object { [ordered]@{ name = $_.name; ok = $_.ok; ms = $_.ms } })
                    }
                } catch { }
            }
        }
        $results = @($results | Select-Object -First $Limit)
    }
    $output.local_e2e = $results
}

$jsonText = $output | ConvertTo-Json -Depth 20
if ($OutFile) {
    $dir = Split-Path -Parent $OutFile
    if ($dir) { New-Item -ItemType Directory -Force $dir | Out-Null }
    [System.IO.File]::WriteAllText($OutFile, $jsonText, [System.Text.UTF8Encoding]::new($false))
}
if ($Json) {
    Write-Output $jsonText
} else {
    Write-Output "=== CI runs (repo=$Repo, last $Limit) ==="
    foreach ($r in $output.ci_runs) {
        Write-Output ("{0} {1} {2} {3} {4}s  {5}  {6}" -f $r.id, $r.workflow, $r.event, $r.conclusion, $r.total_s, $r.sha, $r.created_at)
        foreach ($j in $r.jobs) {
            $extra = @()
            if ($null -ne $j.gradle_build_s) { $extra += "gradle=${($j.gradle_build_s)}s" }
            if ($null -ne $j.reuse_step_s) { $extra += "reuse=${($j.reuse_step_s)}s" }
            Write-Output ("    {0} [{1}] {2}s {3}" -f $j.name, $j.conclusion, $j.duration_s, ($extra -join ' '))
        }
    }
    if ($output.ci_error) { Write-Output "CI error: $($output.ci_error)" }
    Write-Output ""
    Write-Output "=== Local emulator E2E ==="
    foreach ($r in $output.local_e2e) {
        Write-Output ("{0} ok={1} total={2}ms fast={3}" -f $r.timestamp, $r.ok, $r.total_ms, $r.fast)
    }
}
