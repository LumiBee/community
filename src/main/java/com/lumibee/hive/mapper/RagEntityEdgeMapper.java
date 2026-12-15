package com.lumibee.hive.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.lumibee.hive.model.RagEntityEdge;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface RagEntityEdgeMapper extends BaseMapper<RagEntityEdge> {

    @Insert("""
            <script>
            INSERT INTO rag_entity_edges
            (user_id, source_entity, relation, target_entity, source_filename, parent_key, weight, gmt_create)
            VALUES
            <foreach collection='items' item='item' separator=','>
            (#{item.userId}, #{item.sourceEntity}, #{item.relation}, #{item.targetEntity},
             #{item.sourceFilename}, #{item.parentKey}, #{item.weight}, #{item.gmtCreate})
            </foreach>
            </script>
            """)
    int insertBatch(@Param("items") List<RagEntityEdge> items);
}
