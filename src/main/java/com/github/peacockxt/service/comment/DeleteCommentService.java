package com.github.peacockxt.service.comment;

import com.github.peacockxt.dto.event.CommentPayload;
import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.infrastructure.cache.CommentRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheMembership;
import com.github.peacockxt.infrastructure.cache.models.CachePost;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import com.github.peacockxt.infrastructure.messagequeue.LocalEventDispatcher;
import com.github.peacockxt.models.Comment;
import com.github.peacockxt.models.customexception.BusinessLogicException;
import com.github.peacockxt.policy.CommentPolicy;
import com.github.peacockxt.repository.implementation.CommentRepository;
import com.github.peacockxt.service.provider.MembershipProvider;
import com.github.peacockxt.service.provider.PostProvider;
import com.github.peacockxt.service.provider.TeamPermission;
import lombok.AllArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;

@Service
@AllArgsConstructor
public class DeleteCommentService {

    private final CommentRepository commentRepository;
    private final CommentRedisDao commentRedisDao;
    private final PostProvider postProvider;
    private final MembershipProvider membershipProvider;
    private final TeamPermission teamPermission;
    private final CommentPolicy commentPolicy;
    private final LocalEventDispatcher localEventDispatcher;

    private final String DELETED_CONTENT = "COMMENT HAS BEEN DELETED";
    private final String DELETED_STATUS = "DELETED";
    private final String EVENT_NAME = "DELETE_COMMENT";

    @Transactional
    // [FIX BUG 4] Thêm tham số postId lấy từ @PathVariable ở CommentController.
    public void deleteComment(Long userId, Long membershipId, Long postId, Long commentId) {

        Comment comment = commentRepository.getCommentByCommentId(commentId);
        CachePost post = postProvider.getPost(postId);
        CacheMembership membership = membershipProvider.getMembership(membershipId);
        boolean isAdmin = (membership != null) && teamPermission.isTeamAdmin(membershipId, userId);

        // [FIX BUG 4] Validate tập trung tại Policy (chặn postId không tồn tại hoặc sai post).
        commentPolicy.validateDeleteComment(userId, membership, post, comment, isAdmin);


        comment.setContent(DELETED_CONTENT);
        comment.setStatus(DELETED_STATUS);
        comment.setUpdateAt(LocalDateTime.now());
        comment.setUpdateBy(userId);

        commentRepository.save(comment);

        localEventDispatcher.dispatchToRabbitMQ(internalEventBuilder(comment, post.getPostId()));

        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                commentRedisDao.deleteCommentData(commentId);
                commentRedisDao.deleteCommentIndex(postId, commentId);
            }
        });
    }

    private InternalEvent<CommentPayload> internalEventBuilder(Comment comment, Long postId) {
        CommentPayload payload = CommentPayload.builder()
                .commentId(comment.getCommentId())
                .postId(postId)
                .status(comment.getStatus())
                .content(comment.getContent())
                .build();

        return InternalEvent.<CommentPayload>builder()
                .eventType(EVENT_NAME)
                .payload(payload)
                .destination(WebsocketDestination.POST.getDestination(postId))
                .build();
    }
}
