# AWS EKS 지우기 (8-7 5단계) — 백업 → NLB·EBS 를 먼저 지우고 → 클러스터 삭제 → 남은 것 확인
#   powershell -ExecutionPolicy Bypass -File infra/k8s/aws-teardown.ps1
# 순서가 중요하다. NLB 는 Load Balancer Controller 가, EBS 디스크는 EBS CSI 드라이버가 "대신" 만들고 지운다 —
# 둘 다 클러스터 안에 있으므로 **클러스터를 먼저 지우면 지워 줄 주체가 사라져 NLB·디스크가 AWS 에 남고 요금이 계속 나간다.**
#   (StatefulSet PVC 는 Retain(8-2)이라 Pod 를 지워도 남는다 → 여기서 직접 지운다. DB 는 매번 새로 — docs/aws-deploy.md)
#   모니터링(10-5b, 네임스페이스 monitoring)을 깔았으면 그 Prometheus 디스크(EBS)도 같이 지운다 — 안 깔았으면 그냥 넘어감
# ECR 이미지는 남긴다 (월 수십 센트, 다음에 -SkipBuild 로 바로 쓰려고). 다 지우려면 맨 아래 안내
# ⚠ 이 파일은 BOM 있는 UTF-8 로 저장한다
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'aws-common.ps1')
[Console]::OutputEncoding = $Utf8NoBom

# ── 0. 안전 확인 ────────────────────────────────────────────────
Write-Step '0. 안전 확인 (AWS 로그인, kubectl 문맥 = EKS)'
$null = Assert-EksContext

# ── 1. 인증서 백업 (저장소 밖) ──────────────────────────────────
Write-Step "1. 인증서 백업 → $CertBackupFile"
$secretJson = Get-NativeOutput { kubectl get secret gateway-tls -n $Namespace -o json --ignore-not-found }
if ($secretJson) {
    $secret = ($secretJson -join "`n") | ConvertFrom-Json
    # 다른 클러스터에 되돌릴 수 있게 이 클러스터에서만 의미 있는 값은 뺀다 (cert-manager 표시 annotations·labels 는 남김)
    foreach ($p in 'uid', 'resourceVersion', 'creationTimestamp', 'managedFields', 'ownerReferences') { $secret.metadata.PSObject.Properties.Remove($p) }
    New-Item -ItemType Directory -Force $CertBackupDir | Out-Null
    [IO.File]::WriteAllText($CertBackupFile, ($secret | ConvertTo-Json -Depth 20), $Utf8NoBom)
    Write-Host '백업함 (개인 키 포함 — 이 파일은 git·메신저에 올리지 말 것)'
} else {
    Write-Host '인증서 Secret 없음 → 건너뜀'
}

# ── 2. gateway Service → NLB 삭제 ───────────────────────────────
Write-Step '2. gateway Service 삭제 → NLB 가 사라질 때까지'
$lbHost = Get-NativeOutput { kubectl get svc gateway -n $Namespace -o 'jsonpath={.status.loadBalancer.ingress[0].hostname}' --ignore-not-found }
Invoke-Native 'gateway Service 삭제' { kubectl delete svc gateway -n $Namespace --ignore-not-found --wait=true }
if ($lbHost) {
    $gone = $false
    for ($i = 0; $i -lt 60 -and -not $gone; $i++) {
        $left = Get-NativeOutput { aws elbv2 describe-load-balancers --query "LoadBalancers[?DNSName=='$lbHost'].LoadBalancerArn" --output text }
        $gone = [string]::IsNullOrWhiteSpace($left)
        if (-not $gone) { Start-Sleep -Seconds 5 }
    }
    if (-not $gone) { throw "NLB($lbHost)가 5분 안에 안 지워졌습니다. 클러스터를 지우지 않고 멈춥니다 → kubectl logs -n kube-system deploy/aws-load-balancer-controller" }
    Write-Host 'NLB 삭제됨'
}

