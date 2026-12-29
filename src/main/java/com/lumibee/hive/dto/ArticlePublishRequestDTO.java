package com.lumibee.hive.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

@Data
public class ArticlePublishRequestDTO {
    private Integer articleId;
    @Size(max = 200, message = "标题长度不能超过200个字符")
    private String title;
    private String content;
    @Size(max = 500, message = "摘要长度不能超过500个字符")
    private String excerpt;

    private List<String> tagsName;
    private String portfolioName;
    private String coverImg;
    private Boolean allowComments;
}
