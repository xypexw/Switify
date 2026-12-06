package com.github.peacockxt;

/**
 * Exact seed entity identifiers and metadata loaded from
 * {@code C:\Users\vanlo\IdeaProjects\Sparkle\deployment\seeds\mysql\Database.sql}
 * (copied into classpath {@code seed/Database.sql} for Testcontainers MySQL initialization).
 */
public final class SeedData {

    private SeedData() {
    }

    // =========================================================================
    // USERS (30 ACTIVE users in `user` table)
    // =========================================================================
    /** System ADMIN; ADMIN member of Teams 1..6. */
    public static final long USER_MARCUS_ADMIN = 7650000000001L;
    public static final String USERNAME_MARCUS = "marcus.chen";

    /** System MEMBER; LEADER in Team 1, MEMBER in Team 6 (NOT in Team 2 or 3). */
    public static final long USER_SARAH_LEADER_T1 = 7650000000002L;
    public static final String USERNAME_SARAH = "sarah.johnson";

    /** System MEMBER; MEMBER in Team 1, Team 4, Team 5 (NOT in Team 2 or 3). */
    public static final long USER_JAMES_MEMBER_T1 = 7650000000003L;
    public static final String USERNAME_JAMES = "james.wilson";

    /** System MEMBER; MEMBER in Team 1, Team 5. */
    public static final long USER_EMILY_MEMBER_T1 = 7650000000004L;

    /** System LEADER; LEADER in Team 2, MEMBER in Team 6 (NOT in Team 1). */
    public static final long USER_MICHAEL_LEADER_T2 = 7650000000007L;

    /** System LEADER; LEADER in Team 3, MEMBER in Team 6 (NOT in Team 1 or 2). */
    public static final long USER_ALEX_LEADER_T3 = 7650000000011L;

    /** System MEMBER; READER role in Teams 1, 2, 4, 5, 6 (NOT in Team 3). */
    public static final long USER_MAYA_READER = 7650000000030L;
    public static final String USERNAME_MAYA = "maya.lin";

    public static final long NON_EXISTENT_USER_ID = 999999999999999L;

    // =========================================================================
    // TEAMS (6 ACTIVE teams + 4 DELETED teams in `team` table)
    // =========================================================================
    /** ACTIVE team: "Phoenix Dev" (20 members, 45 channels, 48 posts, 27 events, 10 emojis). */
    public static final long TEAM_PHOENIX_DEV = 7650000000001L;
    /** ACTIVE team: "Phoenix Sales" (10 members, 10 channels, 6 posts, 4 events, 8 emojis). */
    public static final long TEAM_PHOENIX_SALES = 7650000000002L;
    /** ACTIVE team: "Phoenix Design" (8 members, 9 channels, 5 posts, 4 events, 7 emojis). */
    public static final long TEAM_PHOENIX_DESIGN = 7650000000003L;
    /** Soft-DELETED team: "Phoenix Master" (status = 'DELETED'). */
    public static final long TEAM_DELETED_MASTER = 358999327437344768L;
    public static final long NON_EXISTENT_TEAM_ID = 999999999999998L;

    // =========================================================================
    // MEMBERSHIPS (`membership` table)
    // =========================================================================
    /** Marcus (7650000000001) -> Team 1 (ADMIN). */
    public static final long MBS_MARCUS_TEAM1_ADMIN = 7650001000001L;
    /** Marcus (7650000000001) -> Team 2 (ADMIN). */
    public static final long MBS_MARCUS_TEAM2_ADMIN = 7650001000002L;
    /** Sarah (7650000000002) -> Team 1 (LEADER). */
    public static final long MBS_SARAH_TEAM1_LEADER = 7650001000004L;
    /** James (7650000000003) -> Team 1 (MEMBER). */
    public static final long MBS_JAMES_TEAM1_MEMBER = 7650001000005L;
    /** Michael (7650000000007) -> Team 2 (LEADER). */
    public static final long MBS_MICHAEL_TEAM2_LEADER = 7650001000009L;
    /** Alex (7650000000011) -> Team 3 (LEADER). */
    public static final long MBS_ALEX_TEAM3_LEADER = 7650001000013L;
    /** Maya (7650000000030) -> Team 1 (READER). */
    public static final long MBS_MAYA_TEAM1_READER = 7650001000030L;
    /** Maya (7650000000030) -> Team 2 (READER). */
    public static final long MBS_MAYA_TEAM2_READER = 7650001000035L;
    public static final long NON_EXISTENT_MEMBERSHIP_ID = 999999999999997L;

    // =========================================================================
    // CHANNELS (`channel` table: 79 rows; 45 in Team 1)
    // =========================================================================
    /** Team 1 channel "general" (createBy = Sarah, status = DEFAULT, 80 messages). */
    public static final long CHANNEL_T1_GENERAL = 7650002000001L;
    /** Team 1 channel "backend" (createBy = James, status = DEFAULT, 61 messages). */
    public static final long CHANNEL_T1_BACKEND = 7650002000003L;
    /** Team 1 soft-DELETED channel "eng-legacy-cleanup" (status = DELETED). */
    public static final long CHANNEL_T1_DELETED = 7650002000056L;
    /** Team 2 channel "sales-floor" (status = DEFAULT). */
    public static final long CHANNEL_T2_SALES_FLOOR = 7650002000008L;
    /** Team 2 soft-DELETED channel (status = DELETED). */
    public static final long CHANNEL_T2_DELETED = 359257365121454080L;
    public static final long NON_EXISTENT_CHANNEL_ID = 999999999999996L;

