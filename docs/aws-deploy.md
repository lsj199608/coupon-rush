# AWS EKS 배포 (8단계 8-7~)

로컬 Kubernetes(Docker Desktop, 8-0~8-6)에서 끝까지 동작시킨 매니페스트를 AWS EKS에 올린다.
**공부할 때만 켜고 끝나면 지운다.** 진행 상황 요약은 [progress.md](progress.md) "8.", 이 문서는 설계·순서·남은 일.

- 상태 (2026-12-02): **첫 실제 배포 성공 후 지움.** eksctl create → aws-setup → https://couponrush.duckdns.org 로그인·관리자 지정(prod 인증서) → aws-teardown.
  첫 실행에서 문제 9가지를 만나 고쳤다 → 7장. 인증서(prod, 2027-03-02까지)는 `%USERPROFILE%\.coupon-rush\gateway-tls.json`에 백업 — 다음엔 되돌려 재발급하지 않는다.
  남은 것: ECR 이미지(월 수십 센트).
- 상태 (2026-12-03): **두 번째 배포로 4장 "확인"을 모두 마치고 지움 → 8단계 완료.** eksctl create → aws-setup `-SkipBuild`(ECR 이미지 그대로) → 확인 → aws-teardown.
  결과는 8장, 항목별 기록은 docs/manual-check.md 기록표 "AWS EKS (8-7)".

## 1. 결정 (2026-11-29)

| 항목 | 결정 | 이유 |
|---|---|---|
| 클러스터 | **EKS** | 실무에서 가장 흔한 관리형 Kubernetes. 크레딧($200)으로 쓸 수 있음 |
| 리전 | **시드니 ap-southeast-2** | 새 가입 방식(2026-09~)의 프로젝트가 시드니에 묶여 있다. 다른 리전 = 유료 플랜 업그레이드 + 고급 기능 활성화. 학습용이라 지연(왕복 약 130~150ms)은 문제 아님 |
| 플랜 | **무료 플랜 유지** | 크레딧을 넘는 요금이 청구되지 않는다(소진되면 계정이 멈춤). 시드니 EKS 콘솔·클러스터 생성 화면 접근 확인함 |
| 도메인 | **DuckDNS** `couponrush.duckdns.org` (무료) | 구글 OAuth는 IP 주소 콜백을 받지 않는다(공개 TLD 필요, localhost만 예외). DuckDNS는 A/TXT만 되고 CNAME이 안 돼서 ACM은 못 씀 |
| 인증서 | **cert-manager + Let's Encrypt** (HTTP-01) | ACME 확인·Secret·갱신을 직접 다뤄 본다. ALB + ACM(실무 표준)은 11단계 ①에서 도메인을 사서 비교 |
| 입구 | **NLB(TCP 통과) → 게이트웨이 nginx가 TLS 종료** | AWS Load Balancer Controller가 NLB를 만든다. target-type ip + 클라이언트 IP 보존 |
| Elastic IP | **안 씀** | NLB는 살아 있는 동안 AZ마다 고정 IP를 가진다. 클러스터를 다시 만들면 IP는 바뀌지만 도메인은 그대로라 DuckDNS만 갱신(스크립트), OAuth 재등록 불필요. 월 약 $3.6 절약 |
| 노드 | **m7i-flex.large(8GB / 2 vCPU) 2대, 온디맨드** (2026-12-02 t3.large에서 변경) | Pod 요청 메모리 합 약 4.5GB + 시스템 Pod. 노드당 Pod 최대 29(VPC CNI — Pod마다 실제 IP). 2대라 rolling update·PDB가 의미 있음. **무료 플랜은 무료 등급 타입만 띄운다** — t3.large는 RunInstances가 "not eligible for Free Tier"로 거절(`aws ec2 describe-instance-types --filters Name=free-tier-eligible,Values=true` → t3.micro/small, m7i-flex.large, c7i-flex.large 등) |
| 스팟 | 처음엔 안 씀 | EBS는 AZ에 묶여서 Postgres 노드가 회수되고 다른 AZ에 새 노드가 생기면 Pod가 디스크에 못 붙는다. 배포가 안정된 뒤 "노드 회수 실험"으로 |
| NAT 게이트웨이 | **안 만듦** (노드는 공개 서브넷 + 보안 그룹) | NAT는 시간당 약 $0.06 + 데이터 요금. 실무 표준(비공개 서브넷 + NAT)과 다르다는 점은 알고 쓴다 |
| 지울 때 | **EBS 디스크는 지움, 인증서 Secret만 PC에 백업** | DB는 매번 새로(Flyway V1부터). Let's Encrypt는 같은 도메인 **주 5회** 발급 한도 → 인증서(90일)를 백업해 다음 클러스터에 되돌린다 |
| 이미지 | **ECR**, 태그 `aws` 하나 + imagePullPolicy Always | 노드는 PC 이미지를 못 본다. (실무는 빌드마다 다른 태그 — 지금은 단순하게) |
| 계정 ID | git에 안 올림 | overlay에는 `ACCOUNT_ID` 글자만, 적용할 때 스크립트가 바꾼다 |

