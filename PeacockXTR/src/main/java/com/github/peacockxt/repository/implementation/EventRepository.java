package com.github.peacockxt.repository.implementation;

import com.github.peacockxt.models.Event;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface EventRepository extends JpaRepository<Event, Long> {

    @Query("SELECT e FROM Event e WHERE e.team.teamId = :teamId AND e.eventId IN :eventIds ORDER BY e.eventId DESC")
    List<Event> fetchEventBatchByEventId(@Param("teamId") Long teamId,
                                         @Param("eventIds") List<Long> eventIds);

    @Query("SELECT e.eventId FROM Event e " +
            "WHERE e.team.teamId = :teamId AND e.eventId < :cursorId AND e.status != 'DELETED' " +
            " ORDER BY e.eventId DESC")
    List<Long> getIndexByTeamIdAndCursorId(@Param("teamId") Long teamId,
                                           @Param("cursorId") Long cursorId,
                                           Pageable pageable);
}