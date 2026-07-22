# 댓글 좋아요 동시성 제어: 비관적 락 → Redis(SADD) 전환 + 장애 폴백

## 1. 문제 정의

댓글 좋아요 토글은 두 가지를 동시에 처리해야 함:
1. **좋아요 여부 판별** (이 유저가 이미 좋아요 눌렀는가?)
2. **좋아요 개수 카운터 갱신** (`comment.like_count`)

초기 구현은 이 두 가지를 **락 없이** 처리했음:

```java
Comment comment = commentRepository.findById(commentId)...;  // 락 없이 조회
comment.addLike();  // 메모리에서 like_count++
// @Transactional 커밋 시점에 flush (read-modify-write)
```

**증상**: 여러 유저가 동시에 좋아요를 누르면 `like_count` 값이 실제 `comment_like` row 수보다 훨씬 적게 반영됨 (lost update). HTTP 레벨에서는 모든 요청이 200 OK로 응답하기 때문에 **에러율만 봐서는 절대 감지되지 않는** 종류의 버그.

## 2. 실측 (JMeter 부하테스트)

**테스트 조건**: 300 스레드 × 5회 반복(`SyncTimer`로 매 루프 300명 동시 발사), teardown에서 `like_count` vs 실제 `comment_like` COUNT(*) 비교.

### 2-1. 무락(no-lock) 재현성 — 10회 반복

| 결과 | 재현율 |
|---|---|
| MISMATCH | **10/10 (100%)** |

- `actual_count`(실제 row 수)는 매번 정확히 300 — 유저별 좋아요/취소는 본인 row에만 영향을 주니까 항상 정확
- `cached_count`(`like_count` 컬럼)는 매번 27~57 — **실제값의 10~19%만 반영됨**

### 2-2. 비관적 락(`findByIdWithLock`) 재현성 — 10회 반복

| 결과 | 재현율 |
|---|---|
| CONSISTENT | **10/10 (100%)** |

정합성은 완벽하지만 비용 발생:

| 지표 | 무락 | 비관적 락 |
|---|---|---|
| 평균 응답 | ~600~800ms | ~900~1550ms |
| 처리량 | ~125~150 req/s | ~82~113 req/s |

→ **락을 걸면 정합성은 지키지만 응답시간 1.3~2배, 처리량 20~30% 손해.** 이 트레이드오프 자체를 없애는 게 Redis 전환의 목표.

## 3. 설계 결정 (Redis SADD 방식)

| 결정 사항 | 내용 |
|---|---|
| 좋아요 여부 판별 | `SADD comment:like:{commentId} {userId}` — 리턴값이 1이면 신규(새로 추가됨), 0이면 이미 존재 |
| 취소 처리 | SADD가 0(이미 존재)이면 `SREM`으로 제거 |
| 카운터 갱신 | 엔티티 필드 `+1`/`-1` 대신 **원자적 UPDATE 쿼리**로 교체 (`incrementLikeCount`/`decrementLikeCount`) |
| Source of Truth | `comment_like` 테이블은 그대로 유지 (Redis는 동시성 제어 전용, 조회는 여전히 DB에서) |
| 기존 데이터 하이드레이션 | **생략** — 개발 DB라 기존 `comment_like` 데이터를 Redis Set에 미리 채워넣지 않기로 함 (리스크로 인지하고 감수) |

**왜 SADD인가**: Redis의 Set add 연산은 원자적이라 "이미 있는지 확인 + 없으면 추가"를 별도의 락 없이 한 번에 처리할 수 있음. 비관적 락이 DB 커넥션을 잡고 대기시키는 것과 달리, 이 원자성은 Redis 서버 내부에서 보장되므로 애플리케이션 레벨 락이 필요 없음.

### 구현 (정상 경로)

```java
private boolean toggleCommentLikeViaRedis(Comment comment, User user, Long commentId, Long userId) {
    String likeSetKey = "comment:like:" + commentId;
    String userIdValue = userId.toString();

    Long added = redisTemplate.opsForSet().add(likeSetKey, userIdValue);

    if (added != null && added > 0) {
        CommentLike newLike = CommentLike.builder().user(user).comment(comment).build();
        commentLikeRepository.save(newLike);
        commentRepository.incrementLikeCount(commentId);
        return true;
    } else {
        redisTemplate.opsForSet().remove(likeSetKey, userIdValue);
        commentLikeRepository.findByCommentIdAndUserId(commentId, userId).ifPresent(commentLikeRepository::delete);
        commentRepository.decrementLikeCount(commentId);
        return false;
    }
}
```