- m7i-flex는 버스트형이 아니라(t3와 달리 CPU 크레딧·unlimited 추가 요금 없음) 긴 부하 테스트도 요금이 일정하다. 대신 "flex"라 기본 성능의 일부 시간은 최대 성능을 보장하지 않는다.
- 계정: 구글 계정으로 가입 → **구글 계정 2단계 인증**이 루트 MFA 역할. 새 가입 방식에서는 IAM 사용자 대신 "팀"(이메일 초대). CLI는 `aws login`(브라우저 로그인 → 임시 자격 증명, 액세스 키 없음), Arn = assumed-role.
- 새 가입 방식의 메뉴는 "프로젝트 / 팀 / 청구 / 지원" — 예전 콘솔 안내(계정 메뉴 → 보안 자격 증명, IAM 결제 접근 허용)와 다르다.

### 결정 전에 비교한 것 (기록)
- EKS(클러스터 $0.10/시간 ≈ 월 $73, 무료 등급 없음) vs EC2 + k3s(약 $40~70, NetworkPolicy 기본 지킴) vs 로컬만($0).
- ACM(AWS가 관리, 개인 키 못 꺼냄, AWS 로드밸런서에서만 TLS 종료, 도메인 CNAME 필요) vs cert-manager(클러스터 Secret, 어디서나 같음, 운영은 직접).
- 무료 도메인: DuckDNS / sslip.io·nip.io(IP가 주소에 들어가 IP가 바뀌면 주소도 바뀜, 발급 한도 공유) / eu.org·is-a.dev(승인 절차). Freenom은 문 닫음.
- IP 주소 https: Let's Encrypt가 2026-01-15부터 IP 인증서(6일짜리, shortlived 프로필) 발급 — 되지만 구글 로그인이 안 돼서 택하지 않음.

## 2. 구조

```
브라우저 ─https─▶ couponrush.duckdns.org (A 레코드 = NLB IP)
          ─▶ NLB (TCP 통과, 클라이언트 IP 보존)
               ├ 80  → gateway 8080: /healthz · /.well-known/acme-challenge/ → acme-http-solver:8089 · 그 밖 308 https
               └ 443 → gateway 8443: TLS 종료(인증서 = Secret gateway-tls) → 로컬과 같은 경로 규칙 → 앱
cert-manager ─ Let's Encrypt (HTTP-01) ─▶ Secret gateway-tls (갱신도 cert-manager)
```

## 3. 파일 (작성 단계)

| 단계 | 파일 | 상태 | 내용 |
|---|---|---|---|
| 1 | `infra/eks/cluster.yaml` | ✅ | eksctl 클러스터 설정: 시드니, 1.37, AZ 2개, NAT 없음, m7i-flex.large × 2(온디맨드, AL2023, gp3 30GB), 애드온(vpc-cni **enableNetworkPolicy**, coredns, kube-proxy, eks-pod-identity-agent, aws-ebs-csi-driver), Load Balancer Controller Pod Identity |
| 2 | `infra/k8s/overlays/aws/` (kustomization, storageclass, gateway-service) | ✅ | 이미지 → ECR, Deployment imagePullPolicy Always, 기본 StorageClass gp3(WaitForFirstConsumer, 암호화, Delete — EKS 1.30+는 기본 StorageClass가 없어 PVC가 Pending), 주소 설정 https 도메인 + AUTH_COOKIE_SECURE, gateway Service → NLB 80/443 |
| 3 | `frontend/nginx/` 분리 + `overlays/aws/gateway/default.conf`, `gateway-deployment.yaml`, `acme-solver-service.yaml` | ✅ | 아래 "게이트웨이 TLS" |
| 4 | `infra/k8s/aws/cert-manager/` (cluster-issuers, certificate, kustomization) | ✅ | 아래 "인증서 (4단계)" |
| 5 | `infra/k8s/aws-common.ps1`, `aws-setup.ps1`, `aws-teardown.ps1` (+ local-setup.ps1 `-NoNextHint`) | ✅ | 아래 "스크립트 (5단계)"·"실행 순서". 새 env `DUCKDNS_TOKEN` → infra/.env.example·README |

