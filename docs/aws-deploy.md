# AWS EKS 배포 (8단계 8-7~)

로컬 Kubernetes(Docker Desktop, 8-0~8-6)에서 끝까지 동작시킨 매니페스트를 AWS EKS에 올린다.
**공부할 때만 켜고 끝나면 지운다.** 진행 상황 요약은 CLAUDE.md "진행 상황 8", 이 문서는 설계·순서·남은 일.

- 상태 (2026-11-29): 파일 작성 1~3단계 완료, 4~5단계 남음. **AWS에는 아직 아무것도 만들지 않았다** (조회 명령만 실행).

## 1. 결정 (2026-11-29)

| 항목 | 결정 | 이유 |
|---|---|---|
| 클러스터 | **EKS** | 실무에서 가장 흔한 관리형 Kubernetes. 크레딧($200)으로 쓸 수 있음 |
| 리전 | **시드니 ap-southeast-2** | 새 가입 방식(2026-09~)의 프로젝트가 시드니에 묶여 있다. 다른 리전 = 유료 플랜 업그레이드 + 고급 기능 활성화. 학습용이라 지연(왕복 약 130~150ms)은 문제 아님 |
| 플랜 | **무료 플랜 유지** | 크레딧을 넘는 요금이 청구되지 않는다(소진되면 계정이 멈춤). 시드니 EKS 콘솔·클러스터 생성 화면 접근 확인함 |
| 도메인 | **DuckDNS** `couponrush.duckdns.org` (무료) | 구글 OAuth는 IP 주소 콜백을 받지 않는다(공개 TLD 필요, localhost만 예외). DuckDNS는 A/TXT만 되고 CNAME이 안 돼서 ACM은 못 씀 |
| 인증서 | **cert-manager + Let's Encrypt** (HTTP-01) | ACME 확인·Secret·갱신을 직접 다뤄 본다. ALB + ACM(실무 표준)은 10단계 ①에서 도메인을 사서 비교 |
| 입구 | **NLB(TCP 통과) → 게이트웨이 nginx가 TLS 종료** | AWS Load Balancer Controller가 NLB를 만든다. target-type ip + 클라이언트 IP 보존 |
| Elastic IP | **안 씀** | NLB는 살아 있는 동안 AZ마다 고정 IP를 가진다. 클러스터를 다시 만들면 IP는 바뀌지만 도메인은 그대로라 DuckDNS만 갱신(스크립트), OAuth 재등록 불필요. 월 약 $3.6 절약 |
| 노드 | **t3.large(8GB / 2 vCPU) 2대, 온디맨드** | Pod 요청 메모리 합 약 4.5GB + 시스템 Pod. 노드당 Pod 최대 35(VPC CNI — Pod마다 실제 IP). 2대라 rolling update·PDB가 의미 있음 |
| 스팟 | 처음엔 안 씀 | EBS는 AZ에 묶여서 Postgres 노드가 회수되고 다른 AZ에 새 노드가 생기면 Pod가 디스크에 못 붙는다. 배포가 안정된 뒤 "노드 회수 실험"으로 |
| NAT 게이트웨이 | **안 만듦** (노드는 공개 서브넷 + 보안 그룹) | NAT는 시간당 약 $0.06 + 데이터 요금. 실무 표준(비공개 서브넷 + NAT)과 다르다는 점은 알고 쓴다 |
| 지울 때 | **EBS 디스크는 지움, 인증서 Secret만 PC에 백업** | DB는 매번 새로(Flyway V1부터). Let's Encrypt는 같은 도메인 **주 5회** 발급 한도 → 인증서(90일)를 백업해 다음 클러스터에 되돌린다 |
| 이미지 | **ECR**, 태그 `aws` 하나 + imagePullPolicy Always | 노드는 PC 이미지를 못 본다. (실무는 빌드마다 다른 태그 — 지금은 단순하게) |
| 계정 ID | git에 안 올림 | overlay에는 `ACCOUNT_ID` 글자만, 적용할 때 스크립트가 바꾼다 |

- t3는 버스트형(t3.large 기본 CPU 30%)이고 기본 unlimited 모드라 **오래 높은 CPU를 쓰면 추가 요금** — 긴 부하 테스트는 조심.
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
| 1 | `infra/eks/cluster.yaml` | ✅ | eksctl 클러스터 설정: 시드니, 1.37, AZ 2개, NAT 없음, t3.large × 2(온디맨드, AL2023, gp3 30GB), 애드온(vpc-cni **enableNetworkPolicy**, coredns, kube-proxy, eks-pod-identity-agent, aws-ebs-csi-driver), Load Balancer Controller Pod Identity |
| 2 | `infra/k8s/overlays/aws/` (kustomization, storageclass, gateway-service) | ✅ | 이미지 → ECR, Deployment imagePullPolicy Always, 기본 StorageClass gp3(WaitForFirstConsumer, 암호화, Delete — EKS 1.30+는 기본 StorageClass가 없어 PVC가 Pending), 주소 설정 https 도메인 + AUTH_COOKIE_SECURE, gateway Service → NLB 80/443 |
| 3 | `frontend/nginx/` 분리 + `overlays/aws/gateway/default.conf`, `gateway-deployment.yaml`, `acme-solver-service.yaml` | ✅ | 아래 "게이트웨이 TLS" |
| 4 | `infra/k8s/aws/cert-manager/` (cluster-issuers, certificate) | ⬜ | 발급자 letsencrypt-staging / letsencrypt-prod(HTTP-01), Certificate `couponrush.duckdns.org` → Secret `gateway-tls`. overlay와 따로 두는 이유: cert-manager를 설치한 뒤에야 Certificate 종류를 알아듣는다 |
| 5 | `infra/k8s/aws-setup.ps1`, `aws-teardown.ps1` | ⬜ | 아래 "실행 순서". 새 env `DUCKDNS_TOKEN` → infra/.env.example·README 환경변수 표 |

