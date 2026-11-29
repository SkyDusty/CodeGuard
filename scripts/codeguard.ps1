param(
    [Parameter(Mandatory = $true)]
    [ValidateSet('submit', 'status', 'report')]
    [string]$Action,
    [string]$ReviewId,
    [string]$RepoPath,
    [string]$BaseSha,
    [string]$TargetSha,
    [string]$RequestId = [Guid]::NewGuid().ToString(),
    [ValidateRange(1, 65535)]
    [int]$Port = 8080
)

$ErrorActionPreference = 'Stop'
if ([string]::IsNullOrWhiteSpace($env:CODEGUARD_LOCAL_TOKEN)) {
    throw '请先配置 CODEGUARD_LOCAL_TOKEN，不要把 token 写进命令行参数。'
}
$headers = @{ Authorization = 'Bearer ' + $env:CODEGUARD_LOCAL_TOKEN }
$endpoint = "http://127.0.0.1:$Port/reviews"

if ($Action -eq 'submit') {
    if (-not $RepoPath -or -not $BaseSha -or -not $TargetSha) {
        throw 'submit 需要 RepoPath、BaseSha、TargetSha；重复提交时显式提供相同 RequestId。'
    }
    $body = @{ repoPath = (Resolve-Path -LiteralPath $RepoPath).Path; baseSha = $BaseSha;
        targetSha = $TargetSha; requestId = $RequestId } | ConvertTo-Json
    $result = Invoke-RestMethod -Method Post -Uri $endpoint -Headers $headers -ContentType 'application/json; charset=utf-8' -Body ([System.Text.Encoding]::UTF8.GetBytes($body))
} else {
    if ($ReviewId -notmatch '^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$') { throw '需要规范的 ReviewId。' }
    $endpoint += '/' + $ReviewId
    if ($Action -eq 'report') { $endpoint += '/report' }
    $result = Invoke-RestMethod -Method Get -Uri $endpoint -Headers $headers
}
$result | ConvertTo-Json -Depth 30