### 게이트웨이 TLS (3단계)
- 이미지는 로컬·AWS 같은 것. `frontend/nginx/`를 세 조각으로: `gateway-http.conf`(캐시 저장소·Connection map·upstream, http 단계), `gateway-routes.conf`(location 전부),
  `default.conf`(로컬용 server 8080 — 둘을 include). AWS는 ConfigMap `gateway-nginx`가 `/etc/nginx/conf.d`를 통째로 가려 AWS용 `default.conf`(8080 + 8443)를 쓴다.
- **인증서 경로에 변수**(`ssl_certificate $tls_dir/tls.crt`, `map $host $tls_dir`): 변수가 있으면 nginx가 시작할 때 파일을 확인하지 않고 TLS 접속마다 읽는다
  → ① 인증서가 없어도(첫 배포) nginx가 떠서 HTTP-01 확인을 받을 수 있고 ② cert-manager가 Secret을 갱신해도 reload가 필요 없다. 대가: 접속마다 파일 읽기(이 규모에선 무시).
  Secret 마운트는 `optional: true` — 생기면 kubelet이 약 1분 안에 채운다.
- **HTTP-01 연결**: 보통은 Ingress 컨트롤러가 solver Pod로 연결하지만 입구가 직접 만든 nginx라서, solver Pod 라벨(`app.kubernetes.io/name: acme-http-solver`, 4단계 podTemplate)을 고르는 고정 Service
  `acme-http-solver:8089`를 두고 nginx가 `/.well-known/acme-challenge/`를 넘긴다. 이 Service가 없으면 nginx가 기동 때 이름을 못 풀어 멈춘다 → 늘 둔다.
- 443 서버에서는 `$scheme` = https → `X-Forwarded-Proto` https → coupon-api가 OAuth 복귀 주소를 https로 만든다.
- HSTS는 인증서가 잘 붙는 걸 확인한 **뒤에** (너무 일찍 넣으면 브라우저가 https만 고집해 되돌리기 번거롭다).
- 확인(2026-11-29, 배포 없이): `nginx -t` 로컬·AWS 설정 통과(인증서 없이도). AWS 설정 컨테이너: 인증서 없음 → healthz 200, http → 308 https(경로·쿼리 유지),
  acme 502(solver 없음), https 실패 + nginx 유지 / 재시작 없이 인증서 파일을 넣자 다음 접속부터 https 200(TLS 1.3), /internal → SPA, 보안 헤더·버전 숨김.
  로컬 클러스터 게이트웨이를 새 이미지로 rollout restart → 경로·캐시 HIT·지난 대화·OAuth redirect_uri·WebSocket 101 그대로.
  (검사 메모: Git Bash에서 `openssl -subj "/CN=…"`은 경로로 바뀐다 → `MSYS_NO_PATHCONV=1`)

### 인증서 (4단계)
- **cert-manager v1.21.3** (2026-11-29 GitHub 최신 릴리스, 공식 `cert-manager.yaml` 하나를 버전 고정 주소로 적용 — 5단계 스크립트). Pod 3개(controller·webhook·cainjector), 메모리 합 약 100~200MB.
  필드 이름은 이 릴리스의 CRD 스키마에서 확인함. 버전을 올리면 릴리스 노트를 볼 것.
