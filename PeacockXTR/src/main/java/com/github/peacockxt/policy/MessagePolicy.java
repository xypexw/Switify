package com.github.peacockxt.policy;

import com.github.peacockxt.infrastructure.cache.models.CacheChannel;
import com.github.peacockxt.infrastructure.cache.models.CacheMembership;
import com.github.peacockxt.infrastructure.cache.models.CacheMessage;
import com.github.peacockxt.models.Message;
import com.github.peacockxt.models.customexception.BusinessLogicException;
import com.github.peacockxt.service.provider.ChannelProvider;
import com.github.peacockxt.service.provider.MembershipProvider;
import com.github.peacockxt.service.provider.MessageProvider;
import com.github.peacockxt.service.provider.TeamPermission;
import com.github.peacockxt.service.provider.UserProvider;
import lombok.AllArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Objects;

@Component
@AllArgsConstructor
public class MessagePolicy {
    private static final String DELETED_STATUS = "DELETED";

    private final MembershipProvider membershipProvider;
    private final TeamPermission teamPermission;
    private final ChannelProvider channelProvider;
    private final UserProvider userProvider;
    private final MessageProvider messageProvider;

    /**
     * Validates channel write access and membership ownership/team binding (also used by
     * {@code PrivateStorageController} when issuing {@code MESSAGE_FILE} upload policies).
     */
    public void validateCanCreateMessage(Long channelId, Long membershipId, Long userId) {
        CacheChannel channel = validateActiveChannel(channelId);
        validateUserAndMembership(channel, membershipId, userId);

        if (teamPermission.isReader(membershipId, userId)) {
            throw new BusinessLogicException("creating message is not allowed for reader membership");
        }
    }

    /**
     * Full validation for {@code CreateMessageService}: enforces channel/membership permissions,
     * rejects null/blank content, and prevents cross-channel/cross-team {@code replyId} leaks.
     */
    public void validateCanCreateMessage(
            Long channelId,
            Long membershipId,
            Long userId,
            String content,
            Long replyId
    ) {
        validateCanCreateMessage(channelId, membershipId, userId);
        validateContentNotBlank(content);

        if (replyId != null) {
            CacheMessage replyTarget = messageProvider.getMessage(replyId);
            if (replyTarget == null || !Objects.equals(channelId, replyTarget.getChannelId())) {
                throw new BusinessLogicException("Reply target message does not exist in this channel");
            }
        }
    }

    /**
     * Enforces 4-layer edit authorization:
     * 1) Active channel with user/membership ownership and team binding.
     * 2) Message belongs to {@code channelId} (blocks cross-channel IDOR).
     * 3) Author-only edit, non-READER role, and non-DELETED message (prevents tombstone resurrection).
     * 4) Non-null, non-blank content.
     */
    public void validateCanEditMessage(
            Long channelId,
            Message message,
            Long userId,
            Long membershipId,
            String content
    ) {
        CacheChannel channel = validateActiveChannel(channelId);
        validateUserAndMembership(channel, membershipId, userId);
        validateMessageBelongsToChannel(channelId, message);

        // 1) Verify message authorship first
        if (!Objects.equals(userId, message.getSenderId())) {
            throw new BusinessLogicException("User is not authorized to edit this message");
        }
        // 2) Block authors demoted to READER from editing old messages
        if (teamPermission.isReader(membershipId, userId)) {
            throw new BusinessLogicException("editing message is not allowed for reader membership");
        }
        // 3) Reject edits on soft-deleted messages and validate content
        if (DELETED_STATUS.equals(message.getStatus())) {
            throw new BusinessLogicException("Cannot edit a deleted message");
        }
        validateContentNotBlank(content);

        validateContentNotBlank(content);
    }

    /**
     * Validates channel message deletion, blocking cross-channel IDOR and non-author deletes.
     */
    public void validateCanDeleteMessage(
            Long channelId,
            Message message,
            Long userId,
            Long membershipId
    ) {
        CacheChannel channel = validateActiveChannel(channelId);
        validateUserAndMembership(channel, membershipId, userId);
        validateMessageBelongsToChannel(channelId, message);

        // Check authorship before DELETED status to avoid leaking deletion state to outsiders
        if (!Objects.equals(userId, message.getSenderId())) {
            throw new BusinessLogicException("User is not authorized to delete this message");
        }
        if (DELETED_STATUS.equals(message.getStatus())) {
            throw new BusinessLogicException("Message is already deleted");
        }
    }

    /**
     * Validates read access to a channel for {@code ReadMessageService} and {@code PrivateStorageController}.
     */
    public void validateCanReadMessage(Long channelId, Long membershipId) {
        CacheChannel channel = channelProvider.getChannel(channelId);
        if (channel == null) {
            throw new BusinessLogicException("Channel with id " + channelId + " does not exist");
        }
        if (DELETED_STATUS.equals(channel.getStatus())) {
            throw new BusinessLogicException("read message is not allowed for deleted channel");
        }
        CacheMembership membership = membershipProvider.getMembership(membershipId);
        if (membership == null) {
            throw new BusinessLogicException("Membership does not exist");
        }
        if (!Objects.equals(channel.getTeamId(), membership.getTeamId())) {
            throw new BusinessLogicException("membership is not belong to this team");
        }
    }

    // Shared validation helpers

    private CacheChannel validateActiveChannel(Long channelId) {
        CacheChannel channel = channelProvider.getChannel(channelId);
        if (channel == null) {
            throw new BusinessLogicException("Channel with id " + channelId + " does not exist");
        }
        if (DELETED_STATUS.equals(channel.getStatus())) {
            throw new BusinessLogicException("Channel with id " + channelId + " is DELETED");
        }
        return channel;
    }

    private void validateUserAndMembership(CacheChannel channel, Long membershipId, Long userId) {
        if (userId == null || !userProvider.hasUser(userId)) {
            throw new BusinessLogicException("User is not exist");
        }
        CacheMembership membership = membershipProvider.getMembership(membershipId);
        if (membership == null) {
            throw new BusinessLogicException("Membership does not exist");
        }
        // Prevent spoofing another user's membershipId
        if (!Objects.equals(membership.getUserId(), userId)) {
            throw new BusinessLogicException("Membership does not belong to this user");
        }
        // Prevent cross-team access to another team's channel
        if (!Objects.equals(channel.getTeamId(), membership.getTeamId())) {
            throw new BusinessLogicException("membership is not belong to this team");
        }
    }

    private void validateMessageBelongsToChannel(Long channelId, Message message) {
        if (message == null) {
            throw new BusinessLogicException("Message does not exist");
        }
        // Prevent cross-channel IDOR via mismatched channelId and messageId
        if (!Objects.equals(channelId, message.getChannelId())) {
            throw new BusinessLogicException("Message does not belong to this channel");
        }
    }

    private void validateContentNotBlank(String content) {
        // Reject null/blank content before hitting the DB NOT NULL constraint (HTTP 400 instead of 500)
        if (content == null || content.isBlank()) {
            throw new BusinessLogicException("Message content must not be null or blank");
        }
    }
}