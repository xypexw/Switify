package com.github.peacockxt.service.post;

import com.github.peacockxt.dto.response.PostResponse;
import com.github.peacockxt.infrastructure.cache.PostRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CachePost;
import com.github.peacockxt.models.Post;
import com.github.peacockxt.models.constant.EntityStatus;
import com.github.peacockxt.repository.implementation.PostRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import com.github.peacockxt.service.provider.PostProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
@Slf4j
@RequiredArgsConstructor
public class ReadPostService {

    private static final int LIMIT = 40;
    private static final int CACHE_LIMIT = 500;

    private final PostRepository postRepository;
    private final PostRedisDao postRedisDao;
    private final AccessGuard accessGuard;

    public List<PostResponse> getPosts(Long userId, Long teamId, Long cursorPostId) {
        accessGuard.requireTeamMember(userId, teamId);

        Set<Long> cachedPostIds = postRedisDao.getPostIdsBeforeCursor(teamId, cursorPostId, LIMIT);
        List<Long> postIdsToFetch = (cachedPostIds != null) ? new ArrayList<>(cachedPostIds) : new ArrayList<>();

        if (postIdsToFetch.isEmpty()) {
            if (cursorPostId == null) {
                List<Long> dbIds = postRepository.findPostIdByTeamIdAndPostIdLessThanOrderByPostIdDesc(
                        teamId, Long.MAX_VALUE, PageRequest.of(0, CACHE_LIMIT)
                );
                if (dbIds == null || dbIds.isEmpty()) {
                    return Collections.emptyList();
                }
                postRedisDao.savePostIndexes(dbIds, teamId);
                postIdsToFetch = dbIds.subList(0, Math.min(dbIds.size(), LIMIT));
            } else {
                List<Long> dbIds = postRepository.findPostIdByTeamIdAndPostIdLessThanOrderByPostIdDesc(
                        teamId, cursorPostId, PageRequest.of(0, LIMIT)
                );
                if (dbIds == null || dbIds.isEmpty()) {
                    return Collections.emptyList();
                }
                postIdsToFetch = dbIds;
            }
        }

        if (postIdsToFetch.isEmpty()) {
            return Collections.emptyList();
        }

        List<CachePost> cachedPosts = postRedisDao.getPostsBatch(postIdsToFetch);
        Map<Long, CachePost> postMap = new HashMap<>(postIdsToFetch.size());
        if (cachedPosts != null) {
            for (CachePost post : cachedPosts) {
                if (post != null) {
                    postMap.put(post.getPostId(), post);
                }
            }
        }

        List<Long> missingIds = new ArrayList<>();
        for (Long postId : postIdsToFetch) {
            if (!postMap.containsKey(postId)) {
                missingIds.add(postId);
            }
        }

        if (!missingIds.isEmpty()) {
            List<Post> missingPostsFromDb = postRepository.getPostsByPostIdIn(missingIds);
            List<CachePost> toCache = new ArrayList<>(missingPostsFromDb.size());
            for (Post entity : missingPostsFromDb) {
                CachePost cachePost = PostProvider.toCachePost(entity);
                postMap.put(cachePost.getPostId(), cachePost);
                toCache.add(cachePost);
            }
            if (!toCache.isEmpty()) {
                postRedisDao.savePostBatch(toCache);
            }
        }

        List<PostResponse> responses = new ArrayList<>();
        for (Long postId : postIdsToFetch) {
            CachePost post = postMap.get(postId);
            if (post == null || EntityStatus.DELETED.matches(post.getStatus())) {
                continue;
            }
            responses.add(mapToResponse(post));
        }

        return responses;
    }

    public PostResponse getPostDetail(Long userId, Long teamId, Long postId) {
        CachePost post = accessGuard.requirePostAccess(userId, postId, teamId, false).post();
        return mapToResponse(post);
    }

    private PostResponse mapToResponse(CachePost post) {
        return PostResponse.builder()
                .postId(post.getPostId().toString())
                .title(post.getTitle())
                .description(post.getDescription())
                .status(post.getStatus())
                .createAt(post.getCreateAt())
                .updateAt(post.getUpdateAt())
                .createBy(post.getCreateBy() != null ? post.getCreateBy().toString() : null)
                .build();
    }
}
