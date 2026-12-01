package com.lumibee.hive.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RagCitationDTO {
    private int index;
    private String sourceName;
    private String docType;
    private String sectionTitle;
    private Integer pageNumber;
    private Integer articleId;
    private Double score;
    private String snippet;
}
