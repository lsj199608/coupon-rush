# aws-setup.ps1 / aws-teardown.ps1 가 같이 쓰는 값·함수 (8-7 5단계). 직접 실행하지 않고 두 스크립트가 dot-source 한다.
# ⚠ 이 파일은 BOM 있는 UTF-8 로 저장한다 (PowerShell 5.1 은 BOM 이 없으면 한글을 ANSI 로 읽어 깨진다)

# infra/eks/cluster.yaml 과 같은 값 — 바꾸면 함께
$ClusterName  = 'coupon-rush'
$Region       = 'ap-southeast-2'
$Namespace    = 'coupon-rush'
$MonitoringNamespace = 'monitoring'                # 10-5b monitoring-setup.ps1 -Target aws — teardown 이 이 디스크(EBS)도 지운다
$DuckDnsName  = 'couponrush'                       # couponrush.duckdns.org — overlays/aws·certificate.yaml 과 같게
$Domain       = "$DuckDnsName.duckdns.org"
$AppImages    = @('coupon-api', 'llm-service', 'mcp-server', 'web-chat-service', 'coupon-batch')   # backend/{모듈}/Dockerfile
$CertManagerVersion = 'v1.21.3'                    # 2026-11-29 최신 (GitHub releases)
$LbcChartVersion    = '3.7.0'                      # eks/aws-load-balancer-controller, 앱 v3.7.0 (2026-11-29 최신)

# 인증서 백업은 저장소 **밖** — 개인 키라 실수로 git 에 올라가면 안 된다 (Let's Encrypt 같은 도메인 주 5회 한도 때문에 클러스터를 다시 만들 때 되돌린다)
$CertBackupDir  = Join-Path $env:USERPROFILE '.coupon-rush'
$CertBackupFile = Join-Path $CertBackupDir 'gateway-tls.json'

$RepoRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)   # infra/k8s → 저장소 루트
$Utf8NoBom = New-Object Text.UTF8Encoding($false)

$env:AWS_PAGER = ''          # aws CLI 가 결과를 less 로 띄워 스크립트가 멈추지 않게
$env:AWS_REGION = $Region

# 네이티브 명령(kubectl·aws·docker·helm) 실행. PowerShell 5.1 은 Stop 설정에서 네이티브 명령의 stderr(진행 메시지 포함)를 오류로 바꿔 멈추므로
# 실행하는 동안만 Continue 로 두고, 성공 여부는 종료 코드로 판단한다.
function Invoke-Native([string] $what, [scriptblock] $block) {
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try { & $block } finally { $ErrorActionPreference = $prev }
    if ($LASTEXITCODE -ne 0) { throw "$what 실패 (종료 코드 $LASTEXITCODE)" }
}

# 결과(stdout)를 받아야 하는 네이티브 명령. 실패하면 $null (호출하는 쪽이 판단)
function Get-NativeOutput([scriptblock] $block) {
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try { $out = & $block 2>$null } finally { $ErrorActionPreference = $prev }
    if ($LASTEXITCODE -ne 0) { return $null }
    $out
}

function Write-Step([string] $text) { Write-Host ""; Write-Host "==> $text" -ForegroundColor Cyan }

# infra/.env 읽기 (local-setup.ps1 과 같은 규칙: KEY=VALUE 줄만, 주석·빈 줄 무시, 양끝 따옴표 제거)
function Read-EnvFile {
    $envFile = Join-Path $RepoRoot 'infra/.env'
    if (-not (Test-Path $envFile)) { throw "infra/.env 가 없습니다 (infra/.env.example 을 복사해 값을 채우세요)" }
    $values = @{}
    foreach ($line in Get-Content -Encoding UTF8 $envFile) {
        if ($line -match '^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*?)\s*$') { $values[$Matches[1]] = $Matches[2].Trim('"').Trim("'") }
    }
    $values
}

# 안전장치: AWS 로그인 + kubectl 이 **EKS coupon-rush** 를 가리키는지. docker-desktop 같은 다른 클러스터면 멈춘다
# (local-setup.ps1·kubectl apply 는 지금 문맥의 클러스터에 적용되므로, 로컬 클러스터에 AWS 설정을 넣거나 지우는 사고를 막는다)
function Assert-EksContext {
    $account = Get-NativeOutput { aws sts get-caller-identity --query Account --output text }
    if (-not $account) { throw "AWS 에 로그인되어 있지 않습니다 → aws login --region $Region" }

    $status = Get-NativeOutput { aws eks describe-cluster --name $ClusterName --query cluster.status --output text }
    if (-not $status) { throw "EKS 클러스터 $ClusterName 이 없습니다 ($Region). 먼저: eksctl create cluster -f infra/eks/cluster.yaml" }
    if ($status -ne 'ACTIVE') { throw "EKS 클러스터 상태가 $status 입니다 (ACTIVE 여야 함)" }

    # kubeconfig 의 클러스터 이름: eksctl 이 쓰면 {이름}.{리전}.eksctl.io, aws eks update-kubeconfig 가 쓰면 ARN
    $account = $account.Trim()
    $accepted = @("$ClusterName.$Region.eksctl.io", "arn:aws:eks:${Region}:${account}:cluster/$ClusterName")
    $current = Get-NativeOutput { kubectl config view --minify -o 'jsonpath={.clusters[0].name}' }
    if ($accepted -notcontains $current) {
        throw "kubectl 이 '$current' 를 가리킵니다 (EKS $ClusterName 이어야 함).`n  → eksctl utils write-kubeconfig --cluster $ClusterName --region $Region"
    }
    Write-Host "AWS 계정 확인, kubectl → $current" -ForegroundColor DarkGray
    $account
}