    // =========================================================================
    // MESSAGES (`message` table: 277 rows; 80 in channel 7650002000001)
    // =========================================================================
    /** Channel 7650002000001 message by Sarah (7650000000002), status = DEFAULT. */
    public static final long MSG_CH1_BY_SARAH = 7650003000001L;
    /** Channel 7650002000001 DELETED message by Lisa (7650000000006). */
    public static final long MSG_CH1_DELETED = 7650003000085L;
    /** Channel 7650002000003 message by James/other (status = DEFAULT) for cross-channel tests. */
    public static final long MSG_CH3_ACTIVE = 7650003000134L;
    public static final long NON_EXISTENT_MESSAGE_ID = 999999999999995L;

    // =========================================================================
    // POSTS (`post` table: 71 rows; 48 in Team 1)
    // =========================================================================
    /** Team 1 post created by Sarah (7650000000002), status = UPDATED/DEFAULT, 67 comments. */
    public static final long POST_T1_MAIN = 7650004000001L;
    /** Team 1 post created by James (7650000000003), status = DEFAULT. */
    public static final long POST_T1_BY_JAMES = 7650004000002L;
    /** Team 1 soft-DELETED post ("Legacy API Deprecation Notice", status = DELETED). */
    public static final long POST_T1_DELETED = 7650004000056L;
    /** Team 2 post ("Q1 2025 Sales Playbook", status = DEFAULT). */
    public static final long POST_T2_SALES = 7650004000006L;
    public static final long NON_EXISTENT_POST_ID = 999999999999994L;

    // =========================================================================
    // COMMENTS (`comment` table: 137 rows; 67 on post 7650004000001)
    // =========================================================================
    /** Comment on POST_T1_MAIN created by James (7650000000003), status = DEFAULT. */
    public static final long COMMENT_P1_BY_JAMES = 7650005000001L;
    /** Comment on POST_T1_MAIN created by Emily (7650000000004), status = DEFAULT. */
    public static final long COMMENT_P1_BY_EMILY = 7650005000002L;
    /** Comment on POST_T1_MAIN replying to COMMENT_P1_BY_JAMES (created by David). */
    public static final long COMMENT_P1_REPLY = 7650005000003L;
    /** Soft-DELETED comment on POST_T1_MAIN (status = DELETED). */
    public static final long COMMENT_P1_DELETED = 7650005000036L;
    /** Comment on POST_T1_BY_JAMES (7650004000002) created by Sarah (7650000000002). */
    public static final long COMMENT_P2_BY_SARAH = 7650005000004L;
    public static final long NON_EXISTENT_COMMENT_ID = 999999999999993L;

    // =========================================================================
    // EVENTS (`event` table: 47 rows; 27 in Team 1)
    // =========================================================================
    /** Team 1 active event ("Sprint 47 Planning", createBy = Sarah, status = DEFAULT). */
    public static final long EVENT_T1_ACTIVE = 7650006000001L;
    /** Team 1 soft-DELETED event (status = DELETED). */
    public static final long EVENT_T1_DELETED = 358883241635205120L;
    /** Team 2 active event ("Weekly Sales Kickoff", createBy = Michael, status = DEFAULT). */
    public static final long EVENT_T2_ACTIVE = 7650006000005L;
    public static final long NON_EXISTENT_EVENT_ID = 999999999999992L;

    // =========================================================================
    // PRIVATE SESSIONS & DIRECT MESSAGES (`private_session` & `direct_message`)
    // =========================================================================
    /** Session between Marcus (1) and Sarah (2), 68 DMs. */
    public static final long SESSION_MARCUS_SARAH = 7650008000001L;
    /** Session between Marcus (1) and Michael (7), 3 DMs. */
    public static final long SESSION_MARCUS_MICHAEL = 7650008000002L;
    /** Session between Sarah (2) and James (3), 3 DMs. */
    public static final long SESSION_SARAH_JAMES = 7650008000004L;
    public static final long NON_EXISTENT_SESSION_ID = 999999999999991L;

    /** DM in SESSION_MARCUS_SARAH sent by Marcus (1), status = DEFAULT. */
    public static final long DM_S1_BY_MARCUS = 7650009000001L;
    /** DM in SESSION_MARCUS_SARAH sent by Sarah (2), status = DEFAULT. */
    public static final long DM_S1_BY_SARAH = 7650009000002L;
    /** DELETED DM in SESSION_MARCUS_SARAH sent by Marcus (1), status = DELETED. */
    public static final long DM_S1_DELETED = 7650009000079L;
    /** DM in SESSION_MARCUS_MICHAEL sent by Marcus (1), status = DEFAULT. */
    public static final long DM_S2_BY_MARCUS = 7650009000004L;
    public static final long NON_EXISTENT_DM_ID = 999999999999990L;

    // =========================================================================
    // CUSTOM EMOJIS (`custom_emoji` table: 40 rows; 10 in Team 1, 8 in Team 2)
    // =========================================================================
    /** Team 1 emoji "deploy_rocket" (imageUrl = "deploy_rocket", status = DEFAULT). */
    public static final String EMOJI_T1_DEPLOY_ROCKET = "deploy_rocket";
    /** Team 1 emoji "green_check" (imageUrl = "green_check", status = DEFAULT). */
    public static final String EMOJI_T1_GREEN_CHECK = "green_check";
    /** Team 2 emoji "money_bag" (imageUrl = "money_bag", status = DEFAULT). */
    public static final String EMOJI_T2_MONEY_BAG = "money_bag";
}
