# Kubernetes 에 모니터링 설치 (10-5a 로컬 / 10-5b AWS, 2026-12-08 결정: kube-prometheus-stack Helm). 여러 번 실행해도 된다(설정 바꾼 뒤 다시 실행 = 갱신).
#   로컬: powershell -ExecutionPolicy Bypass -File infra/k8s/monitoring-setup.ps1
#   AWS : powershell -ExecutionPolicy Bypass -File infra/k8s/monitoring-setup.ps1 -Target aws   (values-local.yaml 위에 values-aws.yaml 을 덧붙임)
#   먼저: 앱이 떠 있어야 수집할 것이 있다 (로컬 local-setup.ps1 → kubectl apply -k infra/k8s/overlays/local / AWS aws-setup.ps1)
#   지우기: helm uninstall monitoring -n monitoring; kubectl delete -k infra/k8s/monitoring (데이터 PVC 는 남음 — kubectl delete pvc -n monitoring --all)
#           AWS 는 aws-teardown.ps1 이 모니터링·PVC(EBS)까지 지운다
#
# 하는 일 (네임스페이스 monitoring)
#   1. Secret grafana-admin      — infra/.env 의 GRAFANA_ADMIN_PASSWORD (compose 와 같은 값)
#   2. Secret alertmanager-coupon-rush — infra/monitoring/alertmanager/alertmanager.yml 원본 (compose 와 같은 파일)
#   3. ConfigMap coupon-rush-dashboards — infra/monitoring/grafana/dashboards/*.json 원본. 라벨 grafana_dashboard=1 → Grafana sidecar 가 읽음
#   4. helm upgrade --install (values-local.yaml [+ values-aws.yaml]) — Prometheus Operator·Prometheus·Alertmanager·Grafana·kube-state-metrics + CRD
#   5. PrometheusRule coupon-rush — infra/monitoring/prometheus/rules/coupon-rush.rules.yml 원본을 감싼 것 (CRD 가 생긴 뒤라 helm 다음)
#   6. kubectl apply -k infra/k8s/monitoring — PodMonitor (우리 앱 4개 수집)
#
# 왜 스크립트인가: Kustomize 는 자기 폴더 밖 파일(infra/monitoring/)을 못 읽는다. 복사본을 두면 compose 와 어긋나므로 원본으로 만든다(local-setup.ps1 의 postgres-init 과 같은 방식)
# ⚠ 이 파일은 BOM 있는 UTF-8 로 저장한다 (PowerShell 5.1 은 BOM 이 없으면 한글을 ANSI 로 읽어 깨진다)
# ⚠ 한글이 든 파일은 PowerShell 파이프(|)로 kubectl 에 넘기지 않는다 — 5.1 은 파이프에서 콘솔 인코딩으로 바꿔 한글이 ?로 깨진다.
#    그래서 dry-run | apply 대신 "지우고 다시 만들기"로, PrometheusRule 은 UTF-8 임시 파일로 넘긴다
param([ValidateSet('local', 'aws')] [string] $Target = 'local')
$ErrorActionPreference = 'Stop'

# AWS 는 aws-setup/teardown 과 같은 안전 확인(AWS 로그인 + kubectl 이 EKS coupon-rush 인지)을 쓴다.
# ⚠ 아래 변수보다 먼저 dot-source 한다 — PowerShell 변수 이름은 대소문자를 안 가려서 aws-common 의 $Namespace(coupon-rush)가 $namespace(monitoring)를 덮는다
if ($Target -eq 'aws') { . (Join-Path $PSScriptRoot 'aws-common.ps1') }

$namespace   = 'monitoring'
$release      = 'monitoring'
$chart        = 'prometheus-community/kube-prometheus-stack'
$chartVersion = '94.5.0'      # 올릴 때: helm search repo prometheus-community/kube-prometheus-stack → 값 차이 확인(helm show values) 후 여기만 바꾼다

$k8sDir     = $PSScriptRoot                     # infra/k8s/
$infra      = Split-Path -Parent $k8sDir        # infra/
$monitoring = Join-Path $infra 'monitoring'
$envFile    = Join-Path $infra '.env'

