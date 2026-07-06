package com.devstagram.domain.comment.service;

import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.domain.Sort;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.devstagram.domain.comment.constant.CommentConstants;
import com.devstagram.domain.comment.dto.CommentCreateReq;
import com.devstagram.domain.comment.dto.CommentInfoRes;
import com.devstagram.domain.comment.dto.CommentLikeRes;
import com.devstagram.domain.comment.dto.ReplyInfoRes;
import com.devstagram.domain.comment.entity.Comment;
import com.devstagram.domain.comment.entity.CommentLike;
import com.devstagram.domain.comment.repository.CommentLikeRepository;
import com.devstagram.domain.comment.repository.CommentRepository;
import com.devstagram.domain.post.entity.Post;
import com.devstagram.domain.post.repository.PostRepository;
import com.devstagram.domain.user.entity.User;
import com.devstagram.domain.user.repository.UserRepository;
import com.devstagram.global.exception.ServiceException;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
@RequiredArgsConstructor
public class CommentService {

    private final CommentRepository commentRepository;
    private final PostRepository postRepository;
    private final UserRepository userRepository;
    private final CommentLikeRepository commentLikeRepository;
    private final StringRedisTemplate redisTemplate;

    @Transactional
    public Long createComment(Long postId, Long memberId, CommentCreateReq req) {

        User user =
                userRepository.findById(memberId).orElseThrow(() -> new ServiceException("404-U-1", "존재하지 않는 유저입니다."));

        Post post =
                postRepository.findById(postId).orElseThrow(() -> new ServiceException("404-P-1", "존재하지 않는 게시글입니다."));

        Comment parentComment = null;

        String content = req.content();
        Long parentCommentId = req.parentCommentId();

        if (parentCommentId != null) {
            parentComment = commentRepository
                    .findById(parentCommentId)
                    .orElseThrow(() -> new ServiceException("404-C-1", "존재하지 않는 댓글입니다."));

            if (!parentComment.getPost().getId().equals(postId)) {
                throw new ServiceException("400-C-2", "해당 게시글의 댓글이 아닙니다.");
            }

            if (parentComment.isDeleted()) {
                throw new ServiceException("400-C-3", "삭제된 댓글에는 대댓글을 작성할 수 없습니다.");
            }
        }

        Comment comment = Comment.builder()
                .post(post)
                .user(user)
                .content(content)
                .parent(parentComment)
                .build();

        return commentRepository.save(comment).getId();
    }

    @Transactional(readOnly = true)
    public Slice<CommentInfoRes> getCommentsByPostId(Long memberId, Long postId, int pageNumber) {

        Post post =
                postRepository.findById(postId).orElseThrow(() -> new ServiceException("404-P-1", "존재하지 않는 게시글입니다."));

        Pageable pageable = PageRequest.of(
                pageNumber,
                CommentConstants.COMMENT_PAGE_SIZE,
                Sort.by(Sort.Direction.DESC, CommentConstants.DEFAULT_SORT_FIELD));

        Slice<Comment> comments = commentRepository.findCommentsWithUserByPostId(postId, pageable);

        Set<Long> likedCommentIds = getLikedCommentIds(memberId, comments.getContent());

        // 5. DTO 변환 시 isLiked 주입 (람다 사용)
        return comments.map(
                comment -> new CommentInfoRes(comment, likedCommentIds.contains(comment.getId()), memberId));
    }

    private Set<Long> getLikedCommentIds(Long memberId, List<Comment> comments) {
        if (memberId == null || comments.isEmpty()) {
            return Collections.emptySet();
        }
        List<Long> commentIds = comments.stream().map(Comment::getId).toList();
        return commentLikeRepository.findAllCommentIdsByUserIdAndCommentIds(memberId, commentIds);
    }

