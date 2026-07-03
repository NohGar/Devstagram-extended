# 댓글 좋아요 동시성 테스트 결과

## 목적

댓글 좋아요 토글(`toggleCommentLike`)에서 비관적 락(`findByIdWithLock`)을 제거하고
레디스(SADD) 기반으로 전환하기 전, 락의 필요성을 실측으로 확인하기 위한 사전 테스트.

## 테스트 조건

- 도구: JMeter 5.6.3 (`comment-like-concurrency.jmx`)
- 부하: 300 스레드 x 5 루프 (SyncTimer groupSize=300으로 매 루프마다 300명이 동시에 요청)
- 대상: 댓글 1개(`commentId=1`)에 대한 좋아요 토글 반복
- 정합성 검증(teardown): 전체 요청 종료 후 아래 쿼리로 캐시값과 실제값 비교

```sql
SELECT CASE WHEN c.like_count = (SELECT COUNT(*) FROM comment_like cl WHERE cl.comment_id = c.id)
            THEN 'CONSISTENT' ELSE 'MISMATCH' END AS status,
       c.like_count AS cached_count,
       (SELECT COUNT(*) FROM comment_like cl WHERE cl.comment_id = c.id) AS actual_count
FROM comment c WHERE c.id = ${commentId}
```

## 1차 비교: 3개 시나리오 (1회씩)

| 시나리오 | 요청수 | 평균응답(ms) | 처리량(req/s) | 정합성 |
|---|---|---|---|---|
| 비관적 락 (`findByIdWithLock`) | 1801 | 1437 | 86.2 | CONSISTENT |
| 락 없음 (`findById`) | 1801 | 1013 | 114.1 | **MISMATCH** (cached=5, actual=0) |
| 락 없음 + v1 수동 체크 | 1800 | 1154 | 111.2 | CONSISTENT (이 실행 한정) |

> `errorPct`(요청 성공/실패 비율)로는 세 시나리오가 거의 차이 없어 보인다(0~0.06%).
> 이는 지표 설계 문제다 — 정합성 검증이 1800개 좋아요 요청 사이에 teardown 1건으로만 섞여 들어가
> 있어서, 아무리 심각한 데이터 손상이 있어도 비율상 최대 1/1801(0.06%)로만 나타난다.
> **에러율이 아니라 teardown pass/fail 자체를 봐야 한다.**

## 2차: 무락(no-lock) 재현성 확인 (10회 반복)

매 회차 시작 전 `comment.like_count=0`, `comment_like` 행 삭제로 초기화 후 동일 조건 재실행.

| 실행 | cached_count | actual_count | 상태 |
|---|---|---|---|
| run0 | 27 | 300 | MISMATCH |
| run2 | 39 | 300 | MISMATCH |
| run3 | 38 | 300 | MISMATCH |
| run4 | 36 | 300 | MISMATCH |
| run5 | 57 | 300 | MISMATCH |
| run6 | 32 | 300 | MISMATCH |
| run7 | 50 | 300 | MISMATCH |
| run8 | 36 | 300 | MISMATCH |
| run9 | 43 | 300 | MISMATCH |
| run10 | 31 | 300 | MISMATCH |

**결과: 10/10 (100%) MISMATCH 재현.**

- `actual_count`(실제 `comment_like` row 수)는 매번 정확히 300 — 사용자별 좋아요/취소는 본인 소유
  row에만 영향을 주므로 동시성 문제와 무관하게 항상 정확함
- `cached_count`(댓글에 저장된 `like_count` 카운터)는 매번 27~57 — 실제값의 **10~19%만 반영**

## 원인

`toggleCommentLike`는 락 없이 read-modify-write 패턴으로 카운터를 갱신한다:

```java
Comment comment = commentRepository.findById(commentId)...;  // 락 없이 조회
comment.addLike();  // 메모리에서 like_count++
// @Transactional 커밋 시점에 flush
```

300개 스레드가 `SyncTimer`로 매 루프마다 동시에 요청을 보내므로, 동일 댓글의 `like_count`를
여러 트랜잭션이 거의 동시에 읽고 각자 +1 계산 후 덮어쓰는 lost update가 5개 라운드에 걸쳐
반복적으로 발생한다. 한 번 어긋난 뒤 전파되는 구조가 아니라, 매 요청이 독립적으로 충돌
가능성을 가지며 그 충돌이 우연이 아니라 구조적으로 100% 재현된다.

## 3차: 비관적 락 재현성 확인 (10회 반복, 동일 프로토콜)

무락 재현성 테스트와 완전히 동일한 조건(300스레드 x 5루프, 매 회차 전 DB 리셋)으로
`findByIdWithLock`을 사용해 10회 반복.

