package com.github.peacockxt.service.event;

import com.github.peacockxt.dto.event.EventPayload;
import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.EventRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheMembership;
import com.github.peacockxt.infrastructure.constants.RealtimeEvent;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import com.github.peacockxt.infrastructure.messagequeue.LocalEventDispatcher;
import com.github.peacockxt.models.Event;
import com.github.peacockxt.models.constant.EntityStatus;
import com.github.peacockxt.models.constant.TeamRole;
import com.github.peacockxt.repository.implementation.EventRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
@Slf4j
@RequiredArgsConstructor
public class DeleteEventService {

    private final LocalEventDispatcher localEventDispatcher;
    private final EventRepository eventRepository;
    private final EventRedisDao eventRedisDao;
    private final AccessGuard accessGuard;

    @Transactional
    public void deleteEvent(Long teamId, Long eventId, Long userId) {
        CacheMembership membership = accessGuard.requireTeamWriter(userId, teamId);

        Event event = eventRepository.findById(eventId).orElse(null);
        if (event == null || !teamId.equals(event.getTeamId())) {
            throw AppException.notFound("Event not found in this team");
        }
        if (EntityStatus.DELETED.matches(event.getStatus())) {
            throw AppException.conflict("Event is already deleted");
        }

        boolean isCreator = userId.equals(event.getCreateBy());
        if (!isCreator && !TeamRole.isTeamAdmin(membership.getRole())) {
            throw AppException.forbidden("User must be Creator or Team Admin to delete this event");
        }

        event.setStatus(EntityStatus.DELETED.getValue());
        eventRepository.save(event);

        localEventDispatcher.dispatchToRabbitMQ(internalEventBuilder(event, teamId));

        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                eventRedisDao.deleteEvent(teamId, eventId);
            }
        });
    }

    private InternalEvent<EventPayload> internalEventBuilder(Event event, Long teamId) {
        EventPayload payload = EventPayload.builder()
                .eventId(event.getEventId())
                .status(EntityStatus.DELETED.getValue())
                .build();
        return InternalEvent.<EventPayload>builder()
                .eventType(RealtimeEvent.DELETE_EVENT.getEventName())
                .payload(payload)
                .destination(WebsocketDestination.TEAM.getDestination(teamId))
                .build();
    }
}
