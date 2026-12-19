package com.github.peacockxt.service.privatesession;

import com.github.peacockxt.dto.response.PrivateSessionResponse;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.PrivateSessionRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CachePrivateSession;
import com.github.peacockxt.models.PrivateSession;
import com.github.peacockxt.repository.implementation.PrivateSessionRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import com.github.peacockxt.service.provider.PrivateSessionProvider;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.*;

import static java.lang.Math.max;
import static java.lang.Math.min;

@Service
@RequiredArgsConstructor
public class ReadPrivateSession {

    private final PrivateSessionRedisDao privateSessionRedisDao;
    private final PrivateSessionRepository privateSessionRepository;
    private final AccessGuard accessGuard;

    public PrivateSessionResponse getSinglePrivateSessionByUser(Long userId, Long targetId) {
        accessGuard.requireActiveCaller(userId);
        accessGuard.requireActiveTargetUser(targetId);

        Long smallerId = min(userId, targetId);
        Long largerId = max(userId, targetId);

        PrivateSession foundSession = privateSessionRepository.findByConnectorIdAndReceiverId(smallerId, largerId)
                .orElseThrow(() -> AppException.notFound("Private session not found"));

        privateSessionRedisDao.saveSessionInfo(foundSession.getId(), PrivateSessionProvider.toCachePrivateSession(foundSession));

        PrivateSessionResponse privateSessionResponse = new PrivateSessionResponse();
        privateSessionResponse.setPartnerId(targetId);
        privateSessionResponse.setPrivateSessionId(foundSession.getId());
        return privateSessionResponse;
    }

    public List<PrivateSessionResponse> getPrivateSessionByUser(Long userId) {
        accessGuard.requireActiveCaller(userId);

        List<Long> indexes = getPrivateSessionIds(userId);
        if (indexes.isEmpty()) {
            return Collections.emptyList();
        }
        List<CachePrivateSession> privateSessions = getPrivateSessionByIds(indexes);
        return privateSessionResponseBuilder(privateSessions, userId);
    }

    private List<Long> getPrivateSessionIds(Long userId) {
        Set<Long> ids = privateSessionRedisDao.getAllSessionInbox(userId);
        if (ids != null && !ids.isEmpty()) {
            return new ArrayList<>(ids);
        }
        List<Long> result = privateSessionRepository.getPrivateSessionIdsByUserId(userId);
        if (result != null && !result.isEmpty()) {
            privateSessionRedisDao.saveAllSessionIdsToInbox(userId, result);
            return result;
        }
        return Collections.emptyList();
    }

    private List<CachePrivateSession> getPrivateSessionByIds(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return Collections.emptyList();
        }

        List<CachePrivateSession> cached = privateSessionRedisDao.getSessionBatch(ids);
        Map<Long, CachePrivateSession> map = new HashMap<>(ids.size());
        if (cached != null) {
            for (CachePrivateSession ps : cached) {
                if (ps != null) {
                    map.put(ps.getId(), ps);
                }
            }
        }

        List<Long> missingIds = new ArrayList<>();
        for (Long id : ids) {
            if (!map.containsKey(id)) {
                missingIds.add(id);
            }
        }

        if (!missingIds.isEmpty()) {
            List<PrivateSession> fromDb = privateSessionRepository.getPrivateSessionListByIds(missingIds);
            List<CachePrivateSession> toCache = new ArrayList<>(fromDb.size());
            for (PrivateSession entity : fromDb) {
                CachePrivateSession cacheSession = PrivateSessionProvider.toCachePrivateSession(entity);
                map.put(cacheSession.getId(), cacheSession);
                toCache.add(cacheSession);
            }
            if (!toCache.isEmpty()) {
                privateSessionRedisDao.saveSessionInfoBatch(toCache);
            }
        }

        List<CachePrivateSession> result = new ArrayList<>(ids.size());
        for (Long id : ids) {
            CachePrivateSession ps = map.get(id);
            if (ps != null) {
                result.add(ps);
            }
        }
        return result;
    }

    List<PrivateSessionResponse> privateSessionResponseBuilder(List<CachePrivateSession> privateSessions, Long userId) {
        List<PrivateSessionResponse> result = new ArrayList<>();
        for (CachePrivateSession privateSession : privateSessions) {
            if (privateSession == null) continue;
            PrivateSessionResponse privateSessionResponse = new PrivateSessionResponse();
            privateSessionResponse.setPrivateSessionId(privateSession.getId());
            if (privateSession.getConnectorId().equals(userId)) {
                privateSessionResponse.setPartnerId(privateSession.getReceiverId());
            } else {
                privateSessionResponse.setPartnerId(privateSession.getConnectorId());
            }
            result.add(privateSessionResponse);
        }
        return result;
    }
}