- 흐름: Certificate → Let's Encrypt 주문 → 확인 토큰 → solver Pod → (cert-manager self-check: 클러스터 안에서 도메인으로 접속) → Let's Encrypt 확인 → Secret `gateway-tls` → solver 삭제. 만료 30일 전 갱신.
- overlay와 따로 두는 이유: ClusterIssuer·Certificate는 cert-manager가 추가하는 리소스 종류라 **설치하고 준비된 뒤에야** 적용할 수 있다.
- 발급자 `letsencrypt-staging`(연습, 브라우저가 안 믿음) / `letsencrypt-prod`(주 5회 한도). Certificate는 staging으로 시작 → 확인되면 `issuerRef.name`만 prod로 바꿔 재적용.
- **이메일 없음**: Let's Encrypt가 2025년에 만료 알림 메일을 끝내 선택 항목, 넣으면 git에 개인 이메일이 올라간다.
- **solver `ingressClassName: none`**: HTTP-01 solver는 확인 때 Ingress 리소스도 만든다. 클래스를 alb로 두거나 비우면 AWS Load Balancer Controller가 그 Ingress를 보고
  **ALB를 새로 만들 수 있다(요금)** → 어떤 컨트롤러도 맡지 않는 이름. `serviceType: ClusterIP`(기본 NodePort는 노드 포트를 엶).
- solver Pod 라벨은 podTemplate로 **우리가 정한 `app.kubernetes.io/name: acme-http-solver`** → 고정 Service가 이걸로 고른다(cert-manager 내부 라벨은 버전에 따라 바뀔 수 있음).
- 키: ECDSA P-256, 갱신 때 개인 키도 새로(rotationPolicy Always).
- 백업한 Secret을 되돌리면 cert-manager가 붙인 표시(발급자·도메인)가 함께 있어 "맞는 인증서가 이미 있다"고 보고 새로 발급하지 않는다 → 주 5회 한도를 아낀다.
- 위험: ① self-check가 클러스터 안에서 NLB 공인 IP로 나간다 — 클라이언트 IP 보존 NLB는 같은 대상이 자기에게 접속(헤어핀)하면 안 되는 알려진 문제.
  cert-manager Pod ≠ 게이트웨이 Pod라 괜찮을 것으로 보지만 미확인 → 막히면 Certificate Pending, `kubectl describe challenge -n coupon-rush`로 원인.
  ② DuckDNS 등록 직후엔 옛 IP가 보일 수 있다(TTL 60초) → 등록하고 1~2분 뒤 Certificate 적용.
- 확인(배포 없이): `kubectl kustomize` 통과. 실제 발급은 클러스터가 생긴 뒤.

### 스크립트 (5단계)
- `aws-common.ps1`: 두 스크립트가 같이 쓰는 값(클러스터·리전·도메인·버전 — **cert-manager v1.21.3, Load Balancer Controller 차트 3.7.0(앱 v3.7.0)**, 2026-11-29 최신)과 함수.
  - **안전 확인 `Assert-EksContext`**: AWS 로그인 + 클러스터 ACTIVE + kubectl 문맥이 EKS coupon-rush(eksctl 이름 또는 ARN)인지. docker-desktop이면 멈춘다
    (local-setup.ps1·kubectl apply는 지금 문맥에 적용되므로 로컬 클러스터 사고 방지).
  - `Invoke-Native`: PowerShell 5.1은 Stop 설정에서 네이티브 명령의 stderr(docker·helm 진행 메시지 포함)를 오류로 바꿔 멈춘다 → 실행 동안만 Continue, 성공은 종료 코드로.
  - `AWS_PAGER=''`(aws CLI가 less로 멈추지 않게).
- **클러스터 생성은 스크립트에 넣지 않는다** — 가장 비싸고 오래 걸리는 일이라 사람이 확인하고 실행(`eksctl create cluster`).
- setup 주의점: Load Balancer Controller·cert-manager는 **웹훅이 준비된 뒤에** Service·Certificate를 만든다(아니면 "failed calling webhook"). 컨트롤러는 replicaCount 1,
  ServiceAccount는 eksctl Pod Identity가 만든 것(`serviceAccount.create=false`). overlay는 `kubectl kustomize -o 파일` → 치환 → `kubectl apply -f 파일`
  (PowerShell 파이프를 거치면 nginx 설정의 한글이 `?`로 깨짐 — 가짜 계정 ID로 확인함). ECR은 scanOnPush + 태그 없는 이미지 1일 뒤 삭제 규칙.
  NLB 이름 → IP는 공용 DNS(8.8.8.8)에 직접, DuckDNS 갱신 후 공용 DNS가 새 IP를 볼 때까지 기다린 뒤 Certificate. 토큰이 든 주소는 출력하지 않는다.
