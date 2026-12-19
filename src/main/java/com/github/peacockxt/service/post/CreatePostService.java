package com.github.peacockxt.service.post;

import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.dto.event.PostPayload;
import com.github.peacockxt.infrastructure.cache.PostRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CachePost;
import com.github.peacockxt.infrastructure.constants.RealtimeEvent;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import com.github.peacockxt.infrastructure.messagequeue.LocalEventDispatcher;
import com.github.peacockxt.models.Post;
import com.github.peacockxt.models.Team;
import com.github.peacockxt.models.constant.EntityStatus;
import com.github.peacockxt.repository.implementation.PostRepository;
import com.github.peacockxt.repository.implementation.TeamRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import com.github.peacockxt.service.SnowflakeIdGenerator;
import com.github.peacockxt.service.provider.PostProvider;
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
public class CreatePostService {

    private final PostRepository postRepository;
    private final TeamRepository teamRepository;
    private final PostRedisDao postRedisDao;
    private final SnowflakeIdGenerator snowflakeIdGenerator;
    private final AccessGuard accessGuard;
    private final LocalEventDispatcher localEventDispatcher;

    @Transactional
    public void createPost(Long userId, Long teamId, String title, String description) {
        accessGuard.requireTeamWriter(userId, teamId);

        Post post = postBuilder(teamId, title, description, userId);
        postRepository.save(post);
        localEventDispatcher.dispatchToRabbitMQ(internalEventBuilder(post, teamId));

        CachePost cachePost = PostProvider.toCachePost(post);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                postRedisDao.savePost(teamId, cachePost);
            }
        });
    }

    private Post postBuilder(Long teamId, String title, String description, Long userId) {
        Team team = teamRepository.getReferenceById(teamId);
        LocalDateTime now = LocalDateTime.now();
        return Post.builder()
                .postId(snowflakeIdGenerator.nextId())
                .title(title)
                .description(description)
                .status(EntityStatus.DEFAULT.getValue())
                .createAt(now)
                .createBy(userId)
                .updateAt(now)
                .updateBy(userId)
                .team(team)
                .teamId(teamId)
                .build();
    }

    private InternalEvent<PostPayload> internalEventBuilder(Post post, Long teamId) {
        PostPayload payload = PostPayload.builder()
                .postId(post.getPostId())
                .title(post.getTitle())
                .description(post.getDescription())
                .status(post.getStatus())
                .createAt(post.getCreateAt())
                .createBy(post.getCreateBy())
                .updateAt(post.getUpdateAt())
                .updateBy(post.getUpdateBy())
                .teamId(teamId)
                .build();
        return InternalEvent.<PostPayload>builder()
                .payload(payload)
                .eventType(RealtimeEvent.CREATE_POST.getEventName())
                .destination(WebsocketDestination.TEAM.getDestination(teamId))
                .build();
    }
}
