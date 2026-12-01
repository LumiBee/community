package com.lumibee.hive.dto;

import com.lumibee.hive.model.User;
import lombok.Data;

import java.time.LocalDateTime;

@Data
public class UserDTO {
    private Long id;
    private String name;
    private String avatarUrl;
    private String backgroundImgUrl;
    private String bio;
    private LocalDateTime gmtCreate;
    private User.UserRole role;

    public UserDTO() {
    }

    public UserDTO(String name, String avatarUrl, Long id, String bio, User.UserRole role) {
        this.name = name;
        this.avatarUrl = avatarUrl;
        this.id = id;
        this.bio = bio;
        this.role = role;
    }

    public static UserDTO fromUser(User user) {
        if (user == null) {
            return null;
        }
        UserDTO dto = new UserDTO(user.getName(), user.getAvatarUrl(), user.getId(), user.getBio(), user.getRole());
        dto.setBackgroundImgUrl(user.getBackgroundImgUrl());
        dto.setGmtCreate(user.getGmtCreate());
        return dto;
    }
}
