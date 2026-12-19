package com.github.peacockxt.service.provider;

import com.github.peacockxt.infrastructure.cache.PrivateSessionRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CachePrivateSession;
import com.github.peacockxt.models.PrivateSession;
import com.github.peacockxt.repository.implementation.PrivateSessionRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
@RequiredArgsConstructor
public class PrivateSessionProvider {

    private final PrivateSessionRepository privateSessionRepository;
    private final PrivateSessionRedisDao privateSessionRedisDao;

    public Optional<CachePrivateSession> findById(Long sessionId) {
        if (sessionId == null) {
            return Optional.empty();
        }
        List<CachePrivateSession> cached = privateSessionRedisDao.getSessionBatch(Collections.singletonList(sessionId));
        if (cached != null && !cached.isEmpty() && cached.get(0) != null) {
            return Optional.of(cached.get(0));
        }

        PrivateSession entity = privateSessionRepository.getPrivateSessionById(sessionId);
        if (entity == null) {
            return Optional.empty();
        }

        CachePrivateSession cacheSession = toCachePrivateSession(entity);
        privateSessionRedisDao.saveSessionInfo(sessionId, cacheSession);
        return Optional.of(cacheSession);
    }

    public Map<Long, CachePrivateSession> findByIds(Collection<Long> sessionIds) {
        if (sessionIds == null || sessionIds.isEmpty()) {
            return Collections.emptyMap();
        }

        List<Long> uniqueIds = sessionIds.stream()
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (uniqueIds.isEmpty()) {
            return Collections.emptyMap();
        }

        List<CachePrivateSession> cached = privateSessionRedisDao.getSessionBatch(uniqueIds);
        Map<Long, CachePrivateSession> pool = new HashMap<>(uniqueIds.size());
        if (cached != null) {
            for (CachePrivateSession s : cached) {
                if (s != null && s.getId() != null) {
                    pool.put(s.getId(), s);
                }
            }
        }

        List<Long> missingIds = new ArrayList<>();
        for (Long id : uniqueIds) {
            if (!pool.containsKey(id)) {
                missingIds.add(id);
            }
        }

        if (!missingIds.isEmpty()) {
            List<PrivateSession> fromDb = privateSessionRepository.getPrivateSessionListByIds(missingIds);
            List<CachePrivateSession> toCache = new ArrayList<>(fromDb.size());
            for (PrivateSession entity : fromDb) {
                CachePrivateSession cacheSession = toCachePrivateSession(entity);
                pool.put(cacheSession.getId(), cacheSession);
                toCache.add(cacheSession);
            }
            if (!toCache.isEmpty()) {
                privateSessionRedisDao.saveSessionInfoBatch(toCache);
            }
        }

        return pool;
    }

    public static CachePrivateSession toCachePrivateSession(PrivateSession entity) {
        if (entity == null) {
            return null;
        }
        return CachePrivateSession.builder()
                .id(entity.getId())
                .connectorId(entity.getConnectorId())
                .receiverId(entity.getReceiverId())
                .createAt(entity.getCreateAt())
                .status(entity.getStatus())
                .createBy(entity.getCreateBy())
                .build();
    }
}
