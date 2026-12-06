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
     * Dùng cho luồng tạo comment thông thường (CreateCommentService).
     * Kiểm tra đầy đủ quyền + content không null/blank + replyToId cùng post.
     */
    public void validateCreateComment(Long userId,
                                      CacheMembership membership,
                                      CachePost post,
                                      String content,
                                      Long replyToId,
                                      CacheComment replyTarget) {
        // [FIX BUG 5] Chặn content null/rỗng ngay tại Policy để trả về HTTP 400
        // thay vì để lọt xuống MySQL gây DataIntegrityViolationException (HTTP 500).
        if (content == null || content.isBlank()) {
            throw new BusinessLogicException("Comment content must not be blank");
        }

        validateCreateComment(userId, membership, post, replyToId, replyTarget);
    }

    /**
     * Dùng cho luồng xin upload policy (PrivateStorageController) - nơi chưa có nội dung text cuối cùng,
     * nhưng vẫn phải chặn quyền tạo comment và lỗ hổng replyToId cross-post/cross-team.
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

        // [FIX BUG 2 - IDOR] Nếu có replyToId, comment được reply bắt buộc phải tồn tại
        // và thuộc ĐÚNG post hiện tại (ngăn đọc trộm nội dung comment của post/team khác).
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
        // [FIX BUG 5 - mở rộng cho PUT] Tránh lỗi 500 tương tự nếu update với content null/blank.
        if (newContent == null || newContent.isBlank()) {
            throw new BusinessLogicException("Comment content must not be blank");
        }

        if (comment == null || DELETED_STATUS.equals(comment.getStatus())) {
            throw new BusinessLogicException("Comment not found or deleted");
        }

        if (post == null || DELETED_STATUS.equals(post.getStatus())) {
            throw new BusinessLogicException("Post has been deleted");
        }

        // [FIX BUG 3] Ràng buộc comment phải thuộc đúng postId trên URL path,
        // tránh sửa nhầm và broadcast sự kiện UPDATE_COMMENT sang topic của post khác.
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
     * [FIX BUG 4] Gom toàn bộ logic kiểm tra xóa comment vào Policy cho đồng bộ với Create/Update,
     * đồng thời xác thực postId từ URL path khớp với comment.getPostId().
     */
    public void validateDeleteComment(Long userId,
                                      CacheMembership membership,
                                      CachePost post,
                                      Comment comment,
                                      boolean isAdmin) {
        if (comment == null || DELETED_STATUS.equals(comment.getStatus())) {
            throw new BusinessLogicException("Comment not found or already deleted");
        }

        // Nếu path postId không tồn tại -> postProvider trả null -> chặn luôn tại đây (HTTP 400).
        if (post == null || DELETED_STATUS.equals(post.getStatus())) {
            throw new BusinessLogicException("Post not found or has been deleted");
        }

        // Chặn trường hợp truyền postId của bài viết khác trên URL để xóa comment bài này.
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