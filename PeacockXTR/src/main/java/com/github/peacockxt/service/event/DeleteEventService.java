package com.github.peacockxt.service.event;

import com.github.peacockxt.dto.event.EventPayload;
import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.infrastructure.cache.EventRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheMembership;
import com.github.peacockxt.infrastructure.cache.models.CacheTeam;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import com.github.peacockxt.infrastructure.messagequeue.LocalEventDispatcher;
import com.github.peacockxt.models.Event;
import com.github.peacockxt.models.customexception.BusinessLogicException;
import com.github.peacockxt.repository.implementation.EventRepository;
import com.github.peacockxt.service.provider.MembershipProvider;
import com.github.peacockxt.service.provider.TeamPermission;
import com.github.peacockxt.service.provider.TeamProvider;
import com.github.peacockxt.service.provider.UserProvider;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
@Slf4j
@AllArgsConstructor
public class DeleteEventService {

    private static final String STATUS_DELETED = "DELETED";
    private static final String READER_ROLE = "READER";
    private final String event_name = "DELETE_EVENT";
    private final LocalEventDispatcher localEventDispatcher;
    private final EventRepository eventRepository;
    private final EventRedisDao eventRedisDao;
    private final TeamProvider teamProvider;
    private final UserProvider userProvider;             // [FIX BUG 6]
    private final MembershipProvider membershipProvider; // [FIX BUG 6]
    private final TeamPermission teamPermission;         // [FIX BUG 6]

    @Transactional
    public void deleteEvent(Long teamId, Long eventId, Long userId, Long membershipId) {

        // [FIX BUG 2] Kiểm tra team tồn tại và chưa bị xóa mềm.
        CacheTeam team = teamProvider.getTeam(teamId);
        if (team == null || STATUS_DELETED.equals(team.getStatus())) {
            throw new BusinessLogicException("Team does not exist");
        }

        // [FIX BUG 6 - Auth & Membership] Chặn user ảo / người ngoài team / READER.
        if (userId == null || !userProvider.hasUser(userId)) {
            throw new BusinessLogicException("User does not exist");
        }
        if (membershipId == null) {
            throw new BusinessLogicException("Membership ID is required");
        }
        CacheMembership membership = membershipProvider.getMembership(membershipId);
        if (membership == null) {
            throw new BusinessLogicException("Membership does not exist");
        }
        if (!userId.equals(membership.getUserId())) {
            throw new BusinessLogicException("User ID does not match membership");
        }
        if (!teamId.equals(membership.getTeamId())) {
            throw new BusinessLogicException("User does not belong to this team");
        }
        if (READER_ROLE.equals(membership.getRole())) {
            throw new BusinessLogicException("User does not have permission to delete event");
        }

        // Kiểm tra event tồn tại và thuộc đúng teamId trên URL.
        Event event = eventRepository.findById(eventId).orElse(null);
        if (event == null || !teamId.equals(event.getTeamId())) {
            throw new BusinessLogicException("Event does not exist");
        }

        // [FIX BUG 6 - Double-delete] Chặn xóa lặp event đã DELETED (không bắn trùng DELETE_EVENT).
        if (STATUS_DELETED.equals(event.getStatus())) {
            throw new BusinessLogicException("Event is already deleted");
        }

        // [FIX BUG 6 - Ownership/Role] Chỉ người tạo event hoặc Team Admin mới được xóa.
        boolean isCreator = userId.equals(event.getCreateBy());
        boolean isAdmin = teamPermission.isTeamAdmin(membershipId, userId);
        if (!isCreator && !isAdmin) {
            throw new BusinessLogicException("User must be Creator or Team Admin to delete this event");
        }


        if (!teamProvider.hasTeam(teamId)) {
            throw new BusinessLogicException("Team does not exist");
        }

        event.setStatus(STATUS_DELETED);
        eventRepository.save(event);

        localEventDispatcher.dispatchToRabbitMQ(internalEventBuilder(event, teamId));

        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                deleteFromCache(teamId, eventId);
            }
        });
    }

    private InternalEvent<EventPayload> internalEventBuilder(Event event, Long teamId) {
        EventPayload payload = EventPayload.builder()
                .eventId(event.getEventId())
                .status(STATUS_DELETED)
                .build();
        return InternalEvent.<EventPayload>builder()
                .eventType(event_name)
                .payload(payload)
                .destination(WebsocketDestination.TEAM.getDestination(teamId))
                .build();
    }

    private void deleteFromCache(Long teamId, Long eventId) {
        eventRedisDao.deleteEvent(teamId, eventId);
    }
}
