package com.devstagram.domain.comment.repository;

import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.devstagram.domain.comment.entity.Comment;

public interface CommentRepository extends JpaRepository<Comment, Long> {

    @Query("select c from Comment c " + "join fetch c.user m "
            + "where c.post.id = :postId and c.parent is null and c.isDeleted = false "
            + "order by c.createdAt desc")
    Slice<Comment> findCommentsWithUserByPostId(@Param("postId") Long postId, Pageable pageable);

    @Query("select r from Comment r " + "join fetch r.user m "
            + "where r.parent.id = :parentId and r.isDeleted = false "
            + "order by r.createdAt asc")
    Slice<Comment> findRepliesWithUserByParentId(@Param("parentId") Long parentId, Pageable pageable);

    @Modifying
    @Query("delete from Comment c where c.post.id = :postId and c.parent is not null")
    void deleteRepliesByPostId(@Param("postId") Long postId);

    @Modifying
    @Query("delete from Comment c where c.post.id = :postId and c.parent is null")
    void deleteParentsByPostId(@Param("postId") Long postId);

    boolean existsByParent(Comment parent);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE Comment c SET c.likeCount = c.likeCount + 1 WHERE c.id = :commentId")
    void incrementLikeCount(@Param("commentId") Long commentId);

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE Comment c SET c.likeCount = c.likeCount - 1 WHERE c.id = :commentId")
    void decrementLikeCount(@Param("commentId") Long commentId);

    @Query("SELECT c.likeCount FROM Comment c WHERE c.id = :commentId")
    long findLikeCountById(@Param("commentId") Long commentId);
}
