package com.github.peacockxt.infrastructure.cache;

import com.github.peacockxt.infrastructure.cache.models.CacheMembership;
import com.github.peacockxt.infrastructure.constants.RedisKey;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

@Component
@RequiredArgsConstructor
public class MembershipRedisDao {

    private static final DefaultRedisScript<Long> ADD_IF_EXISTS_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('EXISTS', KEYS[1]) == 1 then " +
                    "  redis.call('SADD', KEYS[1], ARGV[1]); " +
                    "  redis.call('EXPIRE', KEYS[1], tonumber(ARGV[2])); " +
                    "  return 1; " +
                    "end; " +
                    "return 0;",
            Long.class
    );

    private static final DefaultRedisScript<Long> REPLACE_SET_SCRIPT = new DefaultRedisScript<>(
            "redis.call('DEL', KEYS[1]); " +
                    "for i = 2, #ARGV, 500 do " +
                    "  redis.call('SADD', KEYS[1], unpack(ARGV, i, math.min(i + 499, #ARGV))); " +
                    "end; " +
                    "redis.call('EXPIRE', KEYS[1], tonumber(ARGV[1])); " +
                    "return 1;",
            Long.class
    );

    private final RedisTemplate<String, CacheMembership> membershipRedisTemplate;
    private final StringRedisTemplate stringRedisTemplate;
    private final RedisBatch redisBatch;
    private final RedisOperationGuard redisGuard;

    private Duration addJitter(Duration baseTtl) {
        if (baseTtl == null) return null;
        return baseTtl.plusSeconds(ThreadLocalRandom.current().nextLong(1800));
    }

    private Set<Long> parseLongSet(Set<String> raw) {
        if (raw == null || raw.isEmpty()) return Collections.emptySet();
        Set<Long> result = new LinkedHashSet<>(raw.size());
        for (String s : raw) {
            result.add(Long.parseLong(s));
        }
        return result;
    }

    private void replaceSetAtomically(String key, List<Long> ids, Duration baseTtl) {
        List<String> validIds = ids.stream()
                .filter(Objects::nonNull)
                .map(String::valueOf)
                .toList();
        if (validIds.isEmpty()) return;

        Object[] args = new Object[validIds.size() + 1];
        args[0] = String.valueOf(addJitter(baseTtl).getSeconds());
        for (int i = 0; i < validIds.size(); i++) {
            args[i + 1] = validIds.get(i);
        }
        stringRedisTemplate.execute(REPLACE_SET_SCRIPT, Collections.singletonList(key), args);
    }

    // ================= Entity Cache (USER_TEAM_MBS) =================

    public CacheMembership getMembershipByUserAndTeam(Long userId, Long teamId) {
        if (userId == null || teamId == null) return null;
        return redisGuard.safeRead(
                () -> membershipRedisTemplate.opsForValue().get(RedisKey.USER_TEAM_MBS.build(userId, teamId)),
                null,
                "getMembershipByUserAndTeam [User: " + userId + ", Team: " + teamId + "]"
        );
    }

    public List<CacheMembership> getMembershipsByUserAndTeams(Long userId, List<Long> teamIds) {
        if (userId == null || teamIds == null || teamIds.isEmpty()) return Collections.emptyList();
        return redisGuard.safeRead(
                () -> {
                    List<String> keys = teamIds.stream()
                            .filter(Objects::nonNull)
                            .map(teamId -> RedisKey.USER_TEAM_MBS.build(userId, teamId))
                            .toList();
                    if (keys.isEmpty()) return Collections.emptyList();
                    List<CacheMembership> result = membershipRedisTemplate.opsForValue().multiGet(keys);
                    return (result == null || result.isEmpty()) ? Collections.emptyList() : result;
                },
                Collections.emptyList(),
                "getMembershipsByUserAndTeams [User: " + userId + ", size: " + teamIds.size() + "]"
        );
    }

    public List<CacheMembership> getMembershipsByUsersAndTeam(List<Long> userIds, Long teamId) {
        if (teamId == null || userIds == null || userIds.isEmpty()) return Collections.emptyList();
        return redisGuard.safeRead(
                () -> {
                    List<String> keys = userIds.stream()
                            .filter(Objects::nonNull)
                            .map(userId -> RedisKey.USER_TEAM_MBS.build(userId, teamId))
                            .toList();
                    if (keys.isEmpty()) return Collections.emptyList();
                    List<CacheMembership> result = membershipRedisTemplate.opsForValue().multiGet(keys);
                    return (result == null || result.isEmpty()) ? Collections.emptyList() : result;
                },
                Collections.emptyList(),
                "getMembershipsByUsersAndTeam [Team: " + teamId + ", size: " + userIds.size() + "]"
        );
    }

    public void saveMembershipByUserAndTeam(CacheMembership membership) {
        if (membership == null || membership.getUserId() == null || membership.getTeamId() == null) return;
        redisGuard.safeWrite(
                () -> membershipRedisTemplate.opsForValue().set(
                        RedisKey.USER_TEAM_MBS.build(membership.getUserId(), membership.getTeamId()),
                        membership,
                        addJitter(RedisKey.USER_TEAM_MBS.getTtl())
                ),
                "saveMembershipByUserAndTeam [User: " + membership.getUserId() + ", Team: " + membership.getTeamId() + "]"
        );
    }

    public void saveMembershipByUserAndTeamBatch(List<CacheMembership> memberships) {
        if (memberships == null || memberships.isEmpty()) return;
        redisGuard.safeWrite(
                () -> {
                    Map<String, CacheMembership> membershipMap = new HashMap<>(memberships.size());
                    for (CacheMembership m : memberships) {
                        if (m != null && m.getUserId() != null && m.getTeamId() != null) {
                            membershipMap.put(RedisKey.USER_TEAM_MBS.build(m.getUserId(), m.getTeamId()), m);
                        }
                    }
                    redisBatch.multiSetWithTtl(
                            membershipRedisTemplate,
                            membershipMap,
                            addJitter(RedisKey.USER_TEAM_MBS.getTtl())
                    );
                },
                "saveMembershipByUserAndTeamBatch for " + memberships.size() + " Memberships"
        );
    }

    public void removeMembershipByUserAndTeam(Long userId, Long teamId) {
        if (userId == null || teamId == null) return;
        redisGuard.safeInvalidate(
                () -> membershipRedisTemplate.delete(RedisKey.USER_TEAM_MBS.build(userId, teamId)),
                "removeMembershipByUserAndTeam [User: " + userId + ", Team: " + teamId + "]"
        );
    }

    public void removeMembershipByUserAndTeamBatch(Long teamId, List<Long> userIds) {
        if (teamId == null || userIds == null || userIds.isEmpty()) return;
        redisGuard.safeInvalidate(
                () -> {
                    List<String> keys = userIds.stream()
                            .filter(Objects::nonNull)
                            .map(userId -> RedisKey.USER_TEAM_MBS.build(userId, teamId))
                            .toList();
                    if (!keys.isEmpty()) {
                        membershipRedisTemplate.delete(keys);
                    }
                },
                "removeMembershipByUserAndTeamBatch [Team: " + teamId + ", size: " + userIds.size() + "]"
        );
    }

    // ================= Index Sets (MBS_IN_TEAMS = userIds, USER_MBS = teamIds) =================

    public void addUserToTeamIndex(Long userId, Long teamId) {
        if (userId == null || teamId == null) return;
        redisGuard.safeWrite(
                () -> stringRedisTemplate.execute(
                        ADD_IF_EXISTS_SCRIPT,
                        Collections.singletonList(RedisKey.MBS_IN_TEAMS.build(teamId)),
                        String.valueOf(userId),
                        String.valueOf(addJitter(RedisKey.MBS_IN_TEAMS.getTtl()).getSeconds())
                ),
                "addUserToTeamIndex [User: " + userId + " -> Team: " + teamId + "]"
        );
    }

    public void addTeamToUserIndex(Long teamId, Long userId) {
        if (teamId == null || userId == null) return;
        redisGuard.safeWrite(
                () -> stringRedisTemplate.execute(
                        ADD_IF_EXISTS_SCRIPT,
                        Collections.singletonList(RedisKey.USER_MBS.build(userId)),
                        String.valueOf(teamId),
                        String.valueOf(addJitter(RedisKey.USER_MBS.getTtl()).getSeconds())
                ),
                "addTeamToUserIndex [Team: " + teamId + " -> User: " + userId + "]"
        );
    }

    public Set<Long> getAllUserIdsInTeam(Long teamId) {
        if (teamId == null) return Collections.emptySet();
        return redisGuard.safeRead(
                () -> parseLongSet(stringRedisTemplate.opsForSet().members(RedisKey.MBS_IN_TEAMS.build(teamId))),
                Collections.emptySet(),
                "getAllUserIdsInTeam for Team: " + teamId
        );
    }

    public Set<Long> getAllTeamIdsOfUser(Long userId) {
        if (userId == null) return Collections.emptySet();
        return redisGuard.safeRead(
                () -> parseLongSet(stringRedisTemplate.opsForSet().members(RedisKey.USER_MBS.build(userId))),
                Collections.emptySet(),
                "getAllTeamIdsOfUser for User: " + userId
        );
    }

    public void removeUserFromTeamIndex(Long userId, Long teamId) {
        if (userId == null || teamId == null) return;
        redisGuard.safeInvalidate(
                () -> stringRedisTemplate.opsForSet().remove(RedisKey.MBS_IN_TEAMS.build(teamId), String.valueOf(userId)),
                "removeUserFromTeamIndex [User: " + userId + " from Team: " + teamId + "]"
        );
    }

    public void removeTeamFromUserIndex(Long teamId, Long userId) {
        if (teamId == null || userId == null) return;
        redisGuard.safeInvalidate(
                () -> stringRedisTemplate.opsForSet().remove(RedisKey.USER_MBS.build(userId), String.valueOf(teamId)),
                "removeTeamFromUserIndex [Team: " + teamId + " from User: " + userId + "]"
        );
    }

    public void removeTeamFromUsersBatch(Long teamId, List<Long> userIds) {
        if (teamId == null || userIds == null || userIds.isEmpty()) return;
        redisGuard.safeInvalidate(
                () -> {
                    List<String> keys = userIds.stream()
                            .filter(Objects::nonNull)
                            .map(RedisKey.USER_MBS::build)
                            .toList();
                    if (!keys.isEmpty()) {
                        redisBatch.multiSetRemove(stringRedisTemplate, keys, String.valueOf(teamId));
                    }
                },
                "removeTeamFromUsersBatch [Team: " + teamId + ", size: " + userIds.size() + "]"
        );
    }

    public void saveAllUserIdsToTeam(List<Long> userIds, Long teamId) {
        if (teamId == null || userIds == null || userIds.isEmpty()) return;
        redisGuard.safeWrite(
                () -> replaceSetAtomically(RedisKey.MBS_IN_TEAMS.build(teamId), userIds, RedisKey.MBS_IN_TEAMS.getTtl()),
                "saveAllUserIdsToTeam for Team: " + teamId + " (" + userIds.size() + " IDs)"
        );
    }

    public void saveAllTeamIdsToUser(List<Long> teamIds, Long userId) {
        if (userId == null || teamIds == null || teamIds.isEmpty()) return;
        redisGuard.safeWrite(
                () -> replaceSetAtomically(RedisKey.USER_MBS.build(userId), teamIds, RedisKey.USER_MBS.getTtl()),
                "saveAllTeamIdsToUser for User: " + userId + " (" + teamIds.size() + " IDs)"
        );
    }

    public void deleteMembershipIndexTeamKey(Long teamId) {
        if (teamId == null) return;
        redisGuard.safeInvalidate(
                () -> stringRedisTemplate.delete(RedisKey.MBS_IN_TEAMS.build(teamId)),
                "deleteMembershipIndexTeamKey for Team: " + teamId
        );
    }
}