# 네이티브 명령(kubectl·helm)을 실행하고 종료 코드로 성공을 판단한다.
# PowerShell 5.1 은 Stop 설정에서 네이티브 명령의 stderr(경고 포함)를 오류로 바꿔 멈출 수 있어서, 실행하는 동안만 Continue 로 둔다
function Invoke-Native([string] $what, [scriptblock] $command) {
    $saved = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try { & $command; $code = $LASTEXITCODE } finally { $ErrorActionPreference = $saved }
    if ($code -ne 0) { throw "$what 실패 (종료 코드 $code)" }
}

# 0. 고른 대상과 kubectl 이 가리키는 클러스터가 같은지 — 로컬 설정을 EKS 에(또는 반대로) 까는 사고를 막는다
if ($Target -eq 'aws') {
    $null = Assert-EksContext
    # Prometheus PVC 가 gp3 를 이름으로 찾는다(values-aws.yaml) — overlays/aws 를 안 깔았으면 PVC 가 Pending 이 되어 helm --wait 가 10분 뒤 실패한다
    if (-not (kubectl get storageclass gp3 --ignore-not-found -o name)) { throw 'StorageClass gp3 가 없습니다. 먼저 aws-setup.ps1 (overlays/aws 적용)' }
} else {
    $context = (kubectl config current-context).Trim()
    if ($context -ne 'docker-desktop') { throw "지금 kubectl 문맥이 '$context' 입니다. 로컬은 docker-desktop 에서만 실행합니다 (kubectl config use-context docker-desktop). EKS 면 -Target aws" }
}

# .env 에서 Grafana 비밀번호 (local-setup.ps1 과 같은 읽기 규칙)
if (-not (Test-Path $envFile)) { throw "infra/.env 가 없습니다 (infra/.env.example 을 복사해 값을 채우세요)" }
$grafanaPassword = $null
foreach ($line in Get-Content -Encoding UTF8 $envFile) {
    if ($line -match '^\s*GRAFANA_ADMIN_PASSWORD\s*=\s*(.*?)\s*$') { $grafanaPassword = $Matches[1].Trim('"').Trim("'") }
}
if ([string]::IsNullOrWhiteSpace($grafanaPassword)) { throw 'infra/.env 에 GRAFANA_ADMIN_PASSWORD 를 설정하세요 (기본 admin/admin 으로 열지 않기 위해)' }

# 1. 네임스페이스 (없을 때만 — kustomization 에 넣지 않는 이유는 CLAUDE.md 주의사항: delete -k 가 PVC 까지 지움)
if (-not (kubectl get namespace $namespace --ignore-not-found -o name)) {
    Invoke-Native '네임스페이스 생성' { kubectl create namespace $namespace }
}

# 지우고 다시 만든다(한글 파일을 파이프로 넘기지 않으려고). 잠깐 비는 사이 sidecar·operator 는 다음 확인 때 다시 읽는다
function Reset-Object([string] $kind, [string] $name, [scriptblock] $create) {
    Invoke-Native "$kind $name 삭제" { kubectl delete $kind $name -n $namespace --ignore-not-found }
    Invoke-Native "$kind $name 생성" $create
}

# 2. Grafana 관리자 — 값은 명령줄이 아니라 임시 파일로(프로세스 목록에 비밀번호가 보이지 않게). 비밀번호를 바꾸면 Grafana Pod 재시작 필요
$tmp = [IO.Path]::GetTempFileName()
try {
    [IO.File]::WriteAllLines($tmp, [string[]] @('admin-user=admin', "admin-password=$grafanaPassword"), (New-Object Text.UTF8Encoding($false)))
    Reset-Object 'secret' 'grafana-admin' { kubectl create secret generic grafana-admin -n $namespace "--from-env-file=$tmp" }
} finally { Remove-Item $tmp -Force }

# 3. Alertmanager 설정 — Operator 는 Secret 의 키 alertmanager.yaml 을 설정으로 읽는다
$alertmanagerFile = Join-Path $monitoring 'alertmanager/alertmanager.yml'
Reset-Object 'secret' 'alertmanager-coupon-rush' { kubectl create secret generic alertmanager-coupon-rush -n $namespace "--from-file=alertmanager.yaml=$alertmanagerFile" }