# ── 3. 데이터 저장소 + PVC → EBS 삭제 ───────────────────────────
Write-Step '3. StatefulSet·PVC 삭제 (앱 + 모니터링) → EBS 디스크가 사라질 때까지'
# PVC 는 쓰는 Pod 가 있으면 지워지지 않는다(보호 장치) → Pod 부터
Invoke-Native 'StatefulSet 삭제' { kubectl delete statefulset --all -n $Namespace --wait=true }
Invoke-Native 'PVC 삭제' { kubectl delete pvc --all -n $Namespace --wait=true --timeout=300s }
# 모니터링: Prometheus StatefulSet 은 Operator 가 만든 것이라 helm uninstall 로 Prometheus 를 지우고, PVC(volumeClaimTemplate)는 남으므로 직접 지운다.
# 아래 PV 대기는 클러스터의 **모든** PV 를 보므로 이걸 빼먹으면 5분 기다리다 멈춘다
if (Get-NativeOutput { kubectl get namespace $MonitoringNamespace --ignore-not-found -o name }) {
    if (Get-NativeOutput { helm status monitoring -n $MonitoringNamespace }) {
        Invoke-Native '모니터링 helm uninstall' { helm uninstall monitoring -n $MonitoringNamespace --wait --timeout 5m }
    }
    Invoke-Native '모니터링 StatefulSet 삭제' { kubectl delete statefulset --all -n $MonitoringNamespace --wait=true }
    Invoke-Native '모니터링 PVC 삭제' { kubectl delete pvc --all -n $MonitoringNamespace --wait=true --timeout=300s }
}
$pvLeft = $null
for ($i = 0; $i -lt 60; $i++) {
    $pvLeft = Get-NativeOutput { kubectl get pv -o 'jsonpath={.items[*].metadata.name}' }
    if ([string]::IsNullOrWhiteSpace($pvLeft)) { break }
    Start-Sleep -Seconds 5
}
if (-not [string]::IsNullOrWhiteSpace($pvLeft)) { throw "PV 가 5분 안에 안 지워졌습니다($pvLeft). 클러스터를 지우지 않고 멈춥니다 → kubectl describe pv" }
Write-Host 'PV·EBS 삭제됨'

# ── 4. 클러스터 삭제 ────────────────────────────────────────────
Write-Step '4. eksctl delete cluster (10~15분)'
$vpcId = Get-NativeOutput { aws ec2 describe-vpcs --filters "Name=tag:alpha.eksctl.io/cluster-name,Values=$ClusterName" --query 'Vpcs[0].VpcId' --output text }
$prev = $ErrorActionPreference; $ErrorActionPreference = 'Continue'
eksctl delete cluster -f (Join-Path $RepoRoot 'infra/eks/cluster.yaml') --wait
$deleted = ($LASTEXITCODE -eq 0)
$ErrorActionPreference = $prev
if (-not $deleted) {
    # 2026-12-02 첫 삭제에서 겪음: 컨트롤 플레인·노드는 지워졌는데 네트워크 스택(eksctl-{이름}-cluster)이 DELETE_FAILED.
    #   ① 서브넷: VPC CNI(aws-node)가 노드에 붙였던 추가 ENI("aws-K8S-i-…")가 노드가 사라진 뒤 available 로 남음
    #   ② VPC: EKS 가 만든 클러스터 보안 그룹(eks-cluster-sg-{이름}-…)이 남음
    # 둘 다 다른 데 안 쓰이는 찌꺼기라 지우고 스택을 다시 지운다 (VPC·서브넷 자체는 무료지만 남겨 두면 다음 create 와 헷갈린다)
    Write-Warning 'eksctl 삭제가 실패 → 남은 ENI·보안 그룹을 정리하고 네트워크 스택을 다시 지웁니다'
    if ($vpcId -and $vpcId -ne 'None') {
        $enis = Get-NativeOutput { aws ec2 describe-network-interfaces --filters "Name=vpc-id,Values=$vpcId" 'Name=status,Values=available' 'Name=description,Values=aws-K8S-*' --query 'NetworkInterfaces[].NetworkInterfaceId' --output text }
        foreach ($eni in ("$enis" -split '\s+' | Where-Object { $_ })) { Invoke-Native "ENI $eni 삭제" { aws ec2 delete-network-interface --network-interface-id $eni } }
        $sgs = Get-NativeOutput { aws ec2 describe-security-groups --filters "Name=vpc-id,Values=$vpcId" "Name=group-name,Values=eks-cluster-sg-$ClusterName-*" --query 'SecurityGroups[].GroupId' --output text }
        foreach ($sg in ("$sgs" -split '\s+' | Where-Object { $_ })) { Invoke-Native "보안 그룹 $sg 삭제" { aws ec2 delete-security-group --group-id $sg } }
    }
    $stack = "eksctl-$ClusterName-cluster"
    if (Get-NativeOutput { aws cloudformation describe-stacks --stack-name $stack --query 'Stacks[0].StackStatus' --output text }) {
        Invoke-Native '네트워크 스택 다시 삭제' { aws cloudformation delete-stack --stack-name $stack }
        Invoke-Native '네트워크 스택 삭제 대기' { aws cloudformation wait stack-delete-complete --stack-name $stack }
    }
}

