package com.github.peacockxt.filter.websocket;

import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.security.guard.AccessGuard;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class WebSocketSecurityService {

    private final AccessGuard accessGuard;

    Boolean userAuthorized(Long userId) {
        try {
            accessGuard.requireActiveCaller(userId);
            return true;
        } catch (AppException e) {
            return false;
        }
    }

    Boolean teamAuthorized(Long userId, Long teamId) {
        try {
            accessGuard.requireTeamMember(userId, teamId);
            return true;
        } catch (AppException e) {
            return false;
        }
    }

    Boolean postAuthorized(Long userId, Long postId) {
        try {
            accessGuard.requirePostAccess(userId, postId, null, false);
            return true;
        } catch (AppException e) {
            return false;
        }
    }

    Boolean privateSessionAuthorized(Long userId, Long privateSessionId) {
        try {
            accessGuard.requireSessionParticipant(userId, privateSessionId);
            return true;
        } catch (AppException e) {
            return false;
        }
    }

    public boolean channelAuthorized(Long userId, Long channelId) {
        try {
            accessGuard.requireChannelAccess(userId, channelId, null, false);
            return true;
        } catch (AppException e) {
            return false;
        }
    }
}