- **teardown이 PVC까지 지우는 이유**: StatefulSet PVC가 Retain(8-2, 로컬 데이터 보호)이라 Pod를 지워도 남는다. PVC를 둔 채 클러스터를 지우면 Kubernetes 기록(PVC·PV)이
  클러스터와 함께 사라질 뿐 EBS 드라이버가 AWS에 "디스크 지워"를 요청하지 않아 **EBS가 고아로 남는다**(NLB와 같은 구조). → StatefulSet → PVC 삭제 → PV가 0개가 될 때까지 기다린 뒤 클러스터 삭제.
  NLB·PV가 5분 안에 안 사라지면 클러스터를 지우지 않고 멈춘다. 끝에 EKS·EBS(태그 `kubernetes.io/created-for/pvc/namespace`)·로드밸런서(태그 `elbv2.k8s.aws/cluster`) 남은 것 조회,
  kubectl 문맥을 docker-desktop으로 되돌림.
- 인증서 백업: `%USERPROFILE%\.coupon-rush\gateway-tls.json` (저장소 밖 — 개인 키). 클러스터 고유 값(uid·resourceVersion 등)은 빼고 cert-manager 표시는 남긴다.
- staging → prod: 스크립트 옵션이 아니라 **certificate.yaml을 고쳐 커밋**. 옵션으로 바꾸면 백업한 prod 인증서와 파일의 staging 설정이 어긋나 cert-manager가 staging으로 다시 발급한다.
- 확인(배포 없이, 2026-11-29): 네 파일 PowerShell 구문 검사 통과(BOM 있는 UTF-8). docker-desktop 문맥 + EKS 없음에서 setup·teardown 모두 0단계에서 멈추고 문맥 그대로.
  **실제 동작(ECR·Helm·NLB·DuckDNS·발급·삭제)은 클러스터를 만든 뒤 처음 확인한다.**

## 4. 실행 순서 (5단계 스크립트가 할 일)

**켜기** — `eksctl create cluster` 부터 시간당 요금. 실행 전에 사용자 확인.
1. `eksctl create cluster -f infra/eks/cluster.yaml` (15~20분, kubectl 문맥도 새 클러스터로 바뀜)
   - ⚠ 중간(노드 그룹)에서 실패하면 그 뒤 작업이 빠진다 (2026-12-02 실제로 겪음): kubectl 문맥은 그대로 docker-desktop, ebs-csi 애드온·Load Balancer Controller Pod Identity 없음.
     원인은 CloudTrail(`aws cloudtrail lookup-events --lookup-attributes AttributeKey=EventName,AttributeValue=RunInstances`)에서 찾는다.
     고친 뒤 `eksctl delete nodegroup --cluster coupon-rush --name workers` (완전히 지워질 때까지 기다림 — 남아 있으면 create nodegroup이 "excluded"로 건너뜀)
     → `eksctl create nodegroup -f …` → `aws eks update-kubeconfig --name coupon-rush --region ap-southeast-2 --alias coupon-rush-eks`
     → `eksctl create addon -f …` → `eksctl create podidentityassociation -f …`
2. aws-setup.ps1
   1. ECR 저장소 5개(없을 때만) → docker 로그인 → 이미지 5개 빌드 + `:aws` push
   2. 네임스페이스·Secret·postgres-init ConfigMap (local-setup.ps1과 같은 일 → 재사용)
   3. AWS Load Balancer Controller(Helm) + cert-manager(공식 릴리스 YAML, 버전 고정) 설치
   4. overlay의 `ACCOUNT_ID`를 실제 계정 ID로 바꿔 적용 (`kubectl kustomize … | 치환 | kubectl apply -f -`)
   5. NLB가 생길 때까지 기다린 뒤 IP를 DuckDNS에 등록 (`DUCKDNS_TOKEN`)
   6. 백업한 인증서가 있으면 되돌리고, 없으면 Certificate 적용(처음엔 staging → 되면 prod)
3. (사용자) 카카오·네이버·구글 콘솔에 `https://couponrush.duckdns.org/login/oauth2/code/{kakao|naver|google}` 추가 → 로그인 → 클러스터 DB에서 ADMIN 지정
4. 확인: manual-check 8-6 항목을 https로 + NetworkPolicy가 실제로 막는지(llm-service 외 → mcp-server) + 클라이언트 IP가 실제 주소로 오는지 + preStop 효과 재비교

