# ADR-004: Cold-Cache Poisoning Protection & Tombstone vs. Soft-Delete Semantics

- **Status:** Accepted
- **Date:** 2026-11-28
- **Components:** `infrastructure/cache/*RedisDao.java`, `service/*/Delete*Service.java`, `service/*/Read*Service.java`, `repository/implementation/*Repository.java`

---

## Context

1. **Cold-Cache Poisoning:** Because Read Services treat any non-empty Redis index (`!ids.isEmpty()`) as a cache hit and skip MySQL, blindly executing `ZADD` on a write when an index key is cold (expired, evicted, or never read) creates a 1-element ZSET containing only the newest ID. Subsequent page-1 reads then return only that 1 item, hiding all historical records stored in MySQL.
2. **Bounded Index Memory:** Unbounded ZSETs grow forever in Redis memory.
3. **Deletion Semantics:** Chat timelines require visible deletion placeholders ("Message has been deleted") so conversation flow and reply threads remain intact, whereas structural/catalog entities (channels, posts, comments, events, emojis, teams) should disappear from listings once deleted.

## Decision

### 1. Atomic Cold-Cache Guard (`ADD_IF_EXISTS_SCRIPT`)
All 7 ZSET DAOs (`MessageRedisDao`, `DirectMessageRedisDao`, `CommentRedisDao`, `PostRedisDao`, `EventRedisDao`, `TeamChannelRedisDao`, `PrivateSessionRedisDao`) execute an atomic Lua script on single-item writes:

```lua
if redis.call('EXISTS', KEYS[1]) == 1 then
  redis.call('ZADD', KEYS[1], 0, ARGV[1]);
  redis.call('ZREMRANGEBYRANK', KEYS[1], 0, tonumber(ARGV[2]));
  redis.call('EXPIRE', KEYS[1], tonumber(ARGV[3]));
  return 1;
end;
return 0;
```

- **When ZSET is Warm (`EXISTS == 1`):** Atomically inserts the 19-digit zero-padded Snowflake ID with score `0`, trims oldest entries beyond `MAX_INDEX_SIZE` (`ZREMRANGEBYRANK 0 -(MAX_INDEX_SIZE + 1)`), and refreshes TTL with jitter.
- **When ZSET is Cold (`EXISTS == 0`):** Does **not** create a partial index. The item's detail key (`*_DATA`) is still written; the next `cursorId == null` read misses the ZSET, fetches the full top 300/500 IDs from MySQL (including the newly committed ID), and warms the ZSET atomically in one batch (`save*IndexesBatch`).
- **ZSET `MAX_INDEX_SIZE` Caps:** `300` (`MessageRedisDao`, `DirectMessageRedisDao`), `500` (`CommentRedisDao`, `PostRedisDao`, `EventRedisDao`, `TeamChannelRedisDao`), `1000` (`PrivateSessionRedisDao`).

### 2. Two Distinct Deletion Models

| Domain Group | Model | MySQL Mutation | Redis Index Mutation | Redis Detail Mutation | Read Behavior |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **`Message`, `DirectMessage`** | **Visible Tombstone** | `status = "DELETED"`, `content = "Message has been deleted"` (or `"Message have been deleted"` for DM) | **Keep ID in ZSET** (no `ZREM`) | `DEL` detail key (`deleteMessageData`) | Repository does **not** filter `DELETED`; Read Service hydrates tombstone row from MySQL, caches it, and returns it to preserve timeline & reply references. |
| **`Channel`, `Post`, `Comment`, `Event`** | **Hidden Soft-Delete** | `status = "DELETED"` (Comment also sets `content = "COMMENT HAS BEEN DELETED"`) | **`ZREM` ID from ZSET** (and cascade-delete child index when deleting Channel/Post/Team) | `DEL` detail key | Repository index queries include `AND status != 'DELETED'`; Read Services also defensively skip `DELETED` rows (`continue`) in response builders. |
| **`CustomEmoji`** | **Hidden Soft-Delete (Name-Reusable)** | `status = "DELETED"` (on re-create with same `(teamId, emojiName)`, purges & flushes prior `DELETED` row via `findDeletedEmoji` before insert) | `HDEL` field from `TEAM_EMOJIS` hash | Same hash field | `getCustomEmojisByTeamId(teamId, "DEFAULT")` + `getCustomEmojiByTeamIdAndEmojiName` filters `status != 'DELETED'` + builder skips `DELETED`. |
| **`Team`** | **Hidden Soft-Delete + Cascade** | `status = "DELETED"` + bulk soft-delete memberships (`status = "DELETED"`) | `DEL` team info, channel index, post index, event index, emoji hash, `MBS_INFO`, `USER_TEAM_MBS`, `MBS_IN_TEAMS`, and per-user `USER_MBS` entries | `DEL` team info | `ReadTeamService` skips `DELETED` teams (and filters out `PENDING` memberships on bulk read) and never writes `DELETED` rows back into Redis (prevents cache pollution). |
| **`Membership`** | **Hidden Soft-Delete + Reactivation** | `status = "DELETED"` (`updated_at = now`); re-joining or admin re-add reuses the existing row under `UNIQUE(user_id, team_id)` (`DELETED -> ACTIVE` or `PENDING`) | `SREM` from active sets `MBS_IN_TEAMS` and `USER_MBS` | `DEL` `MBS_INFO` & `USER_TEAM_MBS` | Repository active-list queries filter `status = 'ACTIVE'`; `AccessGuard` strictly rejects `PENDING` and `DELETED` memberships with `403 Forbidden`. |

## Known Caveats (Documented Current Behavior)

- `MembershipRedisDao` (`addMembershipToTeam` / `addMembershipToUser`) relies on callers (`CreateMembershipService`, `UpdateMembershipService.approveMembership`) checking `hasMembershipIndex*Key` beforehand rather than an atomic Lua script inside the DAO.
- `EmojiRedisDao.saveEmoji` uses separate `hasKey` + `opsForHash().put` commands instead of Lua.
- In `ReadCommentService`, reply-target hydration (`getCommentByCommentIdIn`) intentionally does **not** filter `DELETED`, so replies pointing to a deleted parent comment can still display `"COMMENT HAS BEEN DELETED"`.
- **Tombstone-Resurrection & Duplicate-Delete Protection:** All mutation paths reject updating or re-deleting already-`DELETED` records (`EditMessageService`, `DeleteMessageService`, `UpdateDirectMessageService`, `DeleteDirectMessageService`, `UpdateChannelService`, `DeleteChannelService`, `UpdatePostService`, `DeletePostService`, `UpdateCommentService`, `DeleteCommentService`, `DeleteEventService`, `UpdateTeamService`, `DeleteTeamService`, `UpdateMembershipService`, `DeleteMembershipService`) with `409 Conflict` (or `404 Not Found` on deleted parents), preventing soft-deleted entities from being resurrected or emitting duplicate `DELETE_*` events.
- Tombstone `content` written by `DeleteMessageService` / `DeleteDirectMessageService` is currently a plain string rather than JSON; clients must check `status === "DELETED"` before parsing JSON message payloads.