```java
// CommentRepository.java — 원자적 카운터 UPDATE
@Modifying(flushAutomatically = true, clearAutomatically = true)
@Query("UPDATE Comment c SET c.likeCount = c.likeCount + 1 WHERE c.id = :commentId")
void incrementLikeCount(@Param("commentId") Long commentId);
```

### 구현 중 발견한 버그: `clearAutomatically`만으로는 부족함

첫 시도에서 `@Modifying(clearAutomatically = true)`만 썼더니, **동시성과 무관하게 완전 순차 시나리오(좋아요 → 취소 → 좋아요)에서도** unique constraint 위반 발생.

**원인**: `clearAutomatically`는 벌크 UPDATE 실행 **후** 영속성 컨텍스트를 비울 뿐, 실행 **전**에 대기 중인 변경사항(취소 시 예약된 `CommentLike` DELETE)을 미리 플러시하지 않음. 그 결과 DELETE가 DB에 반영되기 전에 컨텍스트가 통째로 지워지면서 예약된 삭제가 증발 → 다음 좋아요 시도가 이미 존재하는 row에 다시 INSERT를 시도해 실패.

**수정**: `flushAutomatically = true`를 같이 켜서 UPDATE 실행 전에 대기 중인 변경사항을 먼저 flush하도록 함.

> 이 버그는 동시성 테스트가 아니라 단순 순차 테스트로도 재현됐던 것이라, 놓쳤으면 운영에서 바로 터졌을 만한 종류였음.

### 4단 비교 최종 결과 (JMeter, 동일 프로토콜 10회 반복)

| | 무락 | 비관적 락 | Redis SADD |
|---|---|---|---|
| 정합성 재현율 | 10/10 MISMATCH | 10/10 CONSISTENT | **10/10 CONSISTENT** |
| 평균 응답 | ~600~800ms | ~900~1550ms | **~608~647ms** |
| 처리량 | ~125~150 req/s | ~82~113 req/s | **~139~144 req/s** |

**결론**: Redis 버전은 비관적 락과 동일한 정합성(100%)을 유지하면서, 응답시간/처리량은 무락 수준까지 회복. "정합성 vs 성능" 트레이드오프 자체를 제거한 것이 핵심 성과.

> 📊 비교 대시보드: `infra/jmeter/comparison.html` (커밋 `17c42da`) — 브라우저로 열어서 확인 가능

## 4. 장애 폴백 로직 (Redis가 죽었을 때)

### 4-1. 왜 필요한가

Redis는 인메모리 스토어라 DB보다 가용성이 낮음(재시작, OOM, 네트워크 단절 등). Redis가 죽으면 `toggleCommentLikeViaRedis`가 예외를 던지고, 그대로 두면 좋아요 기능 전체가 마비됨.

### 4-2. 검토한 대안과 선택 이유

| 안 | 내용 | 채택 여부 |
|---|---|---|
| A안 (Fail-closed) | Redis 장애 시 좋아요 기능 자체를 비활성화 | 채택 안 함 — 가용성을 통째로 희생 |
| B안 (Fail-open) | 장애 무시하고 그냥 진행 | 채택 안 함 — 현재 구조상 사실상 에러로 그대로 터지는 것과 동일 |
| C안 (채택) | Redis 장애 감지 시 **비관적 락 경로로 전환** | 채택 — 구현 난이도 대비 설명력이 가장 좋음 |
| 서킷브레이커(Resilience4j) | 장애 감지를 라이브러리로 위임 | 채택 안 함 — 이 프로젝트 규모엔 과한 의존성, 단순 예외 catch로 대체 |

참고로 `comment_like` 테이블에는 이미 `(user_id, comment_id)` 유니크 제약이 있어서, 설령 동시성 제어가 잠깐 흔들려도 **DB 레벨 최종 방어선**은 존재함.

### 4-3. 구현

```java
@Transactional
public CommentLikeRes toggleCommentLike(Long commentId, Long userId) {
    User user = userRepository.getReferenceById(userId);
    Comment comment = commentRepository.findById(commentId)
            .orElseThrow(() -> new ServiceException("404-C-1", "존재하지 않는 댓글입니다."));

    boolean isLiked;
    try {
        isLiked = toggleCommentLikeViaRedis(comment, user, commentId, userId);
    } catch (DataAccessException e) {
        log.warn("Redis 장애로 댓글 좋아요를 비관적 락 경로로 폴백함: commentId={}, userId={}", commentId, userId, e);
        isLiked = toggleCommentLikeWithPessimisticLock(commentId, userId, user);
    }

    return new CommentLikeRes(isLiked, commentRepository.findLikeCountById(commentId));
}

// 폴백 경로: 레디스 장애 시 비관적 락으로 좋아요 여부를 판별 (레디스 도입 전 방식)
private boolean toggleCommentLikeWithPessimisticLock(Long commentId, Long userId, User user) {
    Comment comment = commentRepository.findByIdWithLock(commentId)
            .orElseThrow(() -> new ServiceException("404-C-1", "존재하지 않는 댓글입니다."));

    Optional<CommentLike> existingLike = commentLikeRepository.findByCommentIdAndUserId(commentId, userId);

    if (existingLike.isPresent()) {
        commentLikeRepository.delete(existingLike.get());
        commentRepository.decrementLikeCount(commentId);
        return false;
    } else {
        CommentLike newLike = CommentLike.builder().user(user).comment(comment).build();
        commentLikeRepository.save(newLike);
        commentRepository.incrementLikeCount(commentId);
        return true;
    }
}
```