**지우기** — aws-teardown.ps1
1. 인증서 Secret을 PC로 백업 (git에 안 올림)
2. **gateway Service를 먼저 지운다** → Load Balancer Controller가 NLB를 지운다.
   ⚠ 클러스터부터 지우면 NLB를 지울 주체가 사라져 **NLB가 고아로 남고 요금이 계속 나간다**
3. `eksctl delete cluster -f infra/eks/cluster.yaml` → 남은 로드밸런서·EBS 디스크가 없는지 조회

**모니터링 (10-5b, 선택)** — aws-setup 다음에 `monitoring-setup.ps1 -Target aws`. aws-setup에 합치지 않은 이유: 모니터링 없이 앱만 띄울 때도 있어서.
- 설정 = `values-local.yaml` 위에 `values-aws.yaml`(다른 것만): **node-exporter 켬**(EC2 노드 2대의 CPU·메모리·디스크 — 로컬은 WSL 때문에 끔) + 그 기본 규칙,
  Prometheus 디스크 storageClassName gp3 (5Gi). 컨트롤 플레인 수집은 EKS도 관리형이라 계속 끔.
- 스크립트 안전 확인: `Assert-EksContext`(aws-common) + StorageClass gp3 있음(없으면 PVC Pending → helm --wait 10분 실패) — 로컬 설정을 EKS에, 반대로 까는 사고 방지.
- ⚠ **ECR 이미지가 10-1·10-3 이전 것**(관리 포트·업무 지표 없음, 2026-12-03 push) → 이번 aws-setup은 `-SkipBuild` 없이(다시 빌드·push).
- teardown: 3단계에서 monitoring 네임스페이스가 있으면 `helm uninstall monitoring` → StatefulSet → PVC 삭제 후 PV 대기(PV 대기는 클러스터의 모든 PV를 보므로 빠뜨리면 5분 뒤 멈춤),
  5단계 EBS 조회에 monitoring 네임스페이스 태그도.
- 확인은 [design/monitoring.md](design/monitoring.md) 10-5b · manual-check 기록표 "AWS 모니터링 (10-5b)".

## 5. 비용·크레딧

- 켜 둔 동안 시간당 약 $0.35~0.40 (시드니, 2026-11-29 추정 — 클러스터 $0.10 + 노드 2대(t3.large 기준 약 $0.21, m7i-flex.large는 조금 더) + NLB + 공인 IPv4(개당 $0.005) + 디스크). 3~4시간 쓰면 약 $1~1.5.
  24시간 켜 두면 약 한 달에 크레딧 소진.
- ECR 저장은 월 수십 센트. 클러스터를 지운 뒤에는 ECR 이미지만 남는다.
- 모니터링(10-5b)을 켜면 Prometheus 디스크 gp3 5Gi(월 약 $0.5 — 켜 둔 시간만큼)가 더해진다. 노드 수는 그대로(2대 안에 들어가게 요청을 작게).
- 크레딧(2026-11-29 공식 문서): 무료 플랜은 6개월 또는 크레딧 소진 시 계정이 닫히고 90일 뒤 삭제. 유료 플랜으로 바꾸면 남은 크레딧은 그대로 적용, 소진 뒤 실제 요금, 되돌릴 수 없음.
  유료 플랜에서는 프로젝트마다 월 지출 한도(최소 $20, 닿으면 그달 프로젝트 정지). 크레딧 만료일은 FAQ에 6개월/12개월이 섞여 있음 → 콘솔 청구 화면에서 확인.
- 청구 화면에서 사용량을 가끔 본다 (무료 플랜은 넘는 요금이 없는 대신 크레딧이 바닥나면 계정이 닫힌다).

## 6. 나중에 (11단계 ① 도메인 + ALB + ACM)

도메인 구입(싼 TLD 첫해 $1~3, .com 연 $10~15) + Route 53 호스팅 영역(월 $0.50) → ACM 인증서(DNS CNAME 확인) → ALB(TLS 종료).
게이트웨이 nginx는 http 그대로 + real_ip(set_real_ip_from = VPC 대역, X-Forwarded-For). OAuth 콘솔 콜백을 새 도메인으로. 바뀌는 건 게이트웨이 앞부분뿐.

## 7. 첫 실행에서 겪은 문제 (2026-12-02)

