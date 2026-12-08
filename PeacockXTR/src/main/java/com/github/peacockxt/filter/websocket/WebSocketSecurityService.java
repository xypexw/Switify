package com.github.peacockxt.filter.websocket;

import com.github.peacockxt.infrastructure.cache.models.CacheChannel;
import com.github.peacockxt.infrastructure.cache.models.CachePost;
import com.github.peacockxt.infrastructure.cache.models.CachePrivateSession;
import com.github.peacockxt.infrastructure.cache.models.CacheTeam;
import com.github.peacockxt.service.provider.ChannelProvider;
import com.github.peacockxt.service.provider.MembershipProvider;
import com.github.peacockxt.service.provider.PostProvider;
import com.github.peacockxt.service.provider.PrivateSessionProvider;
import com.github.peacockxt.service.provider.TeamProvider;
import com.github.peacockxt.service.provider.UserProvider;
import lombok.AllArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Objects;

@Service
@AllArgsConstructor
public class WebSocketSecurityService {

    private static final String DELETED_STATUS = "DELETED";

    private final PostProvider postProvider;
    private final ChannelProvider channelProvider;
    private final TeamProvider teamProvider;
    private final MembershipProvider membershipProvider;
    private final PrivateSessionProvider privateSessionProvider;
    private final UserProvider userProvider;

    // Defense-in-depth: verify the user exists when opening a personal USER WebSocket topic
    // (guards against stale tickets or recently deleted users).
    Boolean userAuthorized(Long userId) {
        return userId != null && userId > 0 && userProvider.hasUser(userId);
    }

    Boolean teamAuthorized(Long userId, Long teamId) {
        if (userId == null || teamId == null) return false;

        CacheTeam team = teamProvider.getTeam(teamId);
        // Reject WebSocket connections targeting a soft-deleted team
        if (team == null || DELETED_STATUS.equals(team.getStatus())) return false;

        return membershipProvider.getMembershipByUserAndTeam(userId, teamId) != null;
    }

    Boolean postAuthorized(Long userId, Long postId) {
        if (userId == null || postId == null) return false;

        CachePost post = postProvider.getPost(postId);
        // Reject WebSocket connections targeting a soft-deleted post (also validates parent team & membership)
        if (post == null || post.getTeamId() == null || DELETED_STATUS.equals(post.getStatus())) {
            return false;
        }

        return Boolean.TRUE.equals(teamAuthorized(userId, post.getTeamId()));
    }

    Boolean privateSessionAuthorized(Long userId, Long privateSessionId) {
        if (userId == null || privateSessionId == null) {
            return false;
        }

        CachePrivateSession privateSession = privateSessionProvider.getPrivateSession(privateSessionId);
        if (privateSession == null) {
            return false;
        }

        boolean isConnector = Objects.equals(privateSession.getConnectorId(), userId);
        boolean isReceiver = Objects.equals(privateSession.getReceiverId(), userId);

        return isConnector || isReceiver;
    }

    public boolean channelAuthorized(Long userId, Long channelId) {
        if (userId == null || channelId == null) return false;

        CacheChannel channel = channelProvider.getChannel(channelId);
        // Reject WebSocket connections targeting a soft-deleted channel (also validates parent team & membership)
        if (channel == null || channel.getTeamId() == null || DELETED_STATUS.equals(channel.getStatus())) {
            return false;
        }

        return Boolean.TRUE.equals(teamAuthorized(userId, channel.getTeamId()));
    }
}