package com.github.peacockxt.policy;

import com.github.peacockxt.infrastructure.cache.models.CacheComment;
import com.github.peacockxt.infrastructure.cache.models.CacheMembership;
import com.github.peacockxt.infrastructure.cache.models.CachePost;
import com.github.peacockxt.models.Comment;
import com.github.peacockxt.models.customexception.BusinessLogicException;
import org.springframework.stereotype.Component;

@Component
public class CommentPolicy {

    private static final String DELETED_STATUS = "DELETED";
    private static final String READER_ROLE = "READER";

    /**
     * Validates standard comment creation ({@code CreateCommentService}):
     * checks write permissions, non-blank content, and same-post {@code replyToId} ownership.
     */
    public void validateCreateComment(Long userId,
                                      CacheMembership membership,
                                      CachePost post,
                                      String content,
                                      Long replyToId,
                                      CacheComment replyTarget) {
        // Reject null/blank content in the policy to return HTTP 400 instead of hitting a DB NOT NULL constraint (HTTP 500)
        if (content == null || content.isBlank()) {
            throw new BusinessLogicException("Comment content must not be blank");
        }

        validateCreateComment(userId, membership, post, replyToId, replyTarget);
    }

    /**
     * Validates upload-policy issuance ({@code PrivateStorageController}) where final comment text is not yet
     * present, while still enforcing comment permissions and blocking cross-post/cross-team {@code replyToId} IDOR.
     */
    public void validateCreateComment(Long userId,
                                      CacheMembership membership,
                                      CachePost post,
                                      Long replyToId,
                                      CacheComment replyTarget) {
        if (membership == null) {
            throw new BusinessLogicException("Membership is not found");
        }

        if (post == null) {
            throw new BusinessLogicException("Post is not found");
        }

        if (DELETED_STATUS.equals(post.getStatus())) {
            throw new BusinessLogicException("Post has been deleted");
        }

        if (!membership.getUserId().equals(userId)) {
            throw new BusinessLogicException("User ID does not match membership");
        }

        if (!membership.getTeamId().equals(post.getTeamId())) {
            throw new BusinessLogicException("Team ID does not match post's team");
        }

        if (READER_ROLE.equals(membership.getRole())) {
            throw new BusinessLogicException("User does not have permission to comment");
        }

        // IDOR guard: when replyToId is provided, the target comment must exist, belong to this post, and not be deleted
        if (replyToId != null) {
            if (replyTarget == null) {
                throw new BusinessLogicException("Replied comment is not found");
            }
            if (!post.getPostId().equals(replyTarget.getPostId())) {
                throw new BusinessLogicException("Cannot reply to a comment from another post");
            }
            if (DELETED_STATUS.equals(replyTarget.getStatus())) {
                throw new BusinessLogicException("Cannot reply to a deleted comment");
            }
        }
    }

    public void validateUpdateComment(Long userId,
                                      CacheMembership membership,
                                      CachePost post,
                                      Comment comment,
                                      String newContent) {
        // Reject null/blank updated content early to prevent DB NOT NULL errors (HTTP 500)
        if (newContent == null || newContent.isBlank()) {
            throw new BusinessLogicException("Comment content must not be blank");
        }

        if (comment == null || DELETED_STATUS.equals(comment.getStatus())) {
            throw new BusinessLogicException("Comment not found or deleted");
        }

        if (post == null || DELETED_STATUS.equals(post.getStatus())) {
            throw new BusinessLogicException("Post has been deleted");
        }

        // Bind the comment to the URL path postId to prevent cross-post edits and misrouted UPDATE_COMMENT broadcasts
        if (!post.getPostId().equals(comment.getPostId())) {
            throw new BusinessLogicException("Comment does not belong to this post");
        }

        if (membership == null) {
            throw new BusinessLogicException("Membership is not found");
        }

        if (!membership.getUserId().equals(userId)) {
            throw new BusinessLogicException("User ID does not match membership");
        }

        if (!membership.getTeamId().equals(post.getTeamId())) {
            throw new BusinessLogicException("Team ID does not match post's team");
        }

        if (READER_ROLE.equals(membership.getRole())) {
            throw new BusinessLogicException("User does not have permission to update comment");
        }

        if (!comment.getCreateBy().equals(userId)) {
            throw new BusinessLogicException("Only the creator can edit this comment");
        }
    }

    /**
     * Centralizes comment deletion validation in the policy, ensuring the URL path {@code postId}
     * matches {@code comment.getPostId()} and enforcing creator/admin authorization.
     */
    public void validateDeleteComment(Long userId,
                                      CacheMembership membership,
                                      CachePost post,
                                      Comment comment,
                                      boolean isAdmin) {
        if (comment == null || DELETED_STATUS.equals(comment.getStatus())) {
            throw new BusinessLogicException("Comment not found or already deleted");
        }

        // Reject missing or soft-deleted path postId with HTTP 400
        if (post == null || DELETED_STATUS.equals(post.getStatus())) {
            throw new BusinessLogicException("Post not found or has been deleted");
        }

        // Prevent cross-post deletion via a mismatched postId in the URL path
        if (!post.getPostId().equals(comment.getPostId())) {
            throw new BusinessLogicException("Comment does not belong to this post");
        }

        if (membership == null) {
            throw new BusinessLogicException("Membership not found");
        }

        if (!membership.getUserId().equals(userId)) {
            throw new BusinessLogicException("User ID not match");
        }

        if (!membership.getTeamId().equals(post.getTeamId())) {
            throw new BusinessLogicException("Team ID not match");
        }

        if (READER_ROLE.equals(membership.getRole())) {
            throw new BusinessLogicException("User don't have permission");
        }

        boolean isCreator = comment.getCreateBy().equals(userId);
        if (!isCreator && !isAdmin) {
            throw new BusinessLogicException("User must be Creator or Team Admin to delete this comment");
        }
    }

    public void validateReadComment(Long userId, Long teamId, CacheMembership membership, CachePost post) {
        if (post == null || membership == null) {
            throw new BusinessLogicException("Post or Membership not found");
        }
        if (DELETED_STATUS.equals(post.getStatus())) {
            throw new BusinessLogicException("Post has been deleted");
        }
        if (!membership.getTeamId().equals(teamId)) {
            throw new BusinessLogicException("Team Id mismatch");
        }
        if (!membership.getUserId().equals(userId)) {
            throw new BusinessLogicException("User Id mismatch");
        }
        if (!post.getTeamId().equals(teamId)) {
            throw new BusinessLogicException("Team Id of Post mismatch");
        }
    }
}