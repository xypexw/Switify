package com.github.peacockxt.service.provider;

import com.github.peacockxt.infrastructure.cache.UserSessionRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheUser;
import com.github.peacockxt.models.User;
import com.github.peacockxt.repository.implementation.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Optional;

@Service
@RequiredArgsConstructor
public class UserProvider {

    private final UserRepository userRepository;
    private final UserSessionRedisDao userSessionRedisDao;

    public Optional<CacheUser> findById(Long userId) {
        if (userId == null) {
            return Optional.empty();
        }
        CacheUser cached = userSessionRedisDao.getUserProfile(userId);
        if (cached != null) {
            return Optional.of(cached);
        }

        User user = userRepository.getUserByUserId(userId);
        if (user == null) {
            return Optional.empty();
        }

        CacheUser cacheUser = toCacheUser(user);
        userSessionRedisDao.saveUserProfile(user.getUserId(), cacheUser);
        return Optional.of(cacheUser);
    }

    /**
     * Converts a JPA {@link User} entity into a flat {@link CacheUser} model for Redis storage
     * (never persists password hashes into Redis).
     */
    public static CacheUser toCacheUser(User user) {
        if (user == null) {
            return null;
        }
        return CacheUser.builder()
                .userId(user.getUserId())
                .userName(user.getUserName())
                .firstName(user.getFirstName())
                .lastName(user.getLastName())
                .email(user.getEmail())
                .systemRole(user.getSystemRole())
                .config(user.getConfig())
                .status(user.getStatus())
                .updateAt(user.getUpdateAt())
                .createAt(user.getCreateAt())
                .createBy(user.getCreateBy())
                .updateBy(user.getUpdateBy())
                .avatarUrl(user.getAvatarUrl())
                .bio(user.getBio())
                .build();
    }
}