### 게이트웨이 TLS (3단계)
- 이미지는 로컬·AWS 같은 것. `frontend/nginx/`를 세 조각으로: `gateway-http.conf`(캐시 저장소·Connection map·upstream, http 단계), `gateway-routes.conf`(location 전부),
  `default.conf`(로컬용 server 8080 — 둘을 include). AWS는 ConfigMap `gateway-nginx`가 `/etc/nginx/conf.d`를 통째로 가려 AWS용 `default.conf`(8080 + 8443)를 쓴다.
- **인증서 경로에 변수**(`ssl_certificate $tls_dir/tls.crt`, `map $host $tls_dir`): 변수가 있으면 nginx가 시작할 때 파일을 확인하지 않고 TLS 접속마다 읽는다
  → ① 인증서가 없어도(첫 배포) nginx가 떠서 HTTP-01 확인을 받을 수 있고 ② cert-manager가 Secret을 갱신해도 reload가 필요 없다. 대가: 접속마다 파일 읽기(이 규모에선 무시).
  Secret 마운트는 `optional: true` — 생기면 kubelet이 약 1분 안에 채운다.
- **HTTP-01 연결**: 보통은 Ingress 컨트롤러가 solver Pod로 연결하지만 입구가 직접 만든 nginx라서, 라벨 `acme.cert-manager.io/http01-solver: "true"`를 고르는 고정 Service
  `acme-http-solver:8089`를 두고 nginx가 `/.well-known/acme-challenge/`를 넘긴다. 이 Service가 없으면 nginx가 기동 때 이름을 못 풀어 멈춘다 → 늘 둔다.
- 443 서버에서는 `$scheme` = https → `X-Forwarded-Proto` https → coupon-api가 OAuth 복귀 주소를 https로 만든다.
- HSTS는 인증서가 잘 붙는 걸 확인한 **뒤에** (너무 일찍 넣으면 브라우저가 https만 고집해 되돌리기 번거롭다).
- 확인(2026-11-29, 배포 없이): `nginx -t` 로컬·AWS 설정 통과(인증서 없이도). AWS 설정 컨테이너: 인증서 없음 → healthz 200, http → 308 https(경로·쿼리 유지),
  acme 502(solver 없음), https 실패 + nginx 유지 / 재시작 없이 인증서 파일을 넣자 다음 접속부터 https 200(TLS 1.3), /internal → SPA, 보안 헤더·버전 숨김.
  로컬 클러스터 게이트웨이를 새 이미지로 rollout restart → 경로·캐시 HIT·지난 대화·OAuth redirect_uri·WebSocket 101 그대로.
  (검사 메모: Git Bash에서 `openssl -subj "/CN=…"`은 경로로 바뀐다 → `MSYS_NO_PATHCONV=1`)

## 4. 실행 순서 (5단계 스크립트가 할 일)

**켜기** — `eksctl create cluster` 부터 시간당 요금. 실행 전에 사용자 확인.
1. `eksctl create cluster -f infra/eks/cluster.yaml` (15~20분, kubectl 문맥도 새 클러스터로 바뀜)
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

## 5. 비용·크레딧

- 켜 둔 동안 시간당 약 $0.35~0.40 (시드니, 2026-11-29 추정 — 클러스터 $0.10 + t3.large 2대 약 $0.21 + NLB + 공인 IPv4(개당 $0.005) + 디스크). 3~4시간 쓰면 약 $1~1.5.
  24시간 켜 두면 약 한 달에 크레딧 소진.
- ECR 저장은 월 수십 센트. 클러스터를 지운 뒤에는 ECR 이미지만 남는다.
- 크레딧(2026-11-29 공식 문서): 무료 플랜은 6개월 또는 크레딧 소진 시 계정이 닫히고 90일 뒤 삭제. 유료 플랜으로 바꾸면 남은 크레딧은 그대로 적용, 소진 뒤 실제 요금, 되돌릴 수 없음.
  유료 플랜에서는 프로젝트마다 월 지출 한도(최소 $20, 닿으면 그달 프로젝트 정지). 크레딧 만료일은 FAQ에 6개월/12개월이 섞여 있음 → 콘솔 청구 화면에서 확인.
- 청구 화면에서 사용량을 가끔 본다 (무료 플랜은 넘는 요금이 없는 대신 크레딧이 바닥나면 계정이 닫힌다).

## 6. 나중에 (10단계 ① 도메인 + ALB + ACM)

도메인 구입(싼 TLD 첫해 $1~3, .com 연 $10~15) + Route 53 호스팅 영역(월 $0.50) → ACM 인증서(DNS CNAME 확인) → ALB(TLS 종료).
게이트웨이 nginx는 http 그대로 + real_ip(set_real_ip_from = VPC 대역, X-Forwarded-For). OAuth 콘솔 콜백을 새 도메인으로. 바뀌는 건 게이트웨이 앞부분뿐.
