package com.github.peacockxt.security.guard;

import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.models.CacheChannel;
import com.github.peacockxt.infrastructure.cache.models.CacheMembership;
import com.github.peacockxt.infrastructure.cache.models.CachePost;
import com.github.peacockxt.infrastructure.cache.models.CachePrivateSession;
import com.github.peacockxt.infrastructure.cache.models.CacheTeam;
import com.github.peacockxt.infrastructure.cache.models.CacheUser;
import com.github.peacockxt.models.constant.EntityStatus;
import com.github.peacockxt.models.constant.MembershipStatus;
import com.github.peacockxt.models.constant.TeamRole;
import com.github.peacockxt.models.constant.UserStatus;
import com.github.peacockxt.service.provider.ChannelProvider;
import com.github.peacockxt.service.provider.MembershipProvider;
import com.github.peacockxt.service.provider.PostProvider;
import com.github.peacockxt.service.provider.PrivateSessionProvider;
import com.github.peacockxt.service.provider.TeamProvider;
import com.github.peacockxt.service.provider.UserProvider;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Chốt kiểm soát quyền truy cập và trạng thái vòng đời dữ liệu tập trung duy nhất
 * cho toàn bộ hệ thống (REST service, Storage controller và WebSocket handshake).
 *
 * <p>Áp dụng mẫu thiết kế <b>Guard-that-Returns</b>: vừa kiểm tra điều kiện hợp lệ
 * (tồn tại, chưa bị xóa mềm, còn tư cách thành viên, đúng vai trò RBAC), vừa trả về
 * dữ liệu cache đã xác thực để các tầng gọi phía sau dùng lại mà không phải query trùng lặp.</p>
 */
@Component
@RequiredArgsConstructor
public class AccessGuard {

    private final UserProvider userProvider;
    private final TeamProvider teamProvider;
    private final MembershipProvider membershipProvider;
    private final ChannelProvider channelProvider;
    private final PostProvider postProvider;
    private final PrivateSessionProvider privateSessionProvider;

    /**
     * Kết quả xác thực quyền truy cập vào Team, kèm thông tin team và tư cách thành viên hiện tại.
     *
     * @param team       Thông tin team đang hoạt động (chưa bị {@code DELETED})
     * @param membership Tư cách thành viên ở trạng thái {@code ACTIVE} của người gọi trong team
     */
    public record TeamAccess(CacheTeam team, CacheMembership membership) {}

    /**
     * Kết quả xác thực quyền truy cập vào Channel, kèm thông tin channel và membership của team chủ quản.
     *
     * @param channel    Thông tin channel đang hoạt động (chưa bị {@code DELETED})
     * @param membership Tư cách thành viên {@code ACTIVE} của người gọi trong team chứa channel đó
     */
    public record ChannelAccess(CacheChannel channel, CacheMembership membership) {}

    /**
     * Kết quả xác thực quyền truy cập vào Post, kèm thông tin bài viết và membership của team chủ quản.
     *
     * @param post       Thông tin bài viết đang hoạt động (chưa bị {@code DELETED})
     * @param membership Tư cách thành viên {@code ACTIVE} của người gọi trong team chứa bài viết đó
     */
    public record PostAccess(CachePost post, CacheMembership membership) {}

    /**
     * Kiểm tra định danh người dùng đã được cổng API/BFF xác thực hay chưa.
     *
     * <p><b>Nghiệp vụ:</b> Chỉ xác nhận có {@code userId} hợp lệ ({@code > 0}); chưa tra DB/Cache
     * để kiểm tra tài khoản có tồn tại hay bị khóa hay không.</p>
     *
     * @param userId ID của người gọi lấy từ header {@code X-User-Id}
     * @throws AppException {@code 401 UNAUTHORIZED} nếu {@code userId} null hoặc {@code <= 0}
     */
    public void requireAuthenticatedUserId(Long userId) {
        if (userId == null || userId <= 0) {
            throw AppException.unauthorized("User authentication is required");
        }
    }

