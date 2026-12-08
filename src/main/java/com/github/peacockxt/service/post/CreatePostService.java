package com.github.peacockxt.service.post;

import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.dto.event.PostPayload;
import com.github.peacockxt.infrastructure.cache.PostRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheMembership;
import com.github.peacockxt.infrastructure.cache.models.CachePost;
import com.github.peacockxt.infrastructure.cache.models.CacheTeam;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import com.github.peacockxt.infrastructure.messagequeue.LocalEventDispatcher;
import com.github.peacockxt.models.Post;
import com.github.peacockxt.models.Team;
import com.github.peacockxt.models.customexception.BusinessLogicException;
import com.github.peacockxt.repository.implementation.PostRepository;
import com.github.peacockxt.repository.implementation.TeamRepository;
import com.github.peacockxt.service.SnowflakeIdGenerator;
import com.github.peacockxt.service.provider.MembershipProvider;
import com.github.peacockxt.service.provider.TeamProvider;
import com.github.peacockxt.service.provider.UserProvider;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;

@Service
@Slf4j
@AllArgsConstructor
public class CreatePostService {
    private static final String DELETED_STATUS = "DELETED";
    private static final String READER_ROLE = "READER";

    private final PostRepository postRepository;
    private final TeamRepository teamRepository;
    private final PostRedisDao postRedisDao;
    private final SnowflakeIdGenerator snowflakeIdGenerator;
    private final UserProvider userProvider;
    private final TeamProvider teamProvider;
    private final MembershipProvider membershipProvider;
    private final LocalEventDispatcher localEventDispatcher;

    private final String defaultStatus = "DEFAULT";
    private final String event_name = "CREATE_POST";

    @Transactional
    public void createPost(Long userId, Long teamId, Long membershipId, String title, String description) {
        validateCanCreate(userId, membershipId, teamId , title);
        Post post = postBuilder(teamId, title, description, userId);
        postRepository.save(post);
        localEventDispatcher.dispatchToRabbitMQ(internalEventBuilder(post, teamId));

        CachePost cachePost = CachePost.builder()
                .postId(post.getPostId())
                .title(post.getTitle())
                .description(post.getDescription())
                .status(post.getStatus())
                .createAt(post.getCreateAt())
                .updateAt(post.getUpdateAt())
                .createBy(post.getCreateBy())
                .updateBy(post.getUpdateBy())
                .teamId(teamId)
                .build();

        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                savePostToCache(cachePost, teamId);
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
                .status(defaultStatus)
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
                .eventType(event_name)
                .destination(WebsocketDestination.TEAM.getDestination(teamId))
                .build();
    }

    /**
     * Self-contained guard specific to CreatePostService (decoupled from PostPolicy).
     */
    private void validateCanCreate(Long userId, Long membershipId, Long teamId, String title) {
        // [FIX BUG 500] Reject null/blank title upfront to return HTTP 400 instead of an SQL NOT NULL error.
        if (title == null || title.isBlank()) {
            throw new BusinessLogicException("Post title must not be blank");
        }
        if (userId == null || !userProvider.hasUser(userId)) {
            throw new BusinessLogicException("user does not exist");
        }
        CacheTeam team = teamProvider.getTeam(teamId);
        if (team == null || DELETED_STATUS.equals(team.getStatus())) {
            throw new BusinessLogicException("team does not exist");
        }

        // [FIX IDOR & READER BYPASS] Validate that the membership exists and matches both userId and teamId
        // before checking the role -> blocks non-team members and prevents using another user's membershipId.
        CacheMembership membership = membershipProvider.getMembership(membershipId);
        if (membership == null) {
            throw new BusinessLogicException("membership not found");
        }
        if (!userId.equals(membership.getUserId())) {
            throw new BusinessLogicException("membership does not belong to user");
        }
        if (!teamId.equals(membership.getTeamId())) {
            throw new BusinessLogicException("membership does not belong to team");
        }
        if (READER_ROLE.equals(membership.getRole())) {
            throw new BusinessLogicException("team permission is reader");
        }
    }

    private void savePostToCache(CachePost post, Long teamId) {
        postRedisDao.savePost(teamId, post);
    }
}
