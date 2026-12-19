package com.github.peacockxt.service.privatesession;

import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.PrivateSessionRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CachePrivateSession;
import com.github.peacockxt.models.PrivateSession;
import com.github.peacockxt.models.constant.EntityStatus;
import com.github.peacockxt.repository.implementation.PrivateSessionRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import com.github.peacockxt.service.SnowflakeIdGenerator;
import com.github.peacockxt.service.provider.PrivateSessionProvider;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;

@Service
@RequiredArgsConstructor
public class CreatePrivateSession {

    private final PrivateSessionRepository privateSessionRepository;
    private final PrivateSessionRedisDao privateSessionRedisDao;
    private final SnowflakeIdGenerator snowflakeIdGenerator;
    private final AccessGuard accessGuard;

    @Transactional
    public void createPrivateSession(Long receiverId, Long connectorId) {
        accessGuard.requireActiveCaller(connectorId);
        accessGuard.requireActiveTargetUser(receiverId);

        if (connectorId.equals(receiverId)) {
            throw AppException.badRequest("Cannot create a private session with yourself");
        }

        Long smallerId = Math.min(receiverId, connectorId);
        Long largerId = Math.max(receiverId, connectorId);

        if (privateSessionRepository.findByConnectorIdAndReceiverId(smallerId, largerId).isPresent()) {
            throw AppException.conflict("Private session already exists");
        }

        PrivateSession privateSession = privateSessionBuilder(smallerId, largerId, connectorId);
        privateSessionRepository.save(privateSession);

        CachePrivateSession cacheSession = PrivateSessionProvider.toCachePrivateSession(privateSession);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                privateSessionRedisDao.addSessionToReceiverIdAndConnectorId(
                        receiverId,
                        connectorId,
                        privateSession.getId()
                );
                privateSessionRedisDao.saveSessionInfo(privateSession.getId(), cacheSession);
            }
        });
    }

    private PrivateSession privateSessionBuilder(Long connectorId, Long receiverId, Long createBy) {
        return PrivateSession.builder()
                .id(snowflakeIdGenerator.nextId())
                .connectorId(connectorId)
                .receiverId(receiverId)
                .status(EntityStatus.DEFAULT.getValue())
                .createBy(createBy)
                .createAt(LocalDateTime.now())
                .build();
    }
}