    /**
     * Xác thực người gọi (caller) thực sự tồn tại trong hệ thống và tài khoản đang hoạt động bình thường.
     *
     * <p><b>Nghiệp vụ:</b> Dùng cho các endpoint không gắn với một team cụ thể như đọc hồ sơ cá nhân,
     * tạo team mới, đổi avatar, tạo phiên chat riêng 1-1, hoặc xin ticket kết nối WebSocket.
     * Tài khoản ở trạng thái bị khóa/ngừng hoạt động ({@code BANNED}, {@code DELETED}, {@code SUSPENDED},
     * {@code INACTIVE}) sẽ bị từ chối.</p>
     *
     * @param userId ID người dùng đang thực hiện request
     * @return Dữ liệu cache của người dùng hợp lệ
     * @throws AppException {@code 401 UNAUTHORIZED} nếu thiếu {@code userId} hoặc user không tồn tại;
     *                      {@code 403 FORBIDDEN} nếu tài khoản bị khóa hoặc đã xóa
     */
    public CacheUser requireActiveCaller(Long userId) {
        requireAuthenticatedUserId(userId);
        CacheUser user = userProvider.findById(userId)
                .orElseThrow(() -> AppException.unauthorized("User does not exist"));
        if (UserStatus.isBlocked(user.getStatus())) {
            throw AppException.forbidden("User account is blocked or deleted");
        }
        return user;
    }

    /**
     * Xác thực một người dùng đích (target user) tồn tại và vẫn đang hoạt động.
     *
     * <p><b>Nghiệp vụ:</b> Dùng khi cần tương tác tới người khác — ví dụ mời người khác vào team
     * hoặc mở phiên chat riêng 1-1 (DM) với đối phương. Không cho phép mời hay nhắn tin tới tài khoản
     * không tồn tại hoặc đang bị khóa/xóa.</p>
     *
     * @param targetUserId ID của người dùng đích
     * @return Dữ liệu cache của người dùng đích hợp lệ
     * @throws AppException {@code 400 VALIDATION_ERROR} nếu {@code targetUserId} null hoặc {@code <= 0};
     *                      {@code 404 NOT_FOUND} nếu không tìm thấy user;
     *                      {@code 403 FORBIDDEN} nếu tài khoản đích bị khóa hoặc đã xóa
     */
    public CacheUser requireActiveTargetUser(Long targetUserId) {
        if (targetUserId == null || targetUserId <= 0) {
            throw AppException.badRequest("Valid target user ID is required");
        }
        CacheUser user = userProvider.findById(targetUserId)
                .orElseThrow(() -> AppException.notFound("Target user does not exist"));
        if (UserStatus.isBlocked(user.getStatus())) {
            throw AppException.forbidden("Target user account is blocked or deleted");
        }
        return user;
    }

    /**
     * Kiểm tra Team tồn tại và chưa bị xóa mềm.
     *
     * <p><b>Nghiệp vụ:</b> Mọi thao tác gắn với team (kể cả xin gia nhập team hoặc truy cập channel/post con)
     * đều yêu cầu team còn sống (status khác {@code DELETED}). Không kiểm tra user có phải thành viên hay không.</p>
     *
     * @param teamId ID của team cần kiểm tra
     * @return Dữ liệu cache của team đang hoạt động
     * @throws AppException {@code 400 VALIDATION_ERROR} nếu {@code teamId} null hoặc {@code <= 0};
     *                      {@code 404 NOT_FOUND} nếu team không tồn tại hoặc đã bị {@code DELETED}
     */
    public CacheTeam requireActiveTeam(Long teamId) {
        if (teamId == null || teamId <= 0) {
            throw AppException.badRequest("Valid team ID is required");
        }
        return teamProvider.findById(teamId)
                .filter(team -> !EntityStatus.DELETED.matches(team.getStatus()))
                .orElseThrow(() -> AppException.notFound("Team not found"));
    }

