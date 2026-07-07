# Redis 복구 후 재동기화 갭 (Self-heal로 구현 완료)

`COMMENT_LIKE_REDIS_FALLBACK.md`에서 다룬 장애 폴백 로직 리뷰 중 발견한, 문서 초안엔 빠져있던 문제. **Self-heal 방식으로 구현 완료.** (`feature/comment-like-redis-resync` 브랜치, 커밋 `28242ab`)

## 1. 문제: 폴백 경로는 Redis를 전혀 안 건드림

`toggleCommentLikeWithPessimisticLock`(폴백 함수)은 `commentLikeRepository`/`commentRepository`만 건드리고 `redisTemplate`은 한 줄도 안 나온다. 즉 **장애 지속 시간 동안 처리된 모든 좋아요/취소는 DB엔 정확히 반영되지만 Redis Set은 그 사실을 전혀 모른 채로 남는다.** Redis가 복구되는 것과 무관하게, 이 어긋남은 자동으로 안 없어진다 — 복구는 "다음 요청이 예외 없이 통과하는 것"일 뿐, 별도의 재동기화 절차가 없기 때문.

## 2. 두 가지 어긋남 패턴과 지금 코드에서 실제로 벌어지는 일

**케이스 A — 장애 중 신규 좋아요 (DB엔 있음, Redis는 모름)**

같은 유저가 복구 후 다시 클릭(의도: 취소) → `SADD`가 "신규"(`added=1`)로 착각 → `save()` 시도 → 유니크 제약 위반 → 이 예외는 JPA flush 타이밍상 `toggleCommentLike`의 try/catch 바깥(`findLikeCountById` 조회 시 auto-flush)에서 터질 가능성이 높음 → **500 에러**.

**케이스 B — 장애 중 취소 (DB엔 없음, Redis는 여전히 있다고 알고 있음)**

같은 유저가 복구 후 다시 클릭(의도: 좋아요) → `SADD`가 "이미 있음"(`added=0`)으로 착각 → DB에서 기존 row를 찾지만 없음 → `.ifPresent(delete)`가 조용히 아무 일도 안 함 → 근데 바로 다음 줄 `decrementLikeCount`는 그대로 실행됨 → **예외 없이 카운터만 조용히 -1** (이 프로젝트의 핵심 주제였던 "에러율로는 안 보이는 정합성 버그"가 폴백 로직 안에서 그대로 재현됨. 케이스 A보다 더 위험 — 아무도 눈치 못 챔).

또한 "DB 유니크 제약이 최종 방어선"이라는 원래 문서 문장은 부정확함 — 그 방어선이 실제로 작동하는 순간은 정상적으로 처리되는 게 아니라 유저에게 500을 뱉는 순간이다.

## 3. 검토한 해결 방법 비교

| | Self-heal | 완전 재동기화 (Warm-up) | 아웃박스/이벤트 재생 (중간) |
|---|---|---|---|
| 아이디어 | 요청마다 Redis 대답을 DB로 재확인, 어긋나면 그 자리에서 교정 | 복구 감지 시 DB 전체를 훑어 Redis에 통째로 다시 채움 | 장애 중 폴백 처리한 항목만 별도 기록해뒀다가 복구 시 그 목록만 재생 |
| 추가 인프라 | 없음 | 필요 (복구 감지용 헬스체크/스케줄러) | 필요 (기록할 테이블/큐 + 재생 워커) |
| 구현 난이도 | 낮음 — 조건문 + DB 조회 한 줄 | 중~높음 — 배치 작업, 멱등성, 재시도 로직 | 중간 — 기록/재생/순서·중복 처리 |
| 언제 고쳐지나 | 그 유저-댓글 쌍이 다시 건드려질 때만 | 복구 감지 즉시, 전체 일괄 | 복구 감지 즉시, 장애 중 변경분만 선별 |
| 방치 시 | 영원히 어긋난 채 남을 수 있음 (단, 무해 — 아래 5 참고) | 안 남음 | 안 남음 |
| 평소 성능 비용 | 토글 요청마다 DB 조회 1회 추가 | 없음 (복구 시점에만 일시적 부하) | 장애 중 기록 오버헤드 + 복구 시 재생 부하 |
| 실패 시 재시도 | 불필요 (요청 단위라 다음 요청이 다시 시도하는 셈) | 필요 (진행 상황 추적/재시도) | 필요하지만 범위 작음 |
| 이 프로젝트 규모 적합성 | 적합 | 과함 | 애매하게 과함 |

