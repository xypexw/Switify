package com.github.peacockxt.service.user;

import com.github.peacockxt.dto.response.UserResponse;
import com.github.peacockxt.infrastructure.cache.UserSessionRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheUser;
import com.github.peacockxt.models.User;
import com.github.peacockxt.models.customexception.BusinessLogicException;
import com.github.peacockxt.repository.implementation.UserRepository;
import com.github.peacockxt.service.provider.UserProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
@Slf4j
@RequiredArgsConstructor
public class ReadUserService {

    private static final int MAX_BULK_USERS = 100;
    private static final String DELETED_STATUS = "DELETED";

    private final UserRepository userRepository;
    private final UserSessionRedisDao userSessionRedisDao;
    private final UserProvider userProvider;

    public UserResponse getUserById(Long requesterId, Long targetUserId) {
        validateRequester(requesterId);
        if (targetUserId == null) {
            throw new BusinessLogicException("Target userId is required");
        }

        List<UserResponse> users = loadAndMapUsers(requesterId, Collections.singletonList(targetUserId));
        if (users.isEmpty()) {
            throw new BusinessLogicException("User does not exist");
        }
        return users.get(0);
    }

    public List<UserResponse> getUsersByIds(Long requesterId, List<Long> userIds) {
        validateRequester(requesterId);
        if (userIds == null || userIds.isEmpty()) {
            return Collections.emptyList();
        }
        if (userIds.size() > MAX_BULK_USERS) {
            throw new BusinessLogicException("Maximum " + MAX_BULK_USERS + " userIds per request");
        }

        List<Long> uniqueIds = new ArrayList<>(userIds.size());
        for (Long id : new LinkedHashSet<>(userIds)) {
            if (id != null) {
                uniqueIds.add(id);
            }
        }
        if (uniqueIds.isEmpty()) {
            return Collections.emptyList();
        }

        return loadAndMapUsers(requesterId, uniqueIds);
    }

    private List<UserResponse> loadAndMapUsers(Long requesterId, List<Long> uniqueIds) {
        List<CacheUser> cachedUsers = userSessionRedisDao.getUserProfileBatch(uniqueIds);
        Map<Long, CacheUser> userMap = new HashMap<>(uniqueIds.size());
        if (cachedUsers != null) {
            for (CacheUser cached : cachedUsers) {
                if (cached != null && cached.getUserId() != null && !isDeleted(cached.getStatus())) {
                    userMap.put(cached.getUserId(), cached);
                }
            }
        }

        List<Long> missingIds = new ArrayList<>();
        for (Long id : uniqueIds) {
            if (!userMap.containsKey(id)) {
                missingIds.add(id);
            }
        }

        if (!missingIds.isEmpty()) {
            List<User> dbUsers = userRepository.findByUserIdIn(missingIds);
            List<CacheUser> toCache = new ArrayList<>(dbUsers.size());
            for (User entity : dbUsers) {
                if (entity == null || isDeleted(entity.getStatus())) {
                    continue;
                }
                CacheUser cacheUser = UserProvider.toCacheUser(entity);
                userMap.put(cacheUser.getUserId(), cacheUser);
                toCache.add(cacheUser);
            }
            if (!toCache.isEmpty()) {
                userSessionRedisDao.saveUserProfileBatch(toCache);
            }
        }

        List<Long> activeIds = new ArrayList<>(userMap.size());
        for (Long id : uniqueIds) {
            if (userMap.containsKey(id)) {
                activeIds.add(id);
            }
        }
        if (activeIds.isEmpty()) {
            return Collections.emptyList();
        }

        Set<Long> onlineUserIds = userSessionRedisDao.getOnlineUserIdsBatch(activeIds);
        List<UserResponse> responses = new ArrayList<>(activeIds.size());
        for (Long id : activeIds) {
            CacheUser user = userMap.get(id);
            responses.add(toResponse(user, requesterId, onlineUserIds.contains(id)));
        }
        return responses;
    }

    private void validateRequester(Long requesterId) {
        if (requesterId == null) {
            throw new BusinessLogicException("User authentication is required");
        }
        CacheUser requester = userProvider.getUser(requesterId);
        if (requester == null || isDeleted(requester.getStatus())) {
            throw new BusinessLogicException("User authentication is required");
        }
    }

    private UserResponse toResponse(CacheUser user, Long requesterId, boolean online) {
        boolean isSelf = requesterId.equals(user.getUserId());
        return UserResponse.builder()
                .userId(user.getUserId())
                .userName(user.getUserName())
                .firstName(user.getFirstName())
                .lastName(user.getLastName())
                .fullName(buildFullName(user.getFirstName(), user.getLastName()))
                .email(isSelf ? user.getEmail() : null)
                .status(user.getStatus())
                .avatarUrl(user.getAvatarUrl())
                .bio(user.getBio())
                .createAt(user.getCreateAt())
                .online(online)
                .build();
    }

    private String buildFullName(String firstName, String lastName) {
        String first = firstName == null ? "" : firstName.trim();
        String last = lastName == null ? "" : lastName.trim();
        if (first.isEmpty() && last.isEmpty()) {
            return null;
        }
        if (first.isEmpty()) {
            return last;
        }
        if (last.isEmpty()) {
            return first;
        }
        return first + " " + last;
    }

    private boolean isDeleted(String status) {
        return status != null && DELETED_STATUS.equalsIgnoreCase(status.trim());
    }
}