    /**
     * Chốt kiểm tra tư cách thành viên chính thức ({@code ACTIVE}) của một user trong Team.
     *
     * <p><b>Nghiệp vụ:</b>
     * <ul>
     *   <li>Team phải tồn tại và chưa bị {@code DELETED}.</li>
     *   <li>Tự tra cứu quan hệ {@code (userId, teamId)} từ nguồn tin cậy server (bỏ qua mọi header role/membership giả mạo).</li>
     *   <li>Chặn thẳng tay người ngoài team, người đang chờ duyệt ({@code PENDING}), hoặc đã rời/bị kick ({@code DELETED}).</li>
     * </ul>
     * </p>
     *
     * @param userId ID người dùng đang truy cập
     * @param teamId ID của team
     * @return Cặp {@link TeamAccess} gồm thông tin team và membership đang {@code ACTIVE}
     * @throws AppException {@code 401 UNAUTHORIZED} nếu thiếu {@code userId};
     *                      {@code 400 VALIDATION_ERROR} nếu {@code teamId} không hợp lệ;
     *                      {@code 404 NOT_FOUND} nếu team không tồn tại/đã xóa;
     *                      {@code 403 FORBIDDEN} nếu không phải thành viên hoặc đang {@code PENDING}/{@code DELETED}
     */
    public TeamAccess requireTeamAccess(Long userId, Long teamId) {
        requireAuthenticatedUserId(userId);
        CacheTeam team = requireActiveTeam(teamId);

        CacheMembership membership = membershipProvider.findByUserAndTeam(userId, team.getTeamId())
                .orElseThrow(() -> AppException.forbidden("You are not a member of this team"));

        if (MembershipStatus.isPending(membership.getStatus())) {
            throw AppException.forbidden("Your membership is pending approval");
        }
        if (!MembershipStatus.isActive(membership.getStatus())) {
            throw AppException.forbidden("You are not an active member of this team");
        }
        return new TeamAccess(team, membership);
    }

    /**
     * Yêu cầu người dùng phải là thành viên chính thức ({@code ACTIVE}) trong Team (mọi role đều được, kể cả {@code READER}).
     *
     * <p><b>Nghiệp vụ:</b> Dùng cho các hành động chỉ đọc (xem thông tin team, xem danh sách channel/post/event/emoji/member)
     * hoặc mở kết nối WebSocket theo dõi team.</p>
     *
     * @param userId ID người dùng
     * @param teamId ID của team
     * @return Thông tin {@link CacheMembership} đang {@code ACTIVE}
     * @throws AppException theo các điều kiện của {@link #requireTeamAccess(Long, Long)}
     */
    public CacheMembership requireTeamMember(Long userId, Long teamId) {
        return requireTeamAccess(userId, teamId).membership();
    }

    /**
     * Yêu cầu người dùng là thành viên {@code ACTIVE} và có quyền ghi trong Team.
     *
     * <p><b>Nghiệp vụ:</b> Chặn vai trò chỉ-đọc ({@code READER}) không được tạo/sửa/xóa nội dung
     * (channel, tin nhắn, bài viết, bình luận, sự kiện, custom emoji, tải file lên team).
     * Các vai trò còn lại ({@code MEMBER}, {@code LEADER}, {@code ADMIN}, {@code OWNER}) được phép.</p>
     *
     * @param userId ID người dùng
     * @param teamId ID của team
     * @return Thông tin {@link CacheMembership} có quyền ghi
     * @throws AppException {@code 403 FORBIDDEN} nếu người dùng mang vai trò {@code READER} hoặc không đủ quyền thành viên
     */
    public CacheMembership requireTeamWriter(Long userId, Long teamId) {
        CacheMembership membership = requireTeamMember(userId, teamId);
        if (TeamRole.READER.matches(membership.getRole())) {
            throw AppException.forbidden("Readers do not have write permission");
        }
        return membership;
    }