**결이 다른 보완책 (경쟁 아님, 병행 가능): Redis AOF/RDB 영속성.** Redis 재시작 시 기존 데이터 유실은 막아주지만, 장애 "지속 중"에 발생한 새 이벤트가 애초에 Redis에 전달 안 된 것 자체는 못 막아줌 — 문제를 안 키우는 보험이지 해법은 아님.

**결론: Self-heal 채택, 구현 완료.** 이유: 어긋남이 방치돼도 무해함(아래 5), 별도 인프라 없이 조건문 수준으로 구현 가능.

## 3-1. 왜 토글 API라서 이게 더 까다로운가

이 API(`POST /comments/{id}/like`)는 "좋아요 추가"와 "취소"를 하나의 토글로 처리한다. 요청 자체엔 명시적 의도(좋아요를 원하는지 취소를 원하는지)가 없고, "지금 상태를 뒤집어달라"는 뜻뿐이다. 그래서 Redis가 잘못 알려주면 **"무엇을 하려던 건지"에 대한 해석 자체가 틀어짐** — 케이스 B처럼 예외 없이 조용히 반대 방향으로 처리되는(카운트만 틀어지는) 사고까지 날 수 있다.

만약 `POST /like` / `DELETE /like`처럼 명시적 의도 API였다면 self-heal은 훨씬 단순해졌을 것: "이미 그 상태면 아무것도 안 하고 성공으로 처리"하는 멱등성 처리만으로 충분하고, 방향 해석 문제 자체가 없다. 토글이기 때문에 아래 설계가 **양방향(생성 쪽, 취소 쪽 둘 다)** 모두를 다뤄야 했다.

## 4. Self-heal 설계 (양방향 버전, 구현됨)

`CommentService.toggleCommentLikeViaRedis` (`backend/devstagram/src/main/java/com/devstagram/domain/comment/service/CommentService.java`)에 실제로 반영된 코드:

프론트엔드가 보여주는 좋아요 상태는 Redis가 아니라 **DB 기준**(`getCommentsByPostId`가 `commentLikeRepository`로 계산)이므로, 유저의 클릭 의도는 항상 "DB 기준 현재 상태의 반대"다. 그래서 Redis 대답을 그대로 믿지 말고 행동 직전에 DB로 한 번 더 확인해서, DB를 최종 진실로 삼아 판단하면 유저 의도와 항상 일치한다 (한 방향만 고치면 케이스 B에서 유저가 두 번 클릭해야 하는 문제가 남으므로 반드시 양방향으로 확인해야 함):

```java
// 정상 경로: 레디스 SADD/SREM으로 좋아요 여부를 락 없이 원자적으로 판별
// 단, 장애 폴백 중 DB만 갱신되고 레디스는 갱신되지 못한 어긋남이 있을 수 있으므로
// 행동하기 직전 DB(source of truth)로 한 번 더 확인해 자가 교정(self-heal)한다
private boolean toggleCommentLikeViaRedis(Comment comment, User user, Long commentId, Long userId) {
    String likeSetKey = "comment:like:" + commentId;
    String userIdValue = userId.toString();

    Long added = redisTemplate.opsForSet().add(likeSetKey, userIdValue);
    Optional<CommentLike> existingLike = commentLikeRepository.findByCommentIdAndUserId(commentId, userId);

    if (added != null && added > 0) {
        if (existingLike.isPresent()) {
            // 케이스 A: 레디스는 "신규"라 했지만 DB엔 이미 있음 (장애 중 폴백으로 기록된 뒤
            // 레디스만 몰랐던 상황) -> 방금 잘못 추가된 멤버십을 되돌리고 취소로 처리
            redisTemplate.opsForSet().remove(likeSetKey, userIdValue);
            commentLikeRepository.delete(existingLike.get());
            commentRepository.decrementLikeCount(commentId);
            return false;
        }
        CommentLike newLike = CommentLike.builder().user(user).comment(comment).build();
        commentLikeRepository.save(newLike);
        commentRepository.incrementLikeCount(commentId);
        return true;
    } else {
        if (existingLike.isEmpty()) {
            // 케이스 B: 레디스는 "이미 있음"이라 했지만 DB엔 없음 (장애 중 폴백으로 취소된 뒤
            // 레디스만 몰랐던 상황) -> 레디스는 이미 멤버 상태이므로 그대로 두고 좋아요로 처리
            CommentLike newLike = CommentLike.builder().user(user).comment(comment).build();
            commentLikeRepository.save(newLike);
            commentRepository.incrementLikeCount(commentId);
            return true;
        }
        redisTemplate.opsForSet().remove(likeSetKey, userIdValue);
        commentLikeRepository.delete(existingLike.get());
        commentRepository.decrementLikeCount(commentId);
        return false;
    }
}
```

