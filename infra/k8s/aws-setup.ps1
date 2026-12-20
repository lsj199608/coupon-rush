# AWS EKS 채우기 (8-7 5단계) — 클러스터가 이미 있어야 한다: eksctl create cluster -f infra/eks/cluster.yaml (사람이 확인하고 실행)
#   powershell -ExecutionPolicy Bypass -File infra/k8s/aws-setup.ps1            (처음: 이미지 빌드·push 포함, 10~20분)
#   powershell -ExecutionPolicy Bypass -File infra/k8s/aws-setup.ps1 -SkipBuild (이미지가 그대로면 빌드·push 건너뜀)
# 여러 번 실행해도 된다 (없으면 만들고 있으면 갱신). 순서·이유는 docs/aws-deploy.md "실행 순서"
#   0 안전 확인 → 1 ECR + 이미지 → 2 Secret·ConfigMap(local-setup.ps1) → 3 Load Balancer Controller·cert-manager
#   → 4 overlays/aws 적용 → 5 NLB IP 를 DuckDNS 에 → 6 인증서(백업 되돌리기 또는 새 발급)
# ⚠ 요금: 이 스크립트가 ECR 저장소를 만들고 NLB 가 생긴다 (클러스터 자체는 이미 켜진 상태). 다 쓰면 aws-teardown.ps1
# ⚠ 이 파일은 BOM 있는 UTF-8 로 저장한다
param([switch] $SkipBuild)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'aws-common.ps1')

# PowerShell 5.1 의 기본 인코딩(ASCII)이면 kubectl 출력·입력의 한글이 ? 로 깨진다 (nginx 설정 ConfigMap 의 주석 등)
[Console]::OutputEncoding = $Utf8NoBom
$OutputEncoding = $Utf8NoBom
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

# ── 0. 안전 확인 ────────────────────────────────────────────────
Write-Step '0. 안전 확인 (AWS 로그인, kubectl 문맥 = EKS, .env)'
$account = Assert-EksContext
$envValues = Read-EnvFile
$duckToken = $envValues['DUCKDNS_TOKEN']
if ([string]::IsNullOrWhiteSpace($duckToken)) { throw 'infra/.env 에 DUCKDNS_TOKEN 을 넣으세요 (duckdns.org 로그인 화면의 token)' }
$registry = "$account.dkr.ecr.$Region.amazonaws.com"

