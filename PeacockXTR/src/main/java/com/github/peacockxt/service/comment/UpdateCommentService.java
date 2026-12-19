package com.github.peacockxt.service.comment;

import com.github.peacockxt.dto.event.CommentPayload;
import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.CommentRedisDao;
import com.github.peacockxt.infrastructure.constants.RealtimeEvent;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import com.github.peacockxt.infrastructure.messagequeue.LocalEventDispatcher;
import com.github.peacockxt.models.Comment;
import com.github.peacockxt.models.constant.EntityStatus;
import com.github.peacockxt.repository.implementation.CommentRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;

@Service
@RequiredArgsConstructor
public class UpdateCommentService {

    private final AccessGuard accessGuard;
    private final CommentRepository commentRepository;
    private final CommentRedisDao commentRedisDao;
    private final LocalEventDispatcher localEventDispatcher;

    @Transactional
    public void updateComment(Long userId, Long commentId, String newContent, Long postId) {
        accessGuard.requirePostAccess(userId, postId, null, true);

        Comment comment = commentRepository.getCommentByCommentId(commentId);
        if (comment == null || !postId.equals(comment.getPostId())) {
            throw AppException.notFound("Comment not found in this post");
        }
        if (EntityStatus.DELETED.matches(comment.getStatus())) {
            throw AppException.conflict("Cannot edit a deleted comment");
        }
        if (!userId.equals(comment.getCreateBy())) {
            throw AppException.forbidden("Only the creator can edit this comment");
        }

        comment.setContent(newContent);
        comment.setStatus(EntityStatus.EDITED.getValue());
        comment.setUpdateAt(LocalDateTime.now());
        comment.setUpdateBy(userId);

        commentRepository.save(comment);

        localEventDispatcher.dispatchToRabbitMQ(internalEventBuilder(comment, postId));

        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                commentRedisDao.deleteCommentData(commentId);
            }
        });
    }

    private InternalEvent<CommentPayload> internalEventBuilder(Comment comment, Long postId) {
        CommentPayload payload = CommentPayload.builder()
                .commentId(comment.getCommentId())
                .postId(postId)
                .content(comment.getContent())
                .status(comment.getStatus())
                .updateAt(comment.getUpdateAt())
                .updateBy(comment.getUpdateBy())
                .build();

        return InternalEvent.<CommentPayload>builder()
                .eventType(RealtimeEvent.UPDATE_COMMENT.getEventName())
                .payload(payload)
                .destination(WebsocketDestination.POST.getDestination(postId))
                .build();
    }
}
