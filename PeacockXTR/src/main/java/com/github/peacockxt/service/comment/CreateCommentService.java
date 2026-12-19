package com.github.peacockxt.service.comment;

import com.github.peacockxt.dto.event.CommentPayload;
import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.CommentRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheComment;
import com.github.peacockxt.infrastructure.constants.RealtimeEvent;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import com.github.peacockxt.infrastructure.messagequeue.LocalEventDispatcher;
import com.github.peacockxt.models.Comment;
import com.github.peacockxt.models.Post;
import com.github.peacockxt.models.constant.EntityStatus;
import com.github.peacockxt.repository.implementation.CommentRepository;
import com.github.peacockxt.repository.implementation.PostRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import com.github.peacockxt.service.SnowflakeIdGenerator;
import com.github.peacockxt.service.provider.CommentProvider;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;

@Service
@RequiredArgsConstructor
public class CreateCommentService {

    private final CommentRepository commentRepository;
    private final PostRepository postRepository;
    private final CommentRedisDao commentRedisDao;
    private final SnowflakeIdGenerator snowflakeIdGenerator;
    private final AccessGuard accessGuard;
    private final CommentProvider commentProvider;
    private final LocalEventDispatcher localEventDispatcher;

    @Transactional
    public void createComment(Long userId, Long postId, String content, Long replyToId) {
        accessGuard.requirePostAccess(userId, postId, null, true);

        if (replyToId != null) {
            CacheComment replyTarget = commentProvider.findById(replyToId)
                    .orElseThrow(() -> AppException.notFound("Replied comment not found"));
            if (!postId.equals(replyTarget.getPostId())) {
                throw AppException.notFound("Cannot reply to a comment from another post");
            }
            if (EntityStatus.DELETED.matches(replyTarget.getStatus())) {
                throw AppException.conflict("Cannot reply to a deleted comment");
            }
        }

        Comment comment = commentBuilder(userId, postId, content, replyToId);
        commentRepository.save(comment);

        localEventDispatcher.dispatchToRabbitMQ(internalEventBuilder(comment, postId));

        CacheComment cacheComment = CommentProvider.toCacheComment(comment);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                commentRedisDao.saveComment(postId, cacheComment);
            }
        });
    }

    private Comment commentBuilder(Long userId, Long postId, String content, Long replyToId) {
        Post postRef = postRepository.getReferenceById(postId);
        LocalDateTime now = LocalDateTime.now();
        return Comment.builder()
                .commentId(snowflakeIdGenerator.nextId())
                .content(content)
                .status(EntityStatus.DEFAULT.getValue())
                .createAt(now)
                .createBy(userId)
                .updateAt(now)
                .updateBy(userId)
                .replyToId(replyToId)
                .post(postRef)
                .postId(postId)
                .build();
    }

    private InternalEvent<CommentPayload> internalEventBuilder(Comment comment, Long postId) {
        CommentPayload payload = CommentPayload.builder()
                .commentId(comment.getCommentId())
                .content(comment.getContent())
                .status(comment.getStatus())
                .createAt(comment.getCreateAt())
                .createBy(comment.getCreateBy())
                .replyToId(comment.getReplyToId())
                .postId(postId)
                .build();

        return InternalEvent.<CommentPayload>builder()
                .eventType(RealtimeEvent.CREATE_COMMENT.getEventName())
                .payload(payload)
                .destination(WebsocketDestination.POST.getDestination(postId))
                .build();
    }
}