    /**
     * Yêu cầu người dùng là quản trị viên của Team ({@code OWNER} hoặc {@code ADMIN}).
     *
     * <p><b>Nghiệp vụ:</b> Bảo vệ các hành động quản trị nhạy cảm như sửa/xóa team, thêm/kick thành viên,
     * đổi role thành viên, xem danh sách chờ duyệt và duyệt yêu cầu gia nhập ({@code PENDING -> ACTIVE}).
     * Vai trò {@code LEADER}, {@code MEMBER}, {@code READER} đều bị từ chối.</p>
     *
     * @param userId ID người dùng
     * @param teamId ID của team
     * @return Thông tin {@link CacheMembership} có quyền {@code OWNER} hoặc {@code ADMIN}
     * @throws AppException {@code 403 FORBIDDEN} nếu không phải {@code OWNER}/{@code ADMIN} hoặc không phải thành viên {@code ACTIVE}
     */
    public CacheMembership requireTeamAdmin(Long userId, Long teamId) {
        CacheMembership membership = requireTeamMember(userId, teamId);
        if (!TeamRole.isTeamAdmin(membership.getRole())) {
            throw AppException.forbidden("Only team OWNER or ADMIN can perform this action");
        }
        return membership;
    }

    /**
     * Xác thực quyền truy cập vào một Channel theo đúng cây phân cấp {@code Channel -> Team -> Membership}.
     *
     * <p><b>Nghiệp vụ:</b>
     * <ol>
     *   <li>Channel phải tồn tại và chưa bị {@code DELETED}.</li>
     *   <li>Nếu endpoint có truyền kèm {@code expectedTeamId}, bắt buộc channel phải thuộc đúng team đó (chặn IDOR chéo team).</li>
     *   <li>Dựa vào {@code channel.getTeamId()} thật từ DB/Cache để kiểm tra team cha còn sống và user là thành viên {@code ACTIVE}
     *       (nếu {@code requireWrite = true} thì chặn thêm vai trò {@code READER}).</li>
     * </ol>
     * </p>
     *
     * @param userId         ID người dùng
     * @param channelId      ID của channel cần truy cập
     * @param expectedTeamId ID team kỳ vọng từ URL/header để đối chiếu chéo (truyền {@code null} nếu endpoint không có {@code teamId})
     * @param requireWrite   {@code true} nếu cần quyền ghi (gửi/sửa tin nhắn, upload file), {@code false} nếu chỉ cần quyền đọc
     * @return {@link ChannelAccess} gồm channel hợp lệ và membership của user trong team chủ quản
     * @throws AppException {@code 400 VALIDATION_ERROR} nếu {@code channelId} không hợp lệ;
     *                      {@code 404 NOT_FOUND} nếu channel/team cha không tồn tại, đã xóa, hoặc không thuộc {@code expectedTeamId};
     *                      {@code 403 FORBIDDEN} nếu không phải thành viên {@code ACTIVE} hoặc bị chặn bởi role {@code READER}
     */
    public ChannelAccess requireChannelAccess(Long userId, Long channelId, Long expectedTeamId, boolean requireWrite) {
        requireAuthenticatedUserId(userId);
        if (channelId == null || channelId <= 0) {
            throw AppException.badRequest("Valid channel ID is required");
        }
        CacheChannel channel = channelProvider.findById(channelId)
                .filter(c -> !EntityStatus.DELETED.matches(c.getStatus()))
                .orElseThrow(() -> AppException.notFound("Channel not found"));

        if (expectedTeamId != null && !Objects.equals(expectedTeamId, channel.getTeamId())) {
            throw AppException.notFound("Channel does not belong to this team");
        }

        CacheMembership membership = requireWrite
                ? requireTeamWriter(userId, channel.getTeamId())
                : requireTeamMember(userId, channel.getTeamId());
        return new ChannelAccess(channel, membership);
    }