# ── 5. 남은 것 확인 ─────────────────────────────────────────────
Write-Step '5. 남은 것 확인'
$clusters = Get-NativeOutput { aws eks list-clusters --query 'clusters' --output text }
# EBS CSI 드라이버가 만든 디스크에는 PVC 네임스페이스 태그가 붙는다
$volumes = Get-NativeOutput { aws ec2 describe-volumes --filters "Name=tag:kubernetes.io/created-for/pvc/namespace,Values=$Namespace,$MonitoringNamespace" --query 'Volumes[].VolumeId' --output text }
# Load Balancer Controller 가 만든 로드밸런서에는 클러스터 태그가 붙는다
$lbs = Get-NativeOutput { aws resourcegroupstaggingapi get-resources --resource-type-filters elasticloadbalancing:loadbalancer --tag-filters "Key=elbv2.k8s.aws/cluster,Values=$ClusterName" --query 'ResourceTagMappingList[].ResourceARN' --output text }

$ok = $true
if ($clusters -match "\b$ClusterName\b") { Write-Warning "EKS 클러스터가 아직 있습니다: $clusters"; $ok = $false }
if (-not [string]::IsNullOrWhiteSpace($volumes)) { Write-Warning "EBS 디스크가 남았습니다: $volumes`n  → aws ec2 delete-volume --volume-id <ID>"; $ok = $false }
if (-not [string]::IsNullOrWhiteSpace($lbs)) {
    # 태그 조회는 삭제 직후 몇 분간 지운 것도 보여 줄 수 있다 → 실제로 있는지 한 번 더
    foreach ($arn in ($lbs -split '\s+' | Where-Object { $_ })) {
        if (Get-NativeOutput { aws elbv2 describe-load-balancers --load-balancer-arns $arn --query 'LoadBalancers[0].LoadBalancerName' --output text }) {
            Write-Warning "로드밸런서가 남았습니다: $arn`n  → aws elbv2 delete-load-balancer --load-balancer-arn $arn"; $ok = $false
        }
    }
}

# kubectl 문맥을 로컬로 되돌린다 (지운 클러스터를 가리킨 채로 두지 않게)
if (Get-NativeOutput { kubectl config get-contexts docker-desktop -o name }) { Invoke-Native 'kubectl 문맥 되돌리기' { kubectl config use-context docker-desktop } }

Write-Host ''
if ($ok) { Write-Host '정리 완료 — 클러스터·NLB·EBS 디스크 없음. 남은 것: ECR 이미지(월 수십 센트)' -ForegroundColor Green }
else { Write-Host '⚠ 위 경고의 리소스를 지우세요 (남아 있으면 요금이 나간다). 콘솔 청구 화면에서도 확인' -ForegroundColor Yellow }
Write-Host "  ECR 까지 지우기: foreach (`$n in 'coupon-api','llm-service','mcp-server','web-chat-service','coupon-batch','frontend','embedding-service') { aws ecr delete-repository --repository-name coupon-rush/`$n --force --region $Region }"
