package com.lumibee.hive.controller;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.lumibee.hive.service.OkHttpAiService;
import lombok.extern.log4j.Log4j2;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;

@RestController
@RequestMapping("/ai")
@Log4j2
@Tag(name = "AI 服务", description = "AI 相关的 API 接口，如文章摘要生成等")
public class AiApiController {

    @Autowired private OkHttpAiService okHttpAiService;

    // 请求体 DTO (与前端对应)
    public static class SummaryRequest {
        private String textContent;
        private int maxLength = 100;

        // 无参构造函数，确保JSON反序列化正常
        public SummaryRequest() {}
        
        public String getTextContent() { return textContent; }
        public void setTextContent(String textContent) { this.textContent = textContent; }
        public int getMaxLength() { return maxLength; }
        public void setMaxLength(int maxLength) { this.maxLength = maxLength; }
        
        @Override
        public String toString() {
            return "SummaryRequest{textContent='" + textContent + "', maxLength=" + maxLength + "}";
        }
    }

    // 响应体 DTO (与前端对应)
    public static class SummaryResponse {
        private String summary;
        
        // 无参构造函数，确保JSON序列化正常
        public SummaryResponse() {}
        
        public SummaryResponse(String summary) { 
            this.summary = summary; 
        }
        
        public String getSummary() { 
            return summary; 
        }
        
        public void setSummary(String summary) { 
            this.summary = summary; 
        }
        
        @Override
        public String toString() {
            return "SummaryResponse{summary='" + summary + "'}";
        }
    }

    @PostMapping("/generate-summary-deepseek")
    @Operation(summary = "生成文章摘要", description = "使用大模型为文章生成摘要")
    @ApiResponses(value = {
        @ApiResponse(responseCode = "200", description = "摘要生成成功", 
                    content = @Content(schema = @Schema(implementation = SummaryResponse.class))),
        @ApiResponse(responseCode = "400", description = "请求参数错误"),
        @ApiResponse(responseCode = "500", description = "AI 服务异常")
    })
    public ResponseEntity<SummaryResponse> generateSummaryWithDeepSeek(
        @Parameter(description = "摘要生成请求数据") @RequestBody SummaryRequest request) {
        
        if (request == null || request.getTextContent() == null || request.getTextContent().trim().isEmpty()) {
            return ResponseEntity.badRequest().body(new SummaryResponse("文本内容不能为空。"));
        }
        if (request.getTextContent().length() > 20_000) {
            return ResponseEntity.badRequest().body(new SummaryResponse("文本长度超过 20000 字符上限。"));
        }
        int safeMaxLength = Math.min(Math.max(20, request.getMaxLength()), 500);

        try {
            String summary = okHttpAiService.generateSummary(request.getTextContent(), safeMaxLength);
            if (summary == null || summary.trim().isEmpty() || summary.contains("生成摘要失败")) {
                log.warn("摘要服务返回无效结果");
                return ResponseEntity.status(500).body(new SummaryResponse("生成摘要失败，请稍后再试。"));
            }
            return ResponseEntity.ok(new SummaryResponse(summary));
        } catch (Exception e) {
            log.error("生成摘要失败", e);
            return ResponseEntity.status(500).body(new SummaryResponse("生成摘要失败，请稍后再试。"));
        }
    }
}