    /**
     * Xác thực quyền truy cập vào một Bài viết (Post) theo đúng cây phân cấp {@code Post -> Team -> Membership}.
     *
     * <p><b>Nghiệp vụ:</b> Dùng khi xem chi tiết bài viết, đọc/viết/sửa/xóa bình luận trong bài viết,
     * upload/tải file đính kèm bài viết hoặc kết nối WebSocket theo dõi bài viết.
     * Đảm bảo bài viết và team cha chưa {@code DELETED}, khớp {@code expectedTeamId} (nếu có),
     * và user là thành viên {@code ACTIVE} (chặn {@code READER} nếu {@code requireWrite = true}).</p>
     *
     * @param userId         ID người dùng
     * @param postId         ID của bài viết
     * @param expectedTeamId ID team kỳ vọng để đối chiếu chéo (truyền {@code null} nếu không cần kiểm tra chéo)
     * @param requireWrite   {@code true} nếu cần quyền ghi (bình luận/đính kèm file), {@code false} nếu chỉ đọc
     * @return {@link PostAccess} gồm bài viết hợp lệ và membership của user trong team chủ quản
     * @throws AppException {@code 400 VALIDATION_ERROR} nếu {@code postId} không hợp lệ;
     *                      {@code 404 NOT_FOUND} nếu post/team cha không tồn tại, đã xóa, hoặc không thuộc {@code expectedTeamId};
     *                      {@code 403 FORBIDDEN} nếu không phải thành viên {@code ACTIVE} hoặc bị chặn bởi role {@code READER}
     */
    public PostAccess requirePostAccess(Long userId, Long postId, Long expectedTeamId, boolean requireWrite) {
        requireAuthenticatedUserId(userId);
        if (postId == null || postId <= 0) {
            throw AppException.badRequest("Valid post ID is required");
        }
        CachePost post = postProvider.findById(postId)
                .filter(p -> !EntityStatus.DELETED.matches(p.getStatus()))
                .orElseThrow(() -> AppException.notFound("Post not found"));

        if (expectedTeamId != null && !Objects.equals(expectedTeamId, post.getTeamId())) {
            throw AppException.notFound("Post does not belong to this team");
        }

        CacheMembership membership = requireWrite
                ? requireTeamWriter(userId, post.getTeamId())
                : requireTeamMember(userId, post.getTeamId());
        return new PostAccess(post, membership);
    }

    /**
     * Xác thực người dùng có phải một trong 2 người tham gia của phiên chat riêng 1-1 (Direct Message) hay không.
     *
     * <p><b>Nghiệp vụ:</b> Chat riêng 1-1 không thuộc team nào nên kiểm tra trực tiếp trên phiên chat:
     * phiên chat phải đang hoạt động (chưa bị {@code DELETED}) và {@code userId} bắt buộc phải là
     * người kết nối ({@code connectorId}) hoặc người nhận ({@code receiverId}). Áp dụng cho cả đọc/gửi/sửa/xóa DM,
     * upload/tải file DM và kết nối WebSocket phòng chat riêng.</p>
     *
     * @param userId    ID người dùng đang thao tác
     * @param sessionId ID của phiên chat riêng (PrivateSession)
     * @return Dữ liệu cache của phiên chat riêng hợp lệ
     * @throws AppException {@code 401 UNAUTHORIZED} nếu thiếu {@code userId};
     *                      {@code 400 VALIDATION_ERROR} nếu {@code sessionId} không hợp lệ;
     *                      {@code 404 NOT_FOUND} nếu phiên chat không tồn tại hoặc đã bị {@code DELETED};
     *                      {@code 403 FORBIDDEN} nếu người gọi không nằm trong cặp {@code (connectorId, receiverId)}
     */
    public CachePrivateSession requireSessionParticipant(Long userId, Long sessionId) {
        requireAuthenticatedUserId(userId);
        if (sessionId == null || sessionId <= 0) {
            throw AppException.badRequest("Valid private session ID is required");
        }
        CachePrivateSession session = privateSessionProvider.findById(sessionId)
                .filter(s -> !EntityStatus.DELETED.matches(s.getStatus()))
                .orElseThrow(() -> AppException.notFound("Private session not found"));

        boolean isParticipant = Objects.equals(userId, session.getConnectorId())
                || Objects.equals(userId, session.getReceiverId());
        if (!isParticipant) {
            throw AppException.forbidden("You are not a participant of this private session");
        }
        return session;
    }