# 4. 대시보드 — 폴더 안 JSON 파일마다 키 하나. 화면에서 고친 것은 JSON 으로 Export 해서 원본에 옮긴 뒤 이 스크립트를 다시 실행
$dashboardDir = Join-Path $monitoring 'grafana/dashboards'
Reset-Object 'configmap' 'coupon-rush-dashboards' { kubectl create configmap coupon-rush-dashboards -n $namespace "--from-file=$dashboardDir" }
Invoke-Native '대시보드 라벨' { kubectl label configmap coupon-rush-dashboards -n $namespace grafana_dashboard=1 --overwrite }
Invoke-Native '대시보드 폴더' { kubectl annotate configmap coupon-rush-dashboards -n $namespace 'grafana_folder=Coupon Rush' --overwrite }

# 5. Helm 차트 — 저장소가 없으면 추가. --wait: Pod 가 준비될 때까지 기다림(이미지 첫 내려받기는 몇 분)
Invoke-Native 'helm 저장소 추가' { helm repo add prometheus-community https://prometheus-community.github.io/helm-charts --force-update }
Invoke-Native 'helm 저장소 갱신' { helm repo update prometheus-community }
# AWS 는 로컬 값 위에 다른 것만 덧붙인다(뒤 -f 가 이김) — 두 파일이 같은 설정을 따로 들고 있다가 어긋나지 않게
$valueArgs = @('-f', (Join-Path $k8sDir 'monitoring/values-local.yaml'))
if ($Target -eq 'aws') { $valueArgs += @('-f', (Join-Path $k8sDir 'monitoring/values-aws.yaml')) }
Invoke-Native 'helm 설치' { helm upgrade --install $release $chart --version $chartVersion -n $namespace @valueArgs --wait --timeout 10m }

# 6. 우리 알림 규칙 — 원본 파일(groups: ...)을 PrometheusRule 의 spec 아래로 들여쓴다. UTF-8(BOM 없음) 임시 파일로 apply
$rulesFile = Join-Path $monitoring 'prometheus/rules/coupon-rush.rules.yml'
$ruleLines = @(
    'apiVersion: monitoring.coreos.com/v1',
    'kind: PrometheusRule',
    'metadata:',
    '  name: coupon-rush',
    "  namespace: $namespace",
    '  labels:',
    '    app.kubernetes.io/part-of: coupon-rush',
    'spec:'
) + (Get-Content -Encoding UTF8 $rulesFile | ForEach-Object { if ($_.Trim().Length -eq 0) { '' } else { "  $_" } })
$tmp = [IO.Path]::Combine([IO.Path]::GetTempPath(), 'coupon-rush-prometheusrule.yaml')
try {
    [IO.File]::WriteAllLines($tmp, [string[]] $ruleLines, (New-Object Text.UTF8Encoding($false)))
    Invoke-Native 'PrometheusRule 적용' { kubectl apply -f $tmp }
} finally { Remove-Item $tmp -Force -ErrorAction SilentlyContinue }

# 7. 수집 대상 (PodMonitor)
Invoke-Native 'PodMonitor 적용' { kubectl apply -k (Join-Path $k8sDir 'monitoring') }

Write-Host ''
Write-Host "모니터링 설치 완료 ($Target, 네임스페이스 $namespace). 화면은 port-forward 로만 연다(게이트웨이에 안 붙임):"
Write-Host '  Grafana      : kubectl port-forward -n monitoring svc/monitoring-grafana 3000:80                      → http://localhost:3000 (admin / GRAFANA_ADMIN_PASSWORD)'
Write-Host '  Prometheus   : kubectl port-forward -n monitoring svc/monitoring-kube-prometheus-prometheus 9090      → http://localhost:9090 (Status → Targets)'
Write-Host '  Alertmanager : kubectl port-forward -n monitoring svc/monitoring-kube-prometheus-alertmanager 9093    → http://localhost:9093'
Write-Host '  (compose 모니터링이 같은 포트를 쓰면 먼저 끈다: cd infra; docker compose --profile monitoring stop)'
