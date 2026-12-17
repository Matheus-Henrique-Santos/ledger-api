<#
.SYNOPSIS
    Sobe o ledger-api localmente no Windows (PowerShell + Docker Desktop com WSL2).
.EXAMPLE
    .\dev.ps1                # sobe
    .\dev.ps1 -Acao Status
    .\dev.ps1 Validate       # confere a API de ponta a ponta
    .\dev.ps1 -Acao Reset -Sim
#>
#Requires -Version 5.1
[CmdletBinding()]
param(
    [ValidateSet('Up', 'Down', 'Reset', 'Logs', 'Status', 'Validate')]
    [string]$Acao = 'Up',
    [switch]$Sim
)

$ErrorActionPreference = 'Stop'
Set-Location -Path $PSScriptRoot

function Stop-ComErro([string]$Mensagem) {
    Write-Host "ERRO: $Mensagem" -ForegroundColor Red
    exit 1
}

# No Windows PowerShell 5.1, o stderr de um comando nativo redirecionado vira
# erro (NativeCommandError) e, com ErrorActionPreference = Stop, derruba o
# script antes da mensagem amigável. As sondagens rodam com Continue e decidem
# só pelo código de saída (comando inexistente também conta como falha).
function Invoke-Sondagem([scriptblock]$Bloco) {
    $ErrorActionPreference = 'Continue'
    $global:LASTEXITCODE = -1
    try {
        $saida = & $Bloco 2>$null
    } catch {
        return @{ Ok = $false; Saida = $null }
    }
    return @{ Ok = ($LASTEXITCODE -eq 0); Saida = $saida }
}

function Test-Docker {
    if (-not (Get-Command docker -ErrorAction SilentlyContinue)) {
        Stop-ComErro 'Docker não encontrado. Instale o Docker Desktop com o backend WSL2.'
    }
    if (-not (Invoke-Sondagem { docker info }).Ok) { Stop-ComErro 'O Docker não está rodando. Abra o Docker Desktop e tente de novo.' }
    if (-not (Invoke-Sondagem { docker compose version }).Ok) { Stop-ComErro "Docker Compose v2 não encontrado (comando 'docker compose')." }
}

function Read-DevEnv {
    if (-not (Test-Path .env)) {
        Copy-Item .env.example .env
        Write-Host 'Criado .env a partir do .env.example'
    }
    $valores = @{ APP_PORT = '8060'; DB_PORT = '5460'; DEV_API_KEY = 'lg_dev_matheus_123' }
    foreach ($linha in Get-Content .env) {
        if ($linha -match '^(APP_PORT|DB_PORT)=(\d+)\s*$') { $valores[$Matches[1]] = $Matches[2] }
        if ($linha -match '^DEV_API_KEY=(\S+)\s*$') { $valores.DEV_API_KEY = $Matches[1] }
    }
    return $valores
}

function Test-PortaOcupada([int]$Porta) {
    $cliente = New-Object System.Net.Sockets.TcpClient
    try {
        $tentativa = $cliente.BeginConnect('127.0.0.1', $Porta, $null, $null)
        return ($tentativa.AsyncWaitHandle.WaitOne(300) -and $cliente.Connected)
    } finally {
        $cliente.Close()
    }
}

function Test-Portas($Valores) {
    $rodando = (Invoke-Sondagem { docker compose ps -q --status running app }).Saida
    if ($rodando) { return }
    foreach ($porta in @($Valores.APP_PORT, $Valores.DB_PORT)) {
        if (Test-PortaOcupada ([int]$porta)) {
            $dono = docker ps --filter "publish=$porta" --format '{{.Names}}' | Select-Object -First 1
            $complemento = if ($dono) { " pelo container $dono" } else { '' }
            Stop-ComErro "porta $porta em uso$complemento. Pare o outro processo ou mude a porta no .env."
        }
    }
}

function Start-Stack {
    Test-Docker
    $valores = Read-DevEnv
    Test-Portas $valores
    Write-Host 'Subindo a stack (o primeiro build baixa o Gradle e as dependências; pode levar alguns minutos)...'
    docker compose up -d --build --wait
    if ($LASTEXITCODE -ne 0) { Stop-ComErro 'a stack não ficou saudável. Veja: .\dev.ps1 -Acao Logs' }
    Write-Host ''
    Write-Host 'ledger-api no ar:' -ForegroundColor Green
    Write-Host "  Saúde:  http://localhost:$($valores.APP_PORT)/actuator/health"
    Write-Host "  Swagger UI: http://localhost:$($valores.APP_PORT)/swagger-ui.html"
    Write-Host "  Banco:  postgresql://ledger@localhost:$($valores.DB_PORT)/ledger"
    Write-Host "  Chave de API (usuário Matheus, admin): $($valores.DEV_API_KEY)"
    Write-Host "  Exemplo: curl.exe -H 'Authorization: Bearer $($valores.DEV_API_KEY)' http://localhost:$($valores.APP_PORT)/v1/reconciliation"
}

# Confere a API de ponta a ponta (validate/validate.mjs); sobe a stack antes, se preciso.
function Invoke-Validate {
    if (-not (Get-Command node -ErrorAction SilentlyContinue)) {
        Stop-ComErro "Node.js não encontrado (a validação usa Node 20+). Instale com 'winget install OpenJS.NodeJS.LTS' e abra outro terminal."
    }
    $valores = Read-DevEnv
    $url = "http://localhost:$($valores.APP_PORT)"
    try {
        Invoke-WebRequest -UseBasicParsing -TimeoutSec 5 "$url/actuator/health/readiness" | Out-Null
    } catch {
        Start-Stack
    }
    $argumentos = @('validate/validate.mjs', '--base-url', $url, '--key', $valores.DEV_API_KEY)
    & node @argumentos
    exit $LASTEXITCODE
}

switch ($Acao) {
    'Up' { Start-Stack }
    'Validate' { Invoke-Validate }
    'Down' { Test-Docker; docker compose down }
    'Reset' {
        Test-Docker
        if (-not $Sim) {
            $resposta = Read-Host 'Isto apaga o banco local (volume). Continuar? [s/N]'
            if ($resposta -notmatch '^[sS]$') { Write-Host 'Cancelado.'; exit 0 }
        }
        docker compose down -v
        Start-Stack
    }
    'Logs' { Test-Docker; docker compose logs -f --tail=200 }
    'Status' {
        Test-Docker
        $valores = Read-DevEnv
        docker compose ps
        try {
            Invoke-WebRequest -UseBasicParsing -TimeoutSec 3 "http://localhost:$($valores.APP_PORT)/actuator/health/readiness" | Out-Null
            Write-Host "Saúde: OK (http://localhost:$($valores.APP_PORT)/actuator/health)"
        } catch {
            Write-Host 'Saúde: fora do ar'
        }
    }
}
