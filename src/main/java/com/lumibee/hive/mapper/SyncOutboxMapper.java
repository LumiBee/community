package com.lumibee.hive.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.lumibee.hive.model.SyncOutbox;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface SyncOutboxMapper extends BaseMapper<SyncOutbox> {

    @Select("SELECT * FROM sync_outbox WHERE status = 'PENDING' AND next_retry_at <= NOW() ORDER BY id ASC LIMIT #{limit} FOR UPDATE SKIP LOCKED")
    List<SyncOutbox> selectPendingForUpdate(@Param("limit") int limit);

    @Select("SELECT MAX(entity_version) FROM sync_outbox WHERE aggregate_type = #{aggregateType} AND aggregate_id = #{aggregateId} AND target_channel = #{targetChannel}")
    Long findLatestVersion(@Param("aggregateType") String aggregateType,
                           @Param("aggregateId") Long aggregateId,
                           @Param("targetChannel") String targetChannel);

    @Update("UPDATE sync_outbox SET status = 'PENDING', locked_by = NULL, locked_at = NULL WHERE status = 'PROCESSING' AND locked_at < DATE_SUB(NOW(), INTERVAL #{minutes} MINUTE)")
    int reclaimStaleLocks(@Param("minutes") int minutes);

    @Select("SELECT * FROM sync_outbox WHERE status = 'DEAD' ORDER BY gmt_modified DESC LIMIT #{limit}")
    List<SyncOutbox> selectDeadEvents(@Param("limit") int limit);
}
