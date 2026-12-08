package com.github.peacockxt.service.post;

import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.dto.event.PostPayload;
import com.github.peacockxt.infrastructure.cache.PostRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheMembership;
import com.github.peacockxt.infrastructure.cache.models.CacheTeam;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import com.github.peacockxt.infrastructure.messagequeue.LocalEventDispatcher;
import com.github.peacockxt.models.Post;
import com.github.peacockxt.models.customexception.BusinessLogicException;
import com.github.peacockxt.repository.implementation.PostRepository;
import com.github.peacockxt.service.provider.MembershipProvider;
import com.github.peacockxt.service.provider.TeamProvider;
import com.github.peacockxt.service.provider.UserProvider;
import jakarta.transaction.Transactional;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;

@Service
@Slf4j
@AllArgsConstructor
public class UpdatePostService {
    private static final String DELETED_STATUS = "DELETED";
    private static final String READER_ROLE = "READER";

    private final PostRepository postRepository;
    private final PostRedisDao postRedisDao;
    private final UserProvider userProvider;
    private final TeamProvider teamProvider;
    private final MembershipProvider membershipProvider;
    private final LocalEventDispatcher localEventDispatcher;

    private final String updatedStatus = "UPDATED";
    private final String event_name = "UPDATE_POST";
    @Transactional
    public void updatePost(Long postId, Long updaterId, String title,
                           String description, Long membershipId, Long teamId) {
        Post post = postRepository.findById(postId).orElse(null);
        validateCanUpdate(post, updaterId, membershipId, teamId , title );
        assert post != null;
        post.setStatus(updatedStatus);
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
                .eventType(event_name)
                .destination(WebsocketDestination.TEAM.getDestination(teamId))
                .payload(postPayload)
                .build();
    }
    /**
     * Self-contained guard specific to UpdatePostService (decoupled from PostPolicy).
     */
    private void validateCanUpdate(Post post, Long updaterId, Long membershipId, Long teamId, String title) {
        if (title == null || title.isBlank()) {
            throw new BusinessLogicException("Post title must not be blank");
        }
        if (updaterId == null || !userProvider.hasUser(updaterId)) {
            throw new BusinessLogicException("user does not exist");
        }
        CacheTeam team = teamProvider.getTeam(teamId);
        if (team == null || DELETED_STATUS.equals(team.getStatus())) {
            throw new BusinessLogicException("team does not exist");
        }

        // Validate that the membership matches both userId and teamId.
        CacheMembership membership = membershipProvider.getMembership(membershipId);
        if (membership == null) {
            throw new BusinessLogicException("membership not found");
        }
        if (!updaterId.equals(membership.getUserId())) {
            throw new BusinessLogicException("membership does not belong to user");
        }
        if (!teamId.equals(membership.getTeamId())) {
            throw new BusinessLogicException("membership does not belong to team");
        }
        if (READER_ROLE.equals(membership.getRole())) {
            throw new BusinessLogicException("user does not have permission");
        }

        if (post == null) {
            throw new BusinessLogicException("post not found");
        }
        // [FIX CROSS-TEAM IDOR] Enforce that the post belongs to the teamId specified in the URL.
        if (!teamId.equals(post.getTeamId())) {
            throw new BusinessLogicException("Post does not belong to this team");
        }
        // [FIX TOMBSTONE RESURRECTION] Prevent updating a soft-deleted post.
        if (DELETED_STATUS.equals(post.getStatus())) {
            throw new BusinessLogicException("Cannot update a deleted post");
        }
        if (!updaterId.equals(post.getCreateBy())) {
            throw new BusinessLogicException("user is not post creator");
        }
    }

}