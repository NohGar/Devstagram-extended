# 📌 Devstagram

개발자들의 소통과 문화 향유를 지향하는 소셜 네트워크 서비스입니다.

> 원래 4인 팀 프로젝트(`prgrms-be-devcourse/NBE8-10-final-Team06`)로 시작했고, 팀 프로젝트 종료 이후 **Devstagram-extended**로 이름을 바꿔 혼자 계속 확장 개발 중입니다. 아래 "확장 개발 하이라이트"는 팀 프로젝트 종료 이후 추가/재설계한 부분입니다.

---

## 📝 프로젝트 소개

- 인스타그램을 벤치마킹한 개발자 친화적인 소셜 네트워크 서비스 **Devstagram**이다.
- 인스타그램의 여러 기본적인 기능을 유사하게 구현하되, 개발 지식 공유와 코드 리뷰 기반의 소통을 지향하며, 여러 개발 문화를 접목하였다.

---

## 🚀 주요 기능

### ✅ 사용자 기능

- **계정 관리:** JWT 기반의 회원가입 및 로그인, 개발자 프로필(관심 기술 태그 등) 설정.
- **피드 & 포스팅:** 코드 스니펫 지원 게시글 작성, 멀티미디어 업로드(S3).
- **리액션 & 소통:** 게시글/댓글 좋아요, 댓글과 대댓글 작성.
- **네트워킹:** WebSocket(STOMP) 기반 실시간 DM, 게시글 및 스토리 공유를 통한 개발자 간 소통.
- **검색:** Elasticsearch 기반 게시글/유저 검색 — 한글 형태소 분석, 닉네임 자동완성, 기술태그 AND/OR 필터.

### ✅ 시스템 기능

- **댓글 좋아요 동시성 제어:** 비관적 락 대신 Redis `SADD`/`SREM`의 원자성으로 중복 체크, DB 카운터는 원자적 UPDATE로 갱신(Write-Through). Redis 장애 시 비관적 락으로 자동 폴백하고, 복구 후 Redis-DB 어긋남은 lazy self-heal로 교정.
- **피드 개인화 알고리즘:** 유저-게시글 기술 벡터(pgvector) 간 **코사인 유사도** 기반 스코어링 + 팔로우/좋아요/시간감쇠를 반영한 랭킹.
- **코드 품질 자동화:** **Spotless**와 **Checkstyle**을 CI 파이프라인에 통합하여 코드 포맷팅 및 컨벤션 검사 자동 수행.
- **품질 관리 강제화:** 커밋 및 빌드 단계에서 품질 검사를 자동화하여 협업 시 일관된 코드 스타일과 안정성 유지.

### ✅ 인프라 기능

- **CI/CD 파이프라인:** **GitHub Actions**를 활용한 빌드, 테스트, 배포 자동화.
- **Blue-Green 배포:** Nginx 기반 무중단 배포(포트 8081/8082 전환), Certbot으로 인증서 자동 갱신.
- **클라우드 아키텍처:** **AWS EC2**, **S3**를 활용한 확장 가능하고 안정적인 인프라 구성.
- **부하 테스트 & 모니터링:** k6 + InfluxDB로 부하 테스트 결과 적재, Prometheus + Grafana + node-exporter로 시각화.
- **컨테이너 관리:** **Docker / Docker Compose**를 통한 환경 격리 및 배포 이미지 경량화.

---

## 🔬 확장 개발 하이라이트 (Devstagram-extended)

원래 팀 프로젝트 종료 이후, 검색·추천·동시성 제어를 각각 실측 기반으로 재설계했습니다. 트러블슈팅 전체 과정은 별도 문서로 정리되어 있습니다.

