package com.github.peacockxt.service.post;

import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.dto.event.PostPayload;
import com.github.peacockxt.infrastructure.cache.CommentRedisDao;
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
public class DeletePostService {
    private static final String READER_ROLE = "READER";
    private static final String OWNER_ROLE = "OWNER";
    private static final String ADMIN_ROLE = "ADMIN";

    private final PostRepository postRepository;
    private final PostRedisDao postRedisDao;
    private final CommentRedisDao commentRedisDao;
    private final UserProvider userProvider;
    private final TeamProvider teamProvider;
    private final MembershipProvider membershipProvider;
    private final LocalEventDispatcher localEventDispatcher;

    private final String deletedStatus = "DELETED";
    private final String event_name = "DELETE_POST";
    @Transactional
    public void deletePost(Long postId, Long updaterId, Long membershipId, Long teamId) {
        Post post = postRepository.findById(postId).orElse(null);
        validateCanDelete(post, updaterId, membershipId, teamId);
        post.setStatus(deletedStatus);
        post.setUpdateAt(LocalDateTime.now());
        postRepository.save(post);
        localEventDispatcher.dispatchToRabbitMQ(internalEventBuilder(post, teamId));
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                postRedisDao.deletePostData(postId);
                postRedisDao.deletePostIndex(teamId, postId);
                commentRedisDao.deletePostCommentIndex(postId);
            }
        });
    }

    private InternalEvent<PostPayload> internalEventBuilder(Post post, long teamId) {
        PostPayload postPayload = PostPayload.builder()
                .postId(post.getPostId())
                .teamId(teamId)
                .build();
        return InternalEvent.<PostPayload>builder()
                .eventType(event_name)
                .payload(postPayload)
                .destination(WebsocketDestination.TEAM.getDestination(teamId))
                .build();
    }

    private void validateCanDelete(Post post, Long updaterId, Long membershipId, Long teamId) {
        if (updaterId == null || !userProvider.hasUser(updaterId)) {
            throw new BusinessLogicException("User does not exist");
        }
        CacheTeam team = teamProvider.getTeam(teamId);
        if (team == null || deletedStatus.equals(team.getStatus())) {
            throw new BusinessLogicException("Team does not exist");
        }

        // Validate that the membership belongs to the specified userId and teamId.
        CacheMembership membership = membershipProvider.getMembership(membershipId);
        if (membership == null) {
            throw new BusinessLogicException("Membership not found");
        }
        if (!updaterId.equals(membership.getUserId())) {
            throw new BusinessLogicException("Membership does not belong to user");
        }
        if (!teamId.equals(membership.getTeamId())) {
            throw new BusinessLogicException("Membership does not belong to team");
        }
        if (READER_ROLE.equals(membership.getRole())) {
            throw new BusinessLogicException("User does not have permission");
        }

        if (post == null) {
            throw new BusinessLogicException("Post not found");
        }
        // [FIX CROSS-TEAM IDOR & ZSET DESYNC] Post must belong to the teamId specified in the URL.
        if (!teamId.equals(post.getTeamId())) {
            throw new BusinessLogicException("Post does not belong to this team");
        }
        // [FIX DOUBLE-DELETE] Prevent duplicate deletion of an already DELETED post to avoid firing duplicate DELETE_POST events.
        if (deletedStatus.equals(post.getStatus())) {
            throw new BusinessLogicException("Post is already deleted");
        }

        boolean isCreator = updaterId.equals(post.getCreateBy());
        boolean isAdmin = OWNER_ROLE.equals(membership.getRole()) || ADMIN_ROLE.equals(membership.getRole());
        if (!isCreator && !isAdmin) {
            throw new BusinessLogicException("User does not have permission");
        }
    }
}
