package com.lumibee.hive.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.lumibee.hive.model.RagEntityStats;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface RagEntityStatsMapper extends BaseMapper<RagEntityStats> {

    @Insert("""
            <script>
            INSERT INTO rag_entity_stats (user_id, doc_type, entity, doc_freq, total_docs, gmt_modified)
            VALUES
            <foreach collection='items' item='item' separator=','>
            (#{item.userId}, #{item.docType}, #{item.entity}, #{item.docFreq}, #{item.totalDocs}, #{item.gmtModified})
            </foreach>
            ON DUPLICATE KEY UPDATE
                doc_freq = VALUES(doc_freq),
                total_docs = VALUES(total_docs),
                gmt_modified = VALUES(gmt_modified)
            </script>
            """)
    int upsertBatch(@Param("items") List<RagEntityStats> items);

    @Select("""
            <script>
            SELECT * FROM rag_entity_stats
            WHERE entity IN
            <foreach collection='entities' item='e' open='(' separator=',' close=')'>#{e}</foreach>
              AND (user_id = #{userId}
              <if test='includeCommunity'> OR doc_type = 'article'</if>
              )
            </script>
            """)
    List<RagEntityStats> selectByEntities(
            @Param("userId") Long userId,
            @Param("entities") List<String> entities,
            @Param("includeCommunity") boolean includeCommunity);
}