| 영역 | 내용 |
|---|---|
| **Elasticsearch 검색** | 검색 기능이 없던 상태에서 신규 도입. Nori 형태소 분석기(게시글 한글 검색), Edge N-gram(닉네임 자동완성), 기술태그 AND/OR 토글 필터 구현 |
| **피드 추천 고도화** | 태그 매칭 카운트 기반 스코어링 → pgvector 기반 코사인 유사도 스코어링으로 교체. dev(H2)/운영(Postgres+pgvector) 간 타입 호환을 위한 커스텀 Hibernate Dialect/JdbcType 구현 |
| **댓글 좋아요 동시성 재설계** | 락 없는 read-modify-write(lost update 100% 재현) → 비관적 락(정합성 100%, 응답시간 +61%, 처리량 -26%) → **Redis SADD**(정합성 100%, 무락 수준 성능)로 단계별 실측 후 전환. JMeter 300스레드×5루프×10회 반복으로 매 단계 검증 |
| **장애 대응 설계** | Redis 장애 시 비관적 락 폴백, 폴백 처리로 생기는 Redis-DB 재동기화 갭에 lazy self-heal 적용. 폴백 예외 catch 범위 버그, JPA flush 순서 버그 등 실제 발견/수정 |
| **N+1 개선** | 유저 검색 결과의 팔로우 여부 확인을 배치 IN 쿼리로 전환 |

📄 상세 트러블슈팅 문서: [`infra/jmeter/RESULTS.md`](infra/jmeter/RESULTS.md), [`infra/jmeter/COMMENT_LIKE_REDIS_FALLBACK.md`](infra/jmeter/COMMENT_LIKE_REDIS_FALLBACK.md), [`infra/jmeter/COMMENT_LIKE_REDIS_RESYNC_DISCUSSION.md`](infra/jmeter/COMMENT_LIKE_REDIS_RESYNC_DISCUSSION.md), [`infra/jmeter/comparison.html`](infra/jmeter/comparison.html)

---

## 🛠️ 기술 스택

### Backend

- Spring Boot, Spring Security, JWT
- Spring Data JPA / Hibernate (+ hibernate-vector)
- Spring Data Redis, Spring Data Elasticsearch
- Spring WebSocket (STOMP)
- Springdoc OpenAPI

### Frontend

- React 18, TypeScript, Vite
- Zustand, React Hook Form, Zod
- STOMP.js / SockJS (WebSocket)

### Database & Storage

- PostgreSQL + **pgvector** (운영/로컬), H2(dev, 커스텀 Dialect로 pgvector 타입 호환)
- Redis (댓글 좋아요 동시성 제어)
- Elasticsearch + Nori 플러그인 (검색)
- AWS S3 (미디어 업로드)

### DevOps

- AWS EC2
- Docker / Docker Compose
- GitHub Actions (CI/CD)
- Nginx (Blue-Green 무중단 배포), Certbot

### Monitoring & Load Test

- Prometheus, Grafana, node-exporter
- k6 + InfluxDB (부하 테스트)
- JMeter (동시성 재현/회귀 테스트)

---

## 🏗️ 시스템 아키텍처

추후 다이어그램 작성 예정. 현재 구성 개요:

- **애플리케이션:** Spring Boot 백엔드(Blue/Green 2개 인스턴스) ← Nginx 리버스 프록시/무중단 배포
- **데이터 계층:** PostgreSQL(+pgvector, 주 저장소) / Redis(댓글 좋아요 동시성 제어) / Elasticsearch(검색 색인)
- **관측 계층:** Actuator/Micrometer → Prometheus → Grafana, k6 부하테스트 결과 → InfluxDB → Grafana

## 🏷️ Commit Convention

| Tag | Content |
| --- | --- |
| Feat | 기능 개발 |
| Fix | 코드 수정 |
| Bug | 예상하지 못한 문제 수정 |
| HotFix | 긴급 수정 |
| Style | 코드 스타일 변경 (로직 변경 없음) |
| Refactor | 기능 변화 없이 구조 개선 |
| Test | 테스트 코드 추가 / 수정 |
| CI/CD | 배포 / 빌드 / 파이프라인 변경 |
| Docs | 문서 작업 |

## 🌿 Git Flow Strategy

- main : 운영 브랜치
- dev : 개발 통합 브랜치
- feat/* : 기능 개발
- fix/* : 버그 수정
- hotfix/* : 긴급 수정
- refactor/* : 리팩토링
- test/* : 테스트 작업