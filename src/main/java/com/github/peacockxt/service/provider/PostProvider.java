package com.github.peacockxt.service.provider;

import com.github.peacockxt.infrastructure.cache.PostRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CachePost;
import com.github.peacockxt.models.Post;
import com.github.peacockxt.repository.implementation.PostRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
@RequiredArgsConstructor
public class PostProvider {

    private final PostRepository postRepository;
    private final PostRedisDao postRedisDao;

    public Optional<CachePost> findById(Long postId) {
        if (postId == null) {
            return Optional.empty();
        }
        CachePost cached = postRedisDao.getPostData(postId);
        if (cached != null) {
            return Optional.of(cached);
        }

        Post post = postRepository.findById(postId).orElse(null);
        if (post == null) {
            return Optional.empty();
        }

        CachePost cachePost = toCachePost(post);
        postRedisDao.savePostBatch(Collections.singletonList(cachePost));
        return Optional.of(cachePost);
    }

    public Map<Long, CachePost> findByIds(Collection<Long> postIds) {
        if (postIds == null || postIds.isEmpty()) {
            return Collections.emptyMap();
        }

        List<Long> uniqueIds = postIds.stream()
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (uniqueIds.isEmpty()) {
            return Collections.emptyMap();
        }

        List<CachePost> cached = postRedisDao.getPostsBatch(uniqueIds);
        Map<Long, CachePost> pool = new HashMap<>(uniqueIds.size());
        if (cached != null) {
            for (CachePost p : cached) {
                if (p != null && p.getPostId() != null) {
                    pool.put(p.getPostId(), p);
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
            List<Post> fromDb = postRepository.getPostsByPostIdIn(missingIds);
            List<CachePost> toCache = new ArrayList<>(fromDb.size());
            for (Post entity : fromDb) {
                CachePost cachePost = toCachePost(entity);
                pool.put(cachePost.getPostId(), cachePost);
                toCache.add(cachePost);
            }
            if (!toCache.isEmpty()) {
                postRedisDao.savePostBatch(toCache);
            }
        }

        return pool;
    }

    public static CachePost toCachePost(Post post) {
        if (post == null) {
            return null;
        }
        return CachePost.builder()
                .postId(post.getPostId())
                .title(post.getTitle())
                .description(post.getDescription())
                .status(post.getStatus())
                .createAt(post.getCreateAt())
                .updateAt(post.getUpdateAt())
                .createBy(post.getCreateBy())
                .updateBy(post.getUpdateBy())
                .teamId(post.getTeamId())
                .build();
    }
}