```java
// CommentRepository.java — 폴백 전용 (정상 경로는 락 없이 SADD/SREM으로 처리함)
@Lock(LockModeType.PESSIMISTIC_WRITE)
@Query("SELECT c FROM Comment c WHERE c.id = :id")
Optional<Comment> findByIdWithLock(@Param("id") Long id);
```

### 커밋 전 리뷰에서 발견한 버그: catch 대상 범위

최초 구현은 `catch (RedisSystemException e)`만 잡고 있었음. 문제는 **Redis가 완전히 죽어서 연결 자체가 안 될 때**(connection refused, timeout) Spring Data Redis가 던지는 예외는 `RedisSystemException`이 아니라 `RedisConnectionFailureException`이라는 것.

두 예외는 상속 관계가 다름:

```
DataAccessException
 ├─ RedisSystemException
 └─ NonTransientDataAccessException
     └─ DataAccessResourceFailureException
         └─ RedisConnectionFailureException
```

즉 `RedisSystemException`만 잡으면 **"레디스 장애"의 가장 흔한 케이스(서버 다운)에서 폴백이 발동조차 하지 않고 예외가 그대로 터지는** 상황이 발생. 두 예외의 공통 부모인 `org.springframework.dao.DataAccessException`으로 catch 범위를 넓혀서 해결.

## 5. 테스트 커버리지 (CommentServiceTest)

| 케이스 | 검증 내용 |
|---|---|
| 좋아요 생성 - Redis 정상 | `SADD` 리턴 1 → `save` + `incrementLikeCount` 호출, `findByIdWithLock` 미호출 |
| 좋아요 취소 - Redis 정상 | `SADD` 리턴 0 → `delete` + `decrementLikeCount` 호출 |
| 존재하지 않는 댓글 | `findById` 빈 값 → `ServiceException` |
| 좋아요 생성 - Redis 장애 폴백 | `SADD`가 `RedisConnectionFailureException` throw → `findByIdWithLock` 경로로 전환, `save` + `incrementLikeCount` 호출 |
| 좋아요 취소 - Redis 장애 폴백 | 위와 동일 장애 상황에서 기존 좋아요 존재 시 `delete` + `decrementLikeCount` 호출 |

레디스 도입 전 구조(`findByIdWithLock`을 직접 모킹)를 가정하던 기존 테스트 3개가 merge 이후 방치되어 실제로는 실패 상태였던 것도 이번에 같이 재작성함.

## 6. 커밋 히스토리

| 커밋 | 내용 |
|---|---|
| `c195689` | 댓글 좋아요를 비관적 락에서 Redis SADD 기반 동시성 제어로 전환 |
| `17c42da` | 댓글 좋아요 동시성 비교 결과 대시보드 페이지 추가 |
| `3d3c2fa` | Redis 장애 폴백 로직 + catch 범위 버그 수정 (`RedisSystemException` → `DataAccessException`) + 관련 테스트 재작성 |
| `a3c0b22` | 폴백 경로의 "취소" 분기 테스트 추가 |

## 7. 남은 일 / 한계

- **E2E 미검증**: 실제 Redis 서버를 강제 종료한 뒤 좋아요 요청을 보내서 폴백이 실제로 동작하는지는 아직 확인 못 함 (로컬 Docker 미실행 상태라 유닛 테스트로만 검증됨)
- 기존 `comment_like` 데이터의 Redis Set 하이드레이션은 하지 않음 — 개발 DB 한정 리스크로 감수하기로 결정, 운영 반영 시엔 재검토 필요
- 서킷브레이커 없이 단순 예외 catch 방식이라, Redis가 "느리지만 안 죽은" 상태(예: 타임아웃 직전)에서는 매 요청마다 타임아웃을 기다렸다가 폴백하므로 지연시간 측면에서 개선 여지 있음