    @Transactional(readOnly = true)
    public Slice<ReplyInfoRes> getRepliesByCommentId(Long memberId, Long commentId, int pageNumber) {

        Comment parent = commentRepository
                .findById(commentId)
                .orElseThrow(() -> new ServiceException("404-C-2", "존재하지 않는 댓글입니다."));

        Pageable pageable = PageRequest.of(pageNumber, CommentConstants.REPLY_PAGE_SIZE);

        Slice<Comment> replies = commentRepository.findRepliesWithUserByParentId(commentId, pageable);

        Set<Long> likedCommentIds = getLikedCommentIds(memberId, replies.getContent());

        return replies.map(reply -> new ReplyInfoRes(reply, likedCommentIds.contains(reply.getId()), memberId));
    }

    @Transactional
    public void updateComment(Long commentId, Long memberId, String content) {
        Comment comment = commentRepository
                .findById(commentId)
                .orElseThrow(() -> new ServiceException("404-C-1", "존재하지 않는 댓글입니다."));

        if (!comment.getUser().getId().equals(memberId)) {
            throw new ServiceException("403-C-1", "수정 권한이 없습니다.");
        }

        if (comment.isDeleted()) {
            throw new ServiceException("400-C-4", "삭제된 댓글은 수정할 수 없습니다.");
        }

        comment.modify(content);
    }

    @Transactional
    public void deleteComment(Long commentId, Long memberId) {
        Comment comment = commentRepository
                .findById(commentId)
                .orElseThrow(() -> new ServiceException("404-C-1", "존재하지 않는 댓글입니다."));

        if (!comment.getUser().getId().equals(memberId)) {
            throw new ServiceException("403-C-2", "삭제 권한이 없습니다.");
        }

        if (comment.isDeleted()) {
            return;
        }

        boolean hasChildComments = commentRepository.existsByParent(comment);

        if (hasChildComments) {
            comment.softDelete();
        } else {
            commentRepository.delete(comment);
        }
    }

    @Transactional
    public CommentLikeRes toggleCommentLike(Long commentId, Long userId) {

        User user = userRepository.getReferenceById(userId);

        Comment comment = commentRepository
                .findById(commentId)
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
                // 레디스는 "신규"라 했지만 DB엔 이미 있음: 장애 중 폴백으로 좋아요가 기록된 뒤
                // 레디스만 그 사실을 몰랐던 상황 -> 방금 잘못 추가된 멤버십을 되돌리고 취소로 처리
                redisTemplate.opsForSet().remove(likeSetKey, userIdValue);
                commentLikeRepository.delete(existingLike.get());
                commentRepository.decrementLikeCount(commentId);
                return false;
            }
            CommentLike newLike =
                    CommentLike.builder().user(user).comment(comment).build();
            commentLikeRepository.save(newLike);
            commentRepository.incrementLikeCount(commentId);
            return true;
        } else {
            if (existingLike.isEmpty()) {
                // 레디스는 "이미 있음"이라 했지만 DB엔 없음: 장애 중 폴백으로 좋아요가 취소된 뒤
                // 레디스만 그 사실을 몰랐던 상황 -> 레디스는 이미 멤버 상태이므로 그대로 두고 좋아요로 처리
                CommentLike newLike =
                        CommentLike.builder().user(user).comment(comment).build();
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

    // 폴백 경로: 레디스 장애 시 비관적 락으로 좋아요 여부를 판별 (레디스 도입 전 방식)
    private boolean toggleCommentLikeWithPessimisticLock(Long commentId, Long userId, User user) {
        Comment comment = commentRepository
                .findByIdWithLock(commentId)
                .orElseThrow(() -> new ServiceException("404-C-1", "존재하지 않는 댓글입니다."));

        Optional<CommentLike> existingLike = commentLikeRepository.findByCommentIdAndUserId(commentId, userId);

        if (existingLike.isPresent()) {
            commentLikeRepository.delete(existingLike.get());
            commentRepository.decrementLikeCount(commentId);
            return false;
        } else {
            CommentLike newLike =
                    CommentLike.builder().user(user).comment(comment).build();
            commentLikeRepository.save(newLike);
            commentRepository.incrementLikeCount(commentId);
            return true;
        }
    }
}
