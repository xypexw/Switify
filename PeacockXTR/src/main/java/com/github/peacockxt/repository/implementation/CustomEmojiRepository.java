package com.github.peacockxt.repository.implementation;

import com.github.peacockxt.models.CustomEmoji;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface CustomEmojiRepository extends JpaRepository<CustomEmoji, Long> {

    @Query("SELECT e FROM CustomEmoji e WHERE e.team.teamId = :teamId " +
            "AND e.emojiName = :EmojiName AND e.status != 'DELETED'")
    CustomEmoji getCustomEmojiByTeamIdAndEmojiName(@Param("teamId") Long teamId,
                                                   @Param("EmojiName") String emojiName);

    @Query("SELECT e FROM CustomEmoji e " +
            "WHERE e.team.teamId = :teamId AND e.status = :status")
    List<CustomEmoji> getCustomEmojisByTeamId(@Param("teamId") Long teamId,
                                              @Param("status") String status);

    @Query("SELECT e FROM CustomEmoji e WHERE e.team.teamId = :teamId " +
            "AND e.emojiName = :emojiName AND e.status = 'DELETED'")
    Optional<CustomEmoji> findDeletedEmoji(@Param("teamId") Long teamId,
                                           @Param("emojiName") String emojiName);
}