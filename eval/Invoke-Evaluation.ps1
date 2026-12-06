param(
    [ValidateSet('both','agent','baseline')][string]$Mode = 'both',
    [ValidateSet('AST','FULL_FILE')][string]$Variant = 'AST',
    [ValidateSet('m6-v1','contract-v1')][string]$Strategy = 'contract-v1',
    [switch]$SessionTree,
    [string]$Cases = 'C01,C02,C03,C04,C05,C06',
    [string]$Out = '',
    [string]$InitialDir = '',
    [int]$Port = 18086,
    [string]$Java = 'java'
)
$ErrorActionPreference = 'Stop'
$m6Root = Split-Path $PSScriptRoot -Parent
Push-Location $m6Root
$m6Server = $null
$m6Names = @('CODEGUARD_LOCAL_TOKEN','CODEGUARD_PORT','CODEGUARD_M4_ENABLED','CODEGUARD_REPO_PATH','CODEGUARD_CONTEXT_MODE','CODEGUARD_EVIDENCE_DIR','CODEGUARD_RUNTIME_DIR',
    'CODEGUARD_TASK_TIMEOUT_SECONDS','CODEGUARD_MAX_MODEL_REQUESTS','CODEGUARD_MAX_TOOL_CALLS','CODEGUARD_REVIEW_STRATEGY','CODEGUARD_SESSION_TREE')
$m6Previous = @{}
foreach($m6Name in $m6Names) { $m6Previous[$m6Name] = [Environment]::GetEnvironmentVariable($m6Name, 'Process') }
try {
    if(-not $env:DASHSCOPE_API_KEY) { throw '请先在当前进程配置 DASHSCOPE_API_KEY；脚本不会记录 Key。' }
    if(-not $Out) { $Out = 'eval/results/' + $Variant.ToLower() + '-' + (Get-Date -Format 'yyyyMMdd-HHmmss-fff') }
    if((Test-Path -LiteralPath $Out) -and (Get-ChildItem -LiteralPath $Out | Select-Object -First 1)) { throw '请使用空的输出目录。' }
    $env:CODEGUARD_LOCAL_TOKEN = [guid]::NewGuid().ToString('N')
    $env:CODEGUARD_PORT = [string]$Port
    $env:CODEGUARD_M4_ENABLED = 'false'
    $env:CODEGUARD_REPO_PATH = ''
    $env:CODEGUARD_CONTEXT_MODE = $Variant
    $env:CODEGUARD_REVIEW_STRATEGY = $Strategy
    # 会话树开关显式落值，避免同终端连续跑 on/off 时环境变量残留。
    $env:CODEGUARD_SESSION_TREE = $SessionTree ? 'true' : 'false'
    $env:CODEGUARD_EVIDENCE_DIR = Join-Path $m6Root ('eval/service-' + $Variant.ToLower())
    $env:CODEGUARD_RUNTIME_DIR = Join-Path $m6Root 'agent-runtime'
    # 两个 Context 组使用同一预算，不读取操作者可能遗留的预算覆盖。
    $env:CODEGUARD_TASK_TIMEOUT_SECONDS='240'; $env:CODEGUARD_MAX_MODEL_REQUESTS='16'; $env:CODEGUARD_MAX_TOOL_CALLS='24'
    $m6Log = Join-Path $m6Root ('eval/server-' + $Variant.ToLower() + '.log')
    $m6ErrorLog = Join-Path $m6Root ('eval/server-' + $Variant.ToLower() + '.err')
    $m6Server = Start-Process -FilePath $Java -ArgumentList '-jar','backend/target/codeguard-backend-1.0.0.jar' -WindowStyle Hidden -PassThru -RedirectStandardOutput $m6Log -RedirectStandardError $m6ErrorLog
    $m6Ready = $false
    for($m6Attempt=0; $m6Attempt -lt 60; $m6Attempt++) {
        if($m6Server.HasExited) { throw 'Java 服务启动失败，请查看 eval/server-*.log / .err。' }
        if((Test-Path $m6Log) -and (Select-String -Quiet -Path $m6Log -Pattern 'Started CodeGuardApplication')) { $m6Ready=$true; break }
        Start-Sleep -Milliseconds 500
    }
    if(-not $m6Ready) { throw 'Java 启动超时。' }
    $m6Arguments = @('eval/run.mjs','--mode',$Mode,'--variant',$Variant,'--strategy',$Strategy,'--cases',$Cases,'--port',[string]$Port,'--data-dir',$env:CODEGUARD_EVIDENCE_DIR,'--out',$Out)
    if($InitialDir) { $m6Arguments += @('--initial-dir',$InitialDir) }
    & node @m6Arguments
    if($LASTEXITCODE -ne 0) { throw '存在失败运行，请保留输出并通过 summarize 查看；不要用新结果覆盖。' }
    Write-Output ('实际运行结果：' + (Resolve-Path -LiteralPath $Out).Path)
} finally {
    # 仅关闭本脚本持有的服务；正常请求结束后再停，不按进程名称批量终止。
    if($null -ne $m6Server -and -not $m6Server.HasExited) { Stop-Process -Id $m6Server.Id }
    foreach($m6Name in $m6Names) { [Environment]::SetEnvironmentVariable($m6Name, $m6Previous[$m6Name], 'Process') }
    Pop-Location
}
