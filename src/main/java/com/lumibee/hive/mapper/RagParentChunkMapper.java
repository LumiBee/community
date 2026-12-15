package com.lumibee.hive.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.lumibee.hive.model.RagParentChunk;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

@Mapper
public interface RagParentChunkMapper extends BaseMapper<RagParentChunk> {

    @Insert("""
            <script>
            INSERT INTO rag_parent_chunks
            (parent_key, user_id, doc_type, source_filename, article_id, section_title, page_number, chunk_order, content, gmt_create)
            VALUES
            <foreach collection='items' item='item' separator=','>
            (#{item.parentKey}, #{item.userId}, #{item.docType}, #{item.sourceFilename}, #{item.articleId},
             #{item.sectionTitle}, #{item.pageNumber}, #{item.chunkOrder}, #{item.content}, #{item.gmtCreate})
            </foreach>
            </script>
            """)
    int insertBatch(@Param("items") List<RagParentChunk> items);
}