트레이드오프: 매 토글 요청마다 DB 조회(`findByCommentIdAndUserId`)가 하나 더 붙음 — PK 기반 단순 조회라 가볍지만, Redis 도입의 원래 목적(DB 왕복 최소화)을 살짝 깎아먹는 비용.

## 5. Self-heal은 "그 순간 완전 해소" — 점진적 수렴 아님

어긋난 유저-댓글 쌍이 **다시 건드려지는 첫 클릭에서 즉시, 완전히** 해소된다 (조금씩 맞춰지는 게 아님). 예: `commentId=5`, `user100`, 케이스 A 기준

| 시점 | Redis Set | DB row | 상태 |
|---|---|---|---|
| 장애 후, 복구 전 | `{}` (100 없음) | 있음 | 어긋남 |
| ① user100 재클릭 (self-heal 발동) | `{}` (되돌림) | 삭제됨 | **완전히 동기화됨** |
| ② user100 재클릭 | `{100}` | 생성됨 | 정상 |
| ③ user100 재클릭 | `{}` | 삭제됨 | 정상 |

①번 클릭 이후로는 그 쌍에 대해 다시는 어긋남이 재발하지 않음(재장애 없는 한). **아무도 안 건드리면 어긋남은 영원히 남지만, 방치돼도 무해함** — `comment.like_count`는 폴백 처리 시점에 이미 정확히 갱신되므로, 다른 유저가 보는 좋아요 개수엔 영향 없음. 어긋나 있는 건 오직 "그 특정 유저가 그 특정 댓글을 좋아요 눌렀는지"를 Redis가 아는지 여부뿐이고, 그 유저가 그 댓글을 다시 건드리는 순간에만 (self-heal로 자동 교정되며) 의미가 생김.

## 6. 구현 및 테스트 (완료)

`feature/comment-like-redis-resync` 브랜치, 커밋 `28242ab`.

| 파일 | 변경 |
|---|---|
| `CommentService.java` | `toggleCommentLikeViaRedis`를 위 4번 코드로 교체 |
| `CommentServiceTest.java` | 케이스 A/B 각각에 대한 self-heal 유닛 테스트 2개 추가 |

**신규 테스트:**

- `toggleCommentLike_SelfHeal_RedisSaysNewButDbAlreadyHasLike` — 케이스 A 재현. Redis `SADD`가 신규(1)라 답해도 DB에 이미 row가 있으면 → 잘못 추가된 Redis 멤버십을 `remove`로 되돌리고, 취소로 처리되는지 검증
- `toggleCommentLike_SelfHeal_RedisSaysExistingButDbHasNoLike` — 케이스 B 재현. Redis `SADD`가 이미 있음(0)이라 답해도 DB에 row가 없으면 → `remove`를 호출하지 않고(이미 멤버 상태이므로), 좋아요 생성으로 처리되는지 검증

기존 정상 경로 테스트(생성/취소)와 장애 폴백 테스트는 수정 없이 그대로 통과함 (Mockito가 스텁 안 된 `Optional` 리턴 메서드를 기본적으로 `Optional.empty()`로 처리해주기 때문에, 정상 케이스는 추가된 DB 재확인 단계를 자연스럽게 통과함). 전체 `CommentServiceTest` 18개 전부 통과.

## 7. 남은 한계

- 여전히 유닛 테스트 레벨 검증만 됨 — 실제 Redis 장애→복구→같은 유저 재클릭까지 이어지는 E2E 시나리오는 미검증 (`COMMENT_LIKE_REDIS_FALLBACK.md` 7절과 동일한 한계)
- self-heal은 "건드려질 때만 고쳐지는" 방식이므로, 장애 기간에 영향받았지만 이후 아무도 다시 건드리지 않는 유저-댓글 쌍의 Redis Set 멤버십 어긋남은 이론상 영구히 남을 수 있음 (단, 5절에서 설명했듯 무해함)
