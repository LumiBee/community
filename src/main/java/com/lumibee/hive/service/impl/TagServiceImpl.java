package com.lumibee.hive.service.impl;

import com.lumibee.hive.service.*;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.lumibee.hive.config.SlugGenerator;
import com.lumibee.hive.dto.TagDTO;
import com.lumibee.hive.mapper.TagMapper;
import com.lumibee.hive.model.Tag;

import lombok.extern.log4j.Log4j2;

/**
 * 标签服务实现类
 * 负责标签相关的业务逻辑处理，包括标签的增删改查、文章标签关系管理等
 */
@Service
@Log4j2
public class TagServiceImpl implements TagService {

    @Autowired
    private TagMapper tagMapper;
    @Autowired
    private RedisClearCacheService redisClearCacheService;
    @Autowired
    private RedisCounterService redisCounterService;

    /**
     * 增加标签的文章计数
     * 
     * @param tagId 标签ID
     */
    @Override
    @Transactional
    public void incrementArticleCount(int tagId) {
        if (tagId > 0) {
            tagMapper.incrementArticleCount(tagId);

            // 更新 Redis 计数器
            try {
                redisCounterService.incrementTagArticle(tagId);
            } catch (Exception e) {
                log.error("更新 Redis 标签文章计数时出错: {}", e.getMessage());
            }

            // 清除标签相关缓存
            try {
                redisClearCacheService.clearAllTagListCaches();
                // 获取标签信息以清除标签详情缓存
                Tag tag = tagMapper.selectById(tagId);
                if (tag != null) {
                    redisClearCacheService.clearTagDetailCaches(tag.getSlug());
                }
            } catch (Exception e) {
                log.error("清除标签相关缓存时出错: {}", e.getMessage());
            }
        }
    }

    /**
     * 选择或创建标签
     * 
     * @param tagNames 标签名称列表
     * @return 标签集合
     */
    @Override
    @Transactional
    public Set<Tag> selectOrCreateTags(List<String> tagNames) {
        Set<Tag> tags = new HashSet<>();
        if (tagNames != null) {
            for (String tagName : tagNames) {
                Tag tag = selectOrCreateTag(tagName);
                if (tag != null) {
                    tags.add(tag);
                }
            }
        }
        return tags;
    }

    /**
     * 根据文章ID获取标签列表
     * 
     * @param articleId 文章ID
     * @return 标签列表
     */
    @Override
    @Cacheable(value = "tags::list::article", key = "#articleId")
    @Transactional(readOnly = true)
    public List<Tag> selectTagsByArticleId(int articleId) {
        return tagMapper.selectTagsByArticleId(articleId);
    }

    /**
     * 获取所有标签列表
     * 
     * @return 标签DTO列表
     */
    @Override
    @Cacheable(value = "tags::list::all", key = "''")
    @Transactional(readOnly = true)
    public List<TagDTO> selectAllTags() {
        List<TagDTO> result = tagMapper.selectAllTags();
        if (result == null) {
            return List.of();
        }
        for (TagDTO tag : result) {
            try {
                int articleCount = redisCounterService.getTagArticleCount(tag.getTagId());
                if (!redisCounterService.existsTagArticleCount(tag.getTagId())) {
                    articleCount = tag.getArticleCount() != null ? tag.getArticleCount() : 0;
                    redisCounterService.setTagArticleCount(tag.getTagId(), articleCount);
                }
                tag.setArticleCount(articleCount);
            } catch (Exception e) {
                log.debug("获取标签 {} Redis 计数降级为 DB 值: {}", tag.getTagId(), e.getMessage());
            }
        }
        return result;
    }

    /**
     * 插入文章标签关系
     * 
     * @param articleId 文章ID
     * @param tagId     标签ID
     */
    @Override
    @Transactional
    public void insertTagArticleRelation(int articleId, int tagId) {
        tagMapper.insertTagArticleRelation(articleId, tagId);

        // 更新 Redis 计数器
        try {
            redisCounterService.incrementTagArticle(tagId);
        } catch (Exception e) {
            log.error("更新 Redis 标签文章计数时出错: {}", e.getMessage());
        }

        // 清除标签相关缓存
        try {
            redisClearCacheService.clearArticleTagsCaches(articleId);
            redisClearCacheService.clearAllTagListCaches();
            // 获取标签信息以清除标签详情缓存
            Tag tag = tagMapper.selectById(tagId);
            if (tag != null) {
                redisClearCacheService.clearTagDetailCaches(tag.getSlug());
            }
        } catch (Exception e) {
            log.error("清除标签相关缓存时出错: {}", e.getMessage());
        }
    }

    @Override
    @Cacheable(value = "tags::detail", key = "#slug")
    @Transactional(readOnly = true)
    public TagDTO selectTagBySlug(String slug) {
        // 参数验证
        if (slug == null || slug.trim().isEmpty()) {
            log.warn("selectTagBySlug called with null or empty slug");
            return null;
        }

        TagDTO result = tagMapper.selectBySlug(slug.trim());
        if (result == null) {
            log.debug("No tag found for slug: {}", slug);
            return null;
        }
        try {
            int articleCount = redisCounterService.getTagArticleCount(result.getTagId());
            if (!redisCounterService.existsTagArticleCount(result.getTagId())) {
                articleCount = result.getArticleCount() != null ? result.getArticleCount() : 0;
                redisCounterService.setTagArticleCount(result.getTagId(), articleCount);
            }
            result.setArticleCount(articleCount);
        } catch (Exception e) {
            log.debug("获取标签 {} Redis 计数降级为 DB 值: {}", result.getTagId(), e.getMessage());
        }
        return result;
    }

    public Tag selectOrCreateTag(String tagName) {
        if (tagName == null || tagName.isEmpty()) {
            return null;
        }

        // 根据 tagName 查询是否存在
        String trimmedTagName = tagName.trim();
        QueryWrapper<Tag> queryWrapper = new QueryWrapper<>();
        queryWrapper.eq("name", trimmedTagName);
        Tag tag = tagMapper.selectOne(queryWrapper);

        if (tag != null) {
            return tag;
        }

        Tag newTag = new Tag();
        newTag.setName(trimmedTagName);
        newTag.setSlug(SlugGenerator.generateSlug(trimmedTagName));
        newTag.setGmtCreate(LocalDateTime.now());
        newTag.setArticleCount(0);

        try {
            tagMapper.insert(newTag);
            redisClearCacheService.clearAllTagListCaches();
            return newTag;
        } catch (Exception e) {
            return tagMapper.selectOne(queryWrapper);
        }

    }

}