Push-Location $RepoRoot
try {
    # ── 1. ECR 저장소 + 이미지 ──────────────────────────────────
    Write-Step '1. ECR 저장소 + 이미지 빌드·push'
    # 같은 태그(aws)를 다시 push 하면 예전 이미지는 태그 없는 이미지가 된다 → 하루 뒤 지워 저장 요금이 쌓이지 않게
    $policyFile = Join-Path ([IO.Path]::GetTempPath()) 'coupon-rush-ecr-lifecycle.json'
    [IO.File]::WriteAllText($policyFile, '{"rules":[{"rulePriority":1,"description":"untagged 1 day","selection":{"tagStatus":"untagged","countType":"sinceImagePushed","countUnit":"days","countNumber":1},"action":{"type":"expire"}}]}', $Utf8NoBom)
    foreach ($name in $AppImages + 'frontend' + 'embedding-service') {
        $repo = "coupon-rush/$name"
        if (-not (Get-NativeOutput { aws ecr describe-repositories --repository-names $repo --query 'repositories[0].repositoryName' --output text })) {
            Invoke-Native "ECR 저장소 $repo 생성" { aws ecr create-repository --repository-name $repo --image-scanning-configuration scanOnPush=true --output text --query 'repository.repositoryUri' }
        }
        Invoke-Native "ECR 수명 규칙 $repo" { aws ecr put-lifecycle-policy --repository-name $repo --lifecycle-policy-text "file://$($policyFile -replace '\\','/')" --output text --query 'repositoryName' }
    }
    Remove-Item $policyFile -Force

    if ($SkipBuild) {
        Write-Host '-SkipBuild: 빌드·push 건너뜀 (ECR 의 :aws 이미지를 그대로 쓴다)'
    } else {
        # EKS 노드가 x86(m7i-flex) 이라 linux/amd64 로 고정. 빌드는 평소 Docker 설정으로 (기본 이미지는 공개라 로그인 불필요)
        $tags = @()
        foreach ($m in $AppImages) {
            $tag = "$registry/coupon-rush/${m}:aws"
            Invoke-Native "$m 이미지 빌드" { docker build --platform linux/amd64 -f "backend/$m/Dockerfile" -t $tag backend }
            $tags += $tag
        }
        $tag = "$registry/coupon-rush/frontend:aws"
        Invoke-Native 'frontend 이미지 빌드' { docker build --platform linux/amd64 -t $tag frontend }
        $tags += $tag
        $tag = "$registry/coupon-rush/embedding-service:aws"   # Python + 모델 (7단계 E5, 1.35GB)
        Invoke-Native 'embedding-service 이미지 빌드' { docker build --platform linux/amd64 -t $tag embedding-service }
        $tags += $tag

        # ECR push 는 임시 Docker 설정 폴더에서, docker login 없이 (2026-12-02 이 PC에서 겪음):
        # ① Docker Desktop 은 로그인 정보를 Windows 자격 증명 관리자(credsStore desktop)에 넣는데 ECR 토큰이 그 크기 제한보다 길어
        #    "error saving credentials ... The stub received bad data" 로 실패
        # ② credsStore 를 뺀 설정에서도 `docker login` 은 엔진을 거치며 400 Bad Request (aws login 임시 자격 증명이라 토큰이 4천 자 넘게 김 —
        #    같은 토큰으로 레지스트리 /v2/ 직접 호출은 200)
        # → ECR 이 주는 authorizationToken(= base64 "AWS:비밀번호", docker config 의 auth 형식 그대로)을 임시 config.json 에 바로 넣는다.
        #   PC 전역 설정(~/.docker/config.json)은 건드리지 않고, 토큰(12시간)은 끝나면 폴더째 지운다. 엔진 주소는 지금 컨텍스트에서 가져온다(임시 폴더엔 컨텍스트가 없음)
        $dockerHost = Get-NativeOutput { docker context inspect --format '{{.Endpoints.docker.Host}}' }
        if (-not $dockerHost) { throw 'Docker 엔진 주소를 읽지 못했습니다 (Docker Desktop 실행 확인)' }
        $ecrAuth = Get-NativeOutput { aws ecr get-authorization-token --query 'authorizationData[0].authorizationToken' --output text }
        if (-not $ecrAuth) { throw 'ECR 인증 토큰을 받지 못했습니다 (aws login 확인)' }
        $tempDockerConfig = Join-Path ([IO.Path]::GetTempPath()) ("coupon-rush-docker-" + [guid]::NewGuid().ToString('N'))
        New-Item -ItemType Directory -Path $tempDockerConfig | Out-Null
        $prevConfig = $env:DOCKER_CONFIG; $prevHost = $env:DOCKER_HOST
        try {
            [IO.File]::WriteAllText((Join-Path $tempDockerConfig 'config.json'),
                (@{ auths = @{ $registry = @{ auth = "$ecrAuth".Trim() } } } | ConvertTo-Json -Depth 4 -Compress), $Utf8NoBom)
            $env:DOCKER_CONFIG = $tempDockerConfig; $env:DOCKER_HOST = "$dockerHost".Trim()
            foreach ($t in $tags) { Invoke-Native "$($t.Split('/')[-1]) 이미지 push" { docker push $t } }
        } finally {
            $env:DOCKER_CONFIG = $prevConfig; $env:DOCKER_HOST = $prevHost
            Remove-Item -Recurse -Force $tempDockerConfig -ErrorAction SilentlyContinue
        }
    }

    # ── 2. 네임스페이스·Secret·ConfigMap ────────────────────────
    Write-Step '2. 네임스페이스·Secret·postgres-init (local-setup.ps1 — 지금 kubectl 문맥 = EKS)'
    & (Join-Path $PSScriptRoot 'local-setup.ps1') -NoNextHint

    # ── 3. 컨트롤러 설치 ────────────────────────────────────────
    # 둘 다 웹훅(요청 검사)을 건다 → **준비되기 전에** Service·Certificate 를 만들면 "failed calling webhook" 으로 실패. 그래서 준비까지 기다린다
    Write-Step "3-1. AWS Load Balancer Controller (Helm 차트 $LbcChartVersion)"
    $vpcId = Get-NativeOutput { aws eks describe-cluster --name $ClusterName --query cluster.resourcesVpcConfig.vpcId --output text }
    Invoke-Native 'Helm 저장소 eks' { helm repo add eks https://aws.github.io/eks-charts --force-update }
    # ServiceAccount 는 eksctl 이 Pod Identity 와 함께 만들었다 (cluster.yaml iam.podIdentityAssociations) → 차트가 만들지 않게
    # replicaCount 1: 기본 2 — 학습용이라 자원 절약
    Invoke-Native 'Load Balancer Controller 설치' {
        helm upgrade --install aws-load-balancer-controller eks/aws-load-balancer-controller -n kube-system --version $LbcChartVersion `
            --set clusterName=$ClusterName --set region=$Region --set vpcId=$vpcId `
            --set serviceAccount.create=false --set serviceAccount.name=aws-load-balancer-controller `
            --set replicaCount=1 --wait --timeout 5m
    }

    Write-Step "3-2. cert-manager $CertManagerVersion"
    Invoke-Native 'cert-manager 설치' { kubectl apply -f "https://github.com/cert-manager/cert-manager/releases/download/$CertManagerVersion/cert-manager.yaml" }
    Invoke-Native 'cert-manager 준비 대기' { kubectl wait --for=condition=Available deployment --all -n cert-manager --timeout=300s }

    # ── 4. 앱·데이터 저장소·게이트웨이 ──────────────────────────
    Write-Step '4. overlays/aws 적용 (ACCOUNT_ID → 실제 계정 ID)'
    # 출력은 파일로 받는다 — PowerShell 파이프를 거치면 한글이 깨질 수 있다
    $rendered = Join-Path ([IO.Path]::GetTempPath()) 'coupon-rush-aws.yaml'
    Invoke-Native 'kustomize' { kubectl kustomize (Join-Path $PSScriptRoot 'overlays/aws') -o $rendered }
    $yaml = [IO.File]::ReadAllText($rendered, $Utf8NoBom).Replace('ACCOUNT_ID', $account)
    [IO.File]::WriteAllText($rendered, $yaml, $Utf8NoBom)
    try {
        Invoke-Native 'overlays/aws 적용' { kubectl apply -f $rendered }
    } finally {
        Remove-Item $rendered -Force
    }
    Invoke-Native '게이트웨이 준비 대기' { kubectl rollout status deploy/gateway -n $Namespace --timeout=300s }

    # ── 5. NLB → DuckDNS ────────────────────────────────────────
    Write-Step '5. NLB 주소 → DuckDNS'
    $lbHost = $null
    for ($i = 0; $i -lt 60 -and -not $lbHost; $i++) {
        $lbHost = Get-NativeOutput { kubectl get svc gateway -n $Namespace -o 'jsonpath={.status.loadBalancer.ingress[0].hostname}' }
        if (-not $lbHost) { Start-Sleep -Seconds 5 }
    }
    if (-not $lbHost) { throw 'NLB 주소가 5분 안에 안 생겼습니다 → kubectl describe svc gateway -n coupon-rush, kubectl logs -n kube-system deploy/aws-load-balancer-controller' }
    Write-Host "NLB: $lbHost"

    # NLB 이름이 DNS 에 퍼지는 데 몇 분 걸린다. 캐시를 피하려고 공용 DNS(8.8.8.8)에 직접 묻는다
    # NLB 는 AZ 마다 IP 가 하나씩(2개)인데 DuckDNS 는 IPv4 를 하나만 받는다 → 첫 번째 (그 AZ 장애면 끊김 — 학습용 한계)
    $lbIp = $null
    for ($i = 0; $i -lt 60 -and -not $lbIp; $i++) {
        try { $lbIp = (Resolve-DnsName $lbHost -Type A -Server 8.8.8.8 -DnsOnly -ErrorAction Stop | Where-Object IPAddress | Select-Object -First 1).IPAddress } catch { }
        if (-not $lbIp) { Start-Sleep -Seconds 5 }
    }
    if (-not $lbIp) { throw "NLB 주소($lbHost)가 5분 안에 DNS 에 안 나옵니다. 잠시 뒤 -SkipBuild 로 다시 실행하세요" }

    # 토큰이 들어간 주소는 출력하지 않는다
    $answer = Invoke-RestMethod -Uri "https://www.duckdns.org/update?domains=$DuckDnsName&token=$duckToken&ip=$lbIp" -TimeoutSec 20
    if ("$answer".Trim() -ne 'OK') { throw "DuckDNS 갱신 실패(응답 $answer) — DUCKDNS_TOKEN 과 도메인 이름($DuckDnsName)을 확인하세요" }
    Write-Host "DuckDNS: $Domain → $lbIp"

    # Let's Encrypt 가 새 IP 를 보게 될 때까지 (DuckDNS TTL 60초)
    $seen = $null
    for ($i = 0; $i -lt 36 -and $seen -ne $lbIp; $i++) {
        try { $seen = (Resolve-DnsName $Domain -Type A -Server 8.8.8.8 -DnsOnly -ErrorAction Stop | Where-Object IPAddress | Select-Object -First 1).IPAddress } catch { }
        if ($seen -ne $lbIp) { Start-Sleep -Seconds 5 }
    }
    if ($seen -ne $lbIp) { Write-Warning "공용 DNS 가 아직 옛 주소($seen)를 봅니다 — 인증서 발급이 늦어질 수 있습니다" }

    # ── 6. 인증서 ───────────────────────────────────────────────
    Write-Step '6. 인증서 (gateway-tls)'
    if (Test-Path $CertBackupFile) {
        # cert-manager 가 붙인 표시(발급자·도메인)가 함께 있어서, 맞으면 새로 발급하지 않는다 (주 5회 한도 아낌)
        Write-Host "백업 되돌리기: $CertBackupFile"
        Invoke-Native '인증서 백업 되돌리기' { kubectl apply -f $CertBackupFile }
    } else {
        Write-Host '백업 없음 → Let''s Encrypt 에서 새로 발급'
    }
    # cert-manager 웹훅이 Available 직후 몇 초간 응답하지 않을 수 있어 몇 번 다시 시도
    $issuers = Join-Path $PSScriptRoot 'aws/cert-manager'
    for ($i = 1; ; $i++) {
        $prev = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
        kubectl apply -k $issuers
        $ErrorActionPreference = $prev
        if ($LASTEXITCODE -eq 0) { break }
        if ($i -ge 6) { throw '발급자·Certificate 적용 실패 (cert-manager 웹훅) → kubectl get pods -n cert-manager' }
        Start-Sleep -Seconds 10
    }

    $prev = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
    kubectl wait --for=condition=Ready certificate/gateway-tls -n $Namespace --timeout=600s
    $certReady = ($LASTEXITCODE -eq 0)
    $ErrorActionPreference = $prev
    if (-not $certReady) {
        Write-Warning "인증서가 10분 안에 준비되지 않았습니다. 원인 보기:`n  kubectl describe certificate gateway-tls -n coupon-rush`n  kubectl describe challenges -n coupon-rush`n  kubectl logs -n cert-manager deploy/cert-manager"
    } else {
        # gateway 가 Secret 이 생기기 "전에" 떴으면 인증서 폴더가 빈 채로 남는다 (2026-12-02 첫 배포에서 겪음 — optional Secret 볼륨은
        # 나중에 생긴 Secret 을 채워 주지 않았다. 이미 있는 Secret 의 갱신은 반영됨). 파일이 없을 때만 gateway 를 다시 띄운다
        $hasCert = Get-NativeOutput { kubectl exec deploy/gateway -n $Namespace -- ls /etc/nginx/tls/tls.crt }
        if (-not $hasCert) {
            Write-Host 'gateway 에 인증서 파일이 아직 없음 → 다시 시작'
            Invoke-Native 'gateway 다시 시작' { kubectl rollout restart deploy/gateway -n $Namespace }
            Invoke-Native 'gateway 준비 대기' { kubectl rollout status deploy/gateway -n $Namespace --timeout=300s }
        }
    }
} finally {
    Pop-Location
}

$issuer = Get-NativeOutput { kubectl get certificate gateway-tls -n $Namespace -o 'jsonpath={.spec.issuerRef.name}' }
Write-Host ''
Write-Host "완료 → https://$Domain" -ForegroundColor Green
if ($issuer -eq 'letsencrypt-staging') {
    Write-Host '  지금 인증서는 staging(연습용)이라 브라우저가 "안전하지 않음"을 띄웁니다. 발급 흐름이 맞으면'
    Write-Host '  infra/k8s/aws/cert-manager/certificate.yaml 의 issuerRef.name 을 letsencrypt-prod 로 바꾸고 -SkipBuild 로 다시 실행'
}
Write-Host "  OAuth 콘솔(카카오·네이버·구글)에 https://$Domain/login/oauth2/code/{kakao|naver|google} 등록 (처음 한 번)"
Write-Host '  관리자: 로그인 후 kubectl exec -it postgres-0 -n coupon-rush -- psql -U <POSTGRES_USER> -d <POSTGRES_DB> → UPDATE users SET role=''ADMIN'' WHERE id=…;'
Write-Host '  ⚠ 켜 둔 동안 시간당 약 $0.35~0.40 — 다 쓰면: powershell -ExecutionPolicy Bypass -File infra/k8s/aws-teardown.ps1' -ForegroundColor Yellow
