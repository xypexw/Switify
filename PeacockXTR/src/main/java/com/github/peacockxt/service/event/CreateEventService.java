package com.github.peacockxt.service.event;

import com.github.peacockxt.dto.event.EventPayload;
import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.infrastructure.cache.EventRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheEvent;
import com.github.peacockxt.infrastructure.cache.models.CacheMembership;
import com.github.peacockxt.infrastructure.cache.models.CacheTeam;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import com.github.peacockxt.infrastructure.messagequeue.LocalEventDispatcher;
import com.github.peacockxt.models.Event;
import com.github.peacockxt.models.Team;
import com.github.peacockxt.models.customexception.BusinessLogicException;
import com.github.peacockxt.repository.implementation.EventRepository;
import com.github.peacockxt.repository.implementation.TeamRepository;
import com.github.peacockxt.service.SnowflakeIdGenerator;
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
public class CreateEventService {

    private static final String DEFAULT_STATUS = "DEFAULT";
    private static final String DELETED_STATUS = "DELETED";
    private static final String READER_ROLE = "READER";

    private final LocalEventDispatcher localEventDispatcher;
    private final String event_name = "CREATE_EVENT";
    private final EventRepository eventRepository;
    private final EventRedisDao eventRedisDao;
    private final TeamRepository teamRepository;
    private final TeamProvider teamProvider;
    private final UserProvider userProvider;             // [FIX BUG 3]
    private final MembershipProvider membershipProvider; // [FIX BUG 3]
    private final SnowflakeIdGenerator snowflakeIdGenerator;

    @Transactional
    public void createEvent(String title, String content, Long creatorId, Long membershipId,
                            LocalDateTime startTime, LocalDateTime endTime, Long teamId) {

        validateCreate(title, creatorId, membershipId, startTime, endTime, teamId);

        Event event = eventBuilder(title, content, creatorId, startTime, endTime, teamId);
        eventRepository.save(event);

        localEventDispatcher.dispatchToRabbitMQ(internalEventBuilder(event, teamId));

        CacheEvent cacheEvent = CacheEvent.builder()
                .eventId(event.getEventId())
                .title(event.getTitle())
                .content(event.getContent())
                .status(event.getStatus())
                .createBy(event.getCreateBy())
                .createAt(event.getCreateAt())
                .startTime(event.getStartTime())
                .endTime(event.getEndTime())
                .teamId(teamId)
                .build();

        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                eventRedisDao.saveEvent(teamId, cacheEvent);
            }
        });
    }

    /**
     * Self-contained guard của riêng CreateEventService.
     */
    private void validateCreate(String title, Long creatorId, Long membershipId,
                                LocalDateTime startTime, LocalDateTime endTime, Long teamId) {
        // [FIX BUG 4] Chặn title null/rỗng để trả HTTP 400 thay vì lọt xuống MySQL gây 500.
        if (title == null || title.isBlank()) {
            throw new BusinessLogicException("Event title must not be blank");
        }

        // [FIX BUG 5] Chặn thời gian null hoặc endTime <= startTime.
        if (startTime == null || endTime == null) {
            throw new BusinessLogicException("Event startTime and endTime are required");
        }
        if (!endTime.isAfter(startTime)) {
            throw new BusinessLogicException("Event endTime must be after startTime");
        }

        // [FIX BUG 2 & 5] Chặn tạo event trong team không tồn tại hoặc đã bị xóa mềm.
        CacheTeam team = teamProvider.getTeam(teamId);
        if (team == null || DELETED_STATUS.equals(team.getStatus())) {
            throw new BusinessLogicException("Team does not exist");
        }

        // [FIX BUG 3] Kiểm tra user tồn tại, thuộc đúng team, và không phải READER.
        if (creatorId == null || !userProvider.hasUser(creatorId)) {
            throw new BusinessLogicException("User does not exist");
        }
        if (membershipId == null) {
            throw new BusinessLogicException("Membership ID is required");
        }
        CacheMembership membership = membershipProvider.getMembership(membershipId);
        if (membership == null) {
            throw new BusinessLogicException("Membership does not exist");
        }
        if (!creatorId.equals(membership.getUserId())) {
            throw new BusinessLogicException("User ID does not match membership");
        }
        if (!teamId.equals(membership.getTeamId())) {
            throw new BusinessLogicException("User does not belong to this team");
        }
        if (READER_ROLE.equals(membership.getRole())) {
            throw new BusinessLogicException("User does not have permission to create event");
        }
    }

    private Event eventBuilder(String title, String content, Long creatorId, LocalDateTime startTime,
                               LocalDateTime endTime, Long teamId) {
        Team team = teamRepository.getReferenceById(teamId);
        return Event.builder()
                .eventId(snowflakeIdGenerator.nextId())
                .title(title)
                .content(content)
                .createAt(LocalDateTime.now())
                .startTime(startTime)
                .endTime(endTime)
                .status(DEFAULT_STATUS)
                .createBy(creatorId)
                .team(team)
                .teamId(teamId)
                .build();
    }

    private InternalEvent<EventPayload> internalEventBuilder(Event event, Long teamId) {
        EventPayload payload = EventPayload.builder()
                .eventId(event.getEventId())
                .title(event.getTitle())
                .content(event.getContent())
                .createAt(event.getCreateAt())
                .startTime(event.getStartTime())
                .endTime(event.getEndTime())
                .status(DEFAULT_STATUS)
                .build();
        return InternalEvent.<EventPayload>builder()
                .eventType(event_name)
                .payload(payload)
                .destination(WebsocketDestination.TEAM.getDestination(teamId))
                .build();
    }
}
