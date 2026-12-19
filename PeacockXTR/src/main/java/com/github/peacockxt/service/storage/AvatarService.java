package com.github.peacockxt.service.storage;

import com.github.peacockxt.infrastructure.cache.UserSessionRedisDao;
import com.github.peacockxt.infrastructure.storage.PublicStorageUploader;
import com.github.peacockxt.models.User;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.repository.implementation.UserRepository;
import com.github.peacockxt.service.RedisRetryManager;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
@AllArgsConstructor
@Slf4j
public class AvatarService {

    private static final String AVATAR_KEY_PREFIX = "avatars/";

    private final UserRepository userRepository;
    private final UserSessionRedisDao userSessionRedisDao;
    private final RedisRetryManager redisRetryManager;
    private final PublicStorageUploader publicStorageUploader;

    @Transactional
    public void updateAvatarLink(String objectName, Long userId) {
        User user = userRepository.getUserByUserId(userId);
        if (user == null) {
            throw AppException.notFound("User does not exist");
        }
        String oldAvatarUrl = user.getAvatarUrl();
        user.setAvatarUrl(objectName);
        userRepository.save(user);

        executeAfterCommit(() -> {
            userSessionRedisDao.deleteUserProfile(userId);
            deleteOldAvatarObject(oldAvatarUrl, objectName);
        });
    }

    @Transactional
    public void deleteAvatarLink(Long userId) {
        User user = userRepository.getUserByUserId(userId);
        if (user == null) {
            throw AppException.notFound("User does not exist");
        }
        String oldAvatarUrl = user.getAvatarUrl();
        user.setAvatarUrl("");
        userRepository.save(user);

        executeAfterCommit(() -> {
            userSessionRedisDao.deleteUserProfile(userId);
            deleteOldAvatarObject(oldAvatarUrl, null);
        });
    }

    private void deleteOldAvatarObject(String oldAvatarUrl, String newAvatarUrl) {
        if (oldAvatarUrl != null
                && !oldAvatarUrl.isBlank()
                && !oldAvatarUrl.equals(newAvatarUrl)
                && oldAvatarUrl.startsWith(AVATAR_KEY_PREFIX)) {
            publicStorageUploader.deleteObject(oldAvatarUrl);
        }
    }

    private void executeAfterCommit(Runnable task) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        task.run();
                    } catch (Exception e) {
                        log.error("Failed to execute task after transaction commit: {}", e.getMessage(), e);
                        redisRetryManager.execute(task);
                    }
                }
            });
        } else {
            redisRetryManager.execute(task);
        }
    }
}