| 실행 | 상태 | 평균응답(ms) | 처리량(req/s) |
|---|---|---|---|
| run1 | CONSISTENT | 1556 | 81.6 |
| run2 | CONSISTENT | 1349 | 84.8 |
| run3 | CONSISTENT | 1010 | 102.8 |
| run4 | CONSISTENT | 938 | 109.9 |
| run5 | CONSISTENT | 925 | 108.7 |
| run6 | CONSISTENT | 918 | 112.3 |
| run7 | CONSISTENT | 952 | 110.3 |
| run8 | CONSISTENT | 921 | 110.2 |
| run9 | CONSISTENT | 902 | 112.7 |
| run10 | CONSISTENT | 934 | 110.7 |

**결과: 10/10 (100%) CONSISTENT.** 에러 0건.

## 무락 vs 비관적 락 재현성 대조

| | 무락 (10회) | 비관적 락 (10회) |
|---|---|---|
| 정합성 재현율 | 10/10 MISMATCH | 10/10 CONSISTENT |
| 평균 응답(ms) | ~600~800대 | ~900~1550대 (초반 run1,2가 특히 높음, JIT/커넥션풀 워밍업 영향으로 추정) |
| 처리량(req/s) | ~125~150 | ~82~113 |

락을 걸면 정합성은 100% 보장되지만, 응답시간이 대략 1.3~2배 늘고 처리량은 20~30% 낮아지는
비용을 치른다. 이것이 레디스(SADD) 전환으로 없애고자 하는 비용이다.

## 4차: 레디스(SADD) 기반 구현 검증 (10회 반복, 동일 프로토콜)

`toggleCommentLike`를 락 없이 레디스 SADD/SREM으로 좋아요 여부를 원자적으로 판별하고,
DB 카운터도 엔티티 필드 증감 대신 원자적 UPDATE 쿼리(`incrementLikeCount`/`decrementLikeCount`)로
교체한 버전. 무락/비관락 재현성 테스트와 동일한 프로토콜(300스레드x5루프, 10회 반복)로 검증.

| 실행 | 상태 | 평균응답(ms) | 처리량(req/s) |
|---|---|---|---|
| run1 | CONSISTENT | 647 | 139.5 |
| run2 | CONSISTENT | 608 | 143.1 |
| run3 | CONSISTENT | 632 | 142.4 |
| run4 | CONSISTENT | 621 | 143.4 |
| run5 | CONSISTENT | 619 | 143.0 |
| run6 | CONSISTENT | 623 | 142.5 |
| run7 | CONSISTENT | 611 | 143.2 |
| run8 | CONSISTENT | 612 | 143.8 |
| run9 | CONSISTENT | 632 | 140.5 |
| run10 | CONSISTENT | 617 | 143.4 |

**결과: 10/10 (100%) CONSISTENT.** 에러 0건.

### 구현 중 발견한 버그 (중요)

첫 시도에서 `@Modifying(clearAutomatically = true)`만 적용했더니 동시성과 무관하게 **완전
순차적인 단일 사용자 시나리오(좋아요→취소→좋아요)에서도** unique constraint 위반이 발생했다.
원인: `clearAutomatically`는 벌크 UPDATE 실행 *후* 영속성 컨텍스트를 비울 뿐, 실행 *전*에 대기
중인 변경사항(취소 시 예약된 `CommentLike` DELETE)을 플러시하지 않는다. 그 결과 DELETE가
DB에 반영되기 전에 컨텍스트가 통째로 지워지며 예약된 삭제가 증발했고, 다음 좋아요 시도가
이미 존재하는 row에 다시 INSERT를 시도해 실패했다. `@Modifying(flushAutomatically = true,
clearAutomatically = true)`로 수정하여 해결.

## 최종 3단 비교

| | 무락 (10회) | 비관적 락 (10회) | 레디스 SADD (10회) |
|---|---|---|---|
| 정합성 재현율 | 10/10 MISMATCH | 10/10 CONSISTENT | **10/10 CONSISTENT** |
| 평균 응답(ms) | ~600~800 | ~900~1550 | **~608~647** |
| 처리량(req/s) | ~125~150 | ~82~113 | **~139~144** |

레디스 버전은 비관적 락과 동일한 수준의 정합성(100%)을 보장하면서, 응답시간/처리량은 무락
버전에 근접한 수준을 달성했다. 즉 "정합성을 지키기 위해 성능을 희생한다"는 트레이드오프
자체를 없앤 것이 이번 개선의 핵심 성과다.

## 결론

- 좋아요 개수 카운터는 락(또는 원자적 연산) 없이는 신뢰할 수 없음이 실측으로 확인됨
- HTTP 레벨 에러율만으로는 이 문제를 절대 감지할 수 없음 (요청은 전부 200 OK)
- 비관적 락은 정합성을 지키지만 응답시간/처리량 비용이 크다
- 레디스(SADD) + 원자적 카운터 UPDATE 조합으로 **정합성 100%를 유지하면서 무락 수준의
  성능**을 달성함 — 이번 개선의 최종 목표 달성