로컬 Kubernetes(Docker Desktop)에서는 안 생기던, **AWS·EBS·NLB·Windows**에서만 드러난 것들. 고친 내용은 모두 AWS 쪽 파일(overlays/aws, aws-setup.ps1, aws-teardown.ps1, cluster.yaml)에만 — 로컬 overlay 렌더링은 그대로.

| # | 증상 | 원인 | 고침 |
|---|---|---|---|
| 1 | `eksctl create cluster`가 `exceeded max wait time for StackCreateComplete waiter`로 실패, EC2 0대 | **무료 플랜은 무료 등급 인스턴스만** — t3.large는 RunInstances가 `not eligible for Free Tier`로 거절 (CloudTrail에서 찾음) | cluster.yaml → **m7i-flex.large**(8GB/2vCPU, 무료 등급). 노드 그룹만 지우고 다시 만듦 + 빠진 애드온·Pod Identity·kubeconfig 채움 (4장 1번 ⚠) |
| 2 | ECR 로그인 `error saving credentials ... The stub received bad data` | Docker Desktop이 로그인 정보를 Windows 자격 증명 관리자에 넣는데 ECR 토큰이 크기 제한보다 김 | aws-setup.ps1: push 동안만 **임시 DOCKER_CONFIG**(credsStore 없음) + DOCKER_HOST = 지금 컨텍스트 엔진, 끝나면 삭제 |
| 3 | 그래도 `docker login`이 `400 Bad Request` | `aws login` 임시 자격 증명이라 토큰이 4천 자 넘게 김. 같은 토큰으로 레지스트리 `/v2/` 직접 호출은 200 | `docker login` 없이 `aws ecr get-authorization-token`의 authorizationToken을 임시 config.json `auths.<레지스트리>.auth`에 바로 넣음 |
| 4 | redis-0 재시작 반복 `Can't open or create append-only dir appendonlydir: Permission denied` | EBS 볼륨 루트가 root 소유 (hostpath는 아니었음) | overlays/aws/datastores-ebs.yaml: redis `fsGroup: 1000` (redis 사용자 gid) |
| 5 | kafka-0 재시작 반복 `Found directory /var/lib/kafka/data/lost+found ... not in the form of topic-partition` | ext4 EBS 루트의 `lost+found`를 토픽 폴더로 읽음 | 같은 파일: `KAFKA_LOG_DIRS=/var/lib/kafka/data/logs` (Postgres PGDATA 하위 폴더와 같은 이유). 앱 Pod 재시작은 Redis·Kafka를 기다린 결과 |
| 6 | 인증서 challenge pending: `admission webhook "vingress.elbv2.k8s.aws" denied ... IngressClass "none" not found` | 발급자의 solver Ingress(ingressClassName none)를 Load Balancer Controller 웹훅이 거절 | overlays/aws/ingressclass-none.yaml: 이름 none, controller는 아무 컨트롤러도 아닌 이름 |
| 7 | 도메인 접속이 전부 시간 초과(cert-manager 자기 확인도), NLB 이름으로는 200 | NLB는 AZ마다 공인 IP, 기본 cross-zone 꺼짐. gateway Pod는 한 AZ인데 DuckDNS(IP 하나)에 **Pod 없는 AZ의 IP**가 등록됨 | gateway-service.yaml: `load_balancing.cross_zone.enabled=true` (AZ 간 전송 요금 GB당 약 $0.01) |
| 8 | 인증서 Ready인데 https 실패 `cannot load certificate "/etc/nginx/tls/tls.crt"` | gateway가 Secret 생성 **전에** 떠서 optional Secret 볼륨이 빈 채로 남음 (이미 있던 Secret의 갱신은 반영됨) | `kubectl rollout restart deploy/gateway`. aws-setup.ps1이 인증서 준비 후 파일이 없으면 자동으로 다시 시작 |
| 9 | `aws-teardown.ps1`의 `eksctl delete cluster`가 `failed to delete cluster with nodegroup(s)` — 네트워크 스택 DELETE_FAILED (서브넷, 다음엔 VPC) | 노드가 사라진 뒤 VPC CNI가 붙였던 추가 ENI(`aws-K8S-i-…`, available)와 EKS가 만든 클러스터 보안 그룹(`eks-cluster-sg-…`)이 남아 의존성으로 막음. 요금 나가는 자원은 이미 지워진 상태 | 둘을 지우고 `aws cloudformation delete-stack`. aws-teardown.ps1이 eksctl 실패 시 이 정리를 자동으로 |

