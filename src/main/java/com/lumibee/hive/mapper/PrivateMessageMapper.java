package com.lumibee.hive.mapper;

import java.util.List;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.lumibee.hive.model.PrivateMessage;

@Mapper
public interface PrivateMessageMapper extends BaseMapper<PrivateMessage> {

    @Select("SELECT * FROM private_messages " +
            "WHERE deleted = 0 AND (sender_id = #{userId} OR receiver_id = #{userId}) " +
            "ORDER BY gmt_create DESC, id DESC")
    List<PrivateMessage> selectUserMessages(@Param("userId") Long userId);

    @Select("SELECT * FROM private_messages " +
            "WHERE deleted = 0 AND (" +
            "  (sender_id = #{userId} AND receiver_id = #{peerId}) OR " +
            "  (sender_id = #{peerId} AND receiver_id = #{userId})" +
            ") ORDER BY gmt_create ASC, id ASC")
    List<PrivateMessage> selectConversationMessages(@Param("userId") Long userId, @Param("peerId") Long peerId);

    @Update("UPDATE private_messages SET is_read = 1 " +
            "WHERE deleted = 0 AND receiver_id = #{receiverId} AND sender_id = #{senderId} AND is_read = 0")
    int markConversationAsRead(@Param("receiverId") Long receiverId, @Param("senderId") Long senderId);

    @Select("SELECT COUNT(*) FROM private_messages " +
            "WHERE deleted = 0 AND receiver_id = #{userId} AND is_read = 0")
    long countUnreadByUserId(@Param("userId") Long userId);

    @Select("SELECT COUNT(*) FROM private_messages " +
            "WHERE deleted = 0 AND (" +
            "  (sender_id = #{userId} AND receiver_id = #{peerId}) OR " +
            "  (sender_id = #{peerId} AND receiver_id = #{userId})" +
            ")")
    long countConversationMessages(@Param("userId") Long userId, @Param("peerId") Long peerId);
}
