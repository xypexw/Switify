package com.github.peacockxt.service.post;

import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.dto.event.PostPayload;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.PostRedisDao;
import com.github.peacockxt.infrastructure.constants.RealtimeEvent;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import com.github.peacockxt.infrastructure.messagequeue.LocalEventDispatcher;
import com.github.peacockxt.models.Post;
import com.github.peacockxt.models.constant.EntityStatus;
import com.github.peacockxt.repository.implementation.PostRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;

@Service
@Slf4j
@RequiredArgsConstructor
public class UpdatePostService {

    private final PostRepository postRepository;
    private final PostRedisDao postRedisDao;
    private final AccessGuard accessGuard;
    private final LocalEventDispatcher localEventDispatcher;

    @Transactional
    public void updatePost(Long postId, Long updaterId, String title, String description, Long teamId) {
        accessGuard.requireTeamWriter(updaterId, teamId);

        Post post = postRepository.findById(postId).orElse(null);
        if (post == null || !teamId.equals(post.getTeamId())) {
            throw AppException.notFound("Post not found in this team");
        }
        if (EntityStatus.DELETED.matches(post.getStatus())) {
            throw AppException.conflict("Cannot update a deleted post");
        }
        if (!updaterId.equals(post.getCreateBy())) {
            throw AppException.forbidden("Only the post creator can edit this post");
        }

        post.setStatus(EntityStatus.UPDATED.getValue());
        post.setUpdateBy(updaterId);
        post.setUpdateAt(LocalDateTime.now());
        post.setTitle(title);
        post.setDescription(description);
        postRepository.save(post);

        localEventDispatcher.dispatchToRabbitMQ(internalEventBuilder(post, teamId));

        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                postRedisDao.deletePostData(postId);
            }
        });
    }

    InternalEvent<PostPayload> internalEventBuilder(Post post, Long teamId) {
        PostPayload postPayload = PostPayload.builder()
                .postId(post.getPostId())
                .teamId(teamId)
                .updateBy(post.getUpdateBy())
                .updateAt(post.getUpdateAt())
                .createAt(post.getCreateAt())
                .title(post.getTitle())
                .description(post.getDescription())
                .build();
        return InternalEvent.<PostPayload>builder()
                .eventType(RealtimeEvent.UPDATE_POST.getEventName())
                .destination(WebsocketDestination.TEAM.getDestination(teamId))
                .payload(postPayload)
                .build();
    }
}