- 디버깅 순서로 쓸모 있었던 것: `kubectl get pods` → `kubectl logs <pod> --previous`(죽기 전 로그) → `kubectl describe challenges` →
  "밖에서 되나 / 안에서 되나"를 나눠 보기(PC curl vs 임시 curl Pod vs NLB 이름 직접) → `aws elbv2 describe-target-health` → CloudTrail `lookup-events`.
- AWS 콘솔의 크레딧·요금은 **하루 늦게** 반영된다 (켠 당일엔 $200 그대로).

## 8. 확인 결과 (2026-12-03)

4장 "확인" 네 가지. 모두 통과 — 항목별 숫자는 docs/manual-check.md 기록표 "AWS EKS (8-7)".

| 확인 | 결과 | 로컬(Docker Desktop)과 달라진 점 |
|---|---|---|
| manual-check 8-6을 https로 | A~J·L·M2~M6 통과 (K 선택 생략, H 미실행) | 채팅이 `wss://`(https 페이지에선 `ws://`를 브라우저가 막음). M4: 800명 발급 중 rolling update(37초) 5xx 0, 수량 정확 |
| 클라이언트 IP 보존 | Redis 검색 한도 키가 실제 공인 IP | 로컬은 모든 요청이 Docker 중계 주소 하나 → 비로그인 한도를 전원이 나눠 씀. NLB `preserve_client_ip` + target-type ip로 해결, 게이트웨이 설정은 그대로($remote_addr) |
| NetworkPolicy 실제 차단 | llm-service 외 → mcp-server 시간 초과, llm-service → 200 | 로컬은 규칙이 있어도 다 통과(정책을 지키는 CNI 없음). EKS는 `vpc-cni enableNetworkPolicy`로 지킴. kubelet probe는 막히지 않음(mcp-server Ready 유지) |
| preStop 비교 | 있음/없음 모두 실패 0 (GET·POST 각 2회) | 차이가 드러나지 않음 → 설정 유지 (아래) |

**preStop 실험 메모**
- 방법: PC → https 부하(6동시) 중 coupon-api Pod 하나 `kubectl delete`. preStop 없음은 `kubectl patch`로 lifecycle을 지웠다가 `rollout undo`로 되돌림. 사라질 때까지 있음 13~14초 / 없음 3~6초.
- 이 실험에서 바뀌는 구간은 **게이트웨이 nginx → coupon-api(Service)**다. NLB는 게이트웨이 앞에만 있어서 "로드밸런서 대상 해제 시간"은 이 실험으로 볼 수 없다(게이트웨이가 1대라 지우면 그냥 중단).
- 차이가 안 난 이유(추정): 노드 2대라 Endpoints 변경이 거의 즉시 퍼짐, 한국 ↔ 시드니 왕복 때문에 초당 6~7건뿐이라 끊기는 순간에 걸릴 확률이 낮음.
  GET은 nginx가 다른 Pod로 재시도할 수 있지만 POST도 0이라 재시도 덕만은 아님. 더 정확히 보려면 리전 안(같은 VPC)에서 부하를 걸어야 한다.
- 결론: "이 규모·부하에서는 차이 없음". preStop은 종료를 10초 늦출 뿐 비용이 없어 유지한다(노드·트래픽이 늘면 차이가 생길 수 있음).

**알게 된 것**
- M6 HIT가 로컬보다 보기 어렵다: 요청 하나가 약 0.9초라 F5 간격이 1초 캐시와 비슷 → EXPIRED가 잦음. MISS는 그 주소 첫 요청에만.
- 이 PC의 Claude 세션처럼 AWS CLI 설치 **전에** 연 셸은 PATH에 aws가 없어 kubectl이 `exec: executable aws not found`로 EKS 인증에 실패한다 → 새 셸(또는 PATH 다시 읽기).
- 시험 데이터: 회원은 `users`에 직접 INSERT(provider GOOGLE, provider_id 접두사), 토큰은 Secret의 JWT_SECRET으로 서명(30분 대신 2시간), 이벤트는 관리자 토큰으로 API 생성(Redis 재고 적재까지). curl 본문에 한글을 직접 넣으면 Windows 인자 인코딩으로 400 → UTF-8 파일(`--data-binary @파일`).
