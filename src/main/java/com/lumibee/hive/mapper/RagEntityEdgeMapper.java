package com.lumibee.hive.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.lumibee.hive.model.RagEntityEdge;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface RagEntityEdgeMapper extends BaseMapper<RagEntityEdge> {

    @Insert("""
            <script>
            INSERT INTO rag_entity_edges
            (user_id, source_entity, relation, target_entity, source_filename, doc_type, parent_key, weight, gmt_create)
            VALUES
            <foreach collection='items' item='item' separator=','>
            (#{item.userId}, #{item.sourceEntity}, #{item.relation}, #{item.targetEntity},
             #{item.sourceFilename}, #{item.docType}, #{item.parentKey}, #{item.weight}, #{item.gmtCreate})
            </foreach>
            </script>
            """)
    int insertBatch(@Param("items") List<RagEntityEdge> items);

    @Select("""
            <script>
            SELECT * FROM (
                (SELECT * FROM rag_entity_edges
                 WHERE user_id = #{userId}
                   AND source_entity IN
                   <foreach collection='entities' item='e' open='(' separator=',' close=')'>#{e}</foreach>
                   <if test='fileName != null and fileName != ""'> AND source_filename = #{fileName}</if>
                 ORDER BY weight DESC LIMIT #{limit})
                UNION
                (SELECT * FROM rag_entity_edges
                 WHERE user_id = #{userId}
                   AND target_entity IN
                   <foreach collection='entities' item='e' open='(' separator=',' close=')'>#{e}</foreach>
                   <if test='fileName != null and fileName != ""'> AND source_filename = #{fileName}</if>
                 ORDER BY weight DESC LIMIT #{limit})
                <if test='includeCommunity'>
                UNION
                (SELECT * FROM rag_entity_edges
                 WHERE doc_type = 'article'
                   AND source_entity IN
                   <foreach collection='entities' item='e' open='(' separator=',' close=')'>#{e}</foreach>
                   <if test='fileName != null and fileName != ""'> AND source_filename = #{fileName}</if>
                 ORDER BY weight DESC LIMIT #{limit})
                UNION
                (SELECT * FROM rag_entity_edges
                 WHERE doc_type = 'article'
                   AND target_entity IN
                   <foreach collection='entities' item='e' open='(' separator=',' close=')'>#{e}</foreach>
                   <if test='fileName != null and fileName != ""'> AND source_filename = #{fileName}</if>
                 ORDER BY weight DESC LIMIT #{limit})
                </if>
            ) merged
            ORDER BY weight DESC
            LIMIT #{limit}
            </script>
            """)
    List<RagEntityEdge> selectByEntitiesIndexed(
            @Param("userId") Long userId,
            @Param("entities") List<String> entities,
            @Param("fileName") String fileName,
            @Param("limit") int limit,
            @Param("includeCommunity") boolean includeCommunity);
}