    /**
     * Xác thực quyền đọc theo lô cho nhiều Channel, Post và PrivateSession trong một lượt batch
     * (tránh N+1 Redis/SQL khi cấp hàng loạt presigned download URL).
     *
     * <p>Mỗi nhóm tài nguyên được đọc bằng 1 lượt {@code multiGet} (tối đa 1 SQL {@code IN} khi miss),
     * và các {@code teamId} duy nhất gom từ Channel/Post chỉ được kiểm tra tư cách thành viên 1 lần.</p>
     */
    public void requireBatchResourceAccess(Long userId,
                                           Collection<Long> channelIds,
                                           Collection<Long> postIds,
                                           Collection<Long> sessionIds) {
        requireAuthenticatedUserId(userId);

        Set<Long> requiredTeamIds = new LinkedHashSet<>();

        if (channelIds != null && !channelIds.isEmpty()) {
            for (Long channelId : channelIds) {
                if (channelId == null || channelId <= 0) {
                    throw AppException.badRequest("Valid channel ID is required");
                }
            }
            Map<Long, CacheChannel> channels = channelProvider.findByIds(channelIds);
            for (Long channelId : channelIds) {
                CacheChannel channel = channels.get(channelId);
                if (channel == null || EntityStatus.DELETED.matches(channel.getStatus())) {
                    throw AppException.notFound("Channel not found");
                }
                requiredTeamIds.add(channel.getTeamId());
            }
        }

        if (postIds != null && !postIds.isEmpty()) {
            for (Long postId : postIds) {
                if (postId == null || postId <= 0) {
                    throw AppException.badRequest("Valid post ID is required");
                }
            }
            Map<Long, CachePost> posts = postProvider.findByIds(postIds);
            for (Long postId : postIds) {
                CachePost post = posts.get(postId);
                if (post == null || EntityStatus.DELETED.matches(post.getStatus())) {
                    throw AppException.notFound("Post not found");
                }
                requiredTeamIds.add(post.getTeamId());
            }
        }

        if (!requiredTeamIds.isEmpty()) {
            if (requiredTeamIds.size() == 1) {
                requireTeamMember(userId, requiredTeamIds.iterator().next());
            } else {
                for (Long teamId : requiredTeamIds) {
                    if (teamId == null || teamId <= 0) {
                        throw AppException.badRequest("Valid team ID is required");
                    }
                }
                Map<Long, CacheTeam> teams = teamProvider.findByIds(requiredTeamIds);
                for (Long teamId : requiredTeamIds) {
                    CacheTeam team = teams.get(teamId);
                    if (team == null || EntityStatus.DELETED.matches(team.getStatus())) {
                        throw AppException.notFound("Team not found");
                    }
                }
                Set<Long> activeTeamIds = membershipProvider.getActiveTeamIdsOfUser(userId);
                for (Long teamId : requiredTeamIds) {
                    if (!activeTeamIds.contains(teamId)) {
                        // Fallback kiểm tra chi tiết 1 team không khớp để trả đúng thông báo (PENDING / non-member)
                        requireTeamMember(userId, teamId);
                    }
                }
            }
        }

        if (sessionIds != null && !sessionIds.isEmpty()) {
            for (Long sessionId : sessionIds) {
                if (sessionId == null || sessionId <= 0) {
                    throw AppException.badRequest("Valid private session ID is required");
                }
            }
            Map<Long, CachePrivateSession> sessions = privateSessionProvider.findByIds(sessionIds);
            for (Long sessionId : sessionIds) {
                CachePrivateSession session = sessions.get(sessionId);
                if (session == null || EntityStatus.DELETED.matches(session.getStatus())) {
                    throw AppException.notFound("Private session not found");
                }
                boolean isParticipant = Objects.equals(userId, session.getConnectorId())
                        || Objects.equals(userId, session.getReceiverId());
                if (!isParticipant) {
                    throw AppException.forbidden("You are not a participant of this private session");
                }
            }
        }
    }
}
