package com.lumibee.hive.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.lumibee.hive.model.User;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface UserMapper extends BaseMapper<User> {

    @Select("SELECT * FROM user WHERE name = #{name} AND deleted = 0 LIMIT 1")
    User selectByName(@Param("name") String name);

    @Select("SELECT * FROM user WHERE email = #{email} AND deleted = 0 LIMIT 1")
    User selectByEmail(@Param("email") String email);

    @Select("SELECT * FROM user WHERE github_id = #{githubId} AND deleted = 0 LIMIT 1")
    User selectByGithubId(@Param("githubId") String githubId);

    @Update("UPDATE user SET points = points + #{points} WHERE id = #{userId} AND deleted = 0 AND (#{points} >= 0 OR points + #{points} >= 0)")
    int changePoints(@Param("userId") Long userId, @Param("points") Integer points);
}
