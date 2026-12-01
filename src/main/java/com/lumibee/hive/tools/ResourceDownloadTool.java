package com.lumibee.hive.tools;

import cn.hutool.core.io.FileUtil;
import cn.hutool.http.HttpUtil;
import com.lumibee.hive.constant.FileConstant;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Set;

public class ResourceDownloadTool {

    private static final Set<String> ALLOWED_EXTENSIONS = Set.of(
            ".txt", ".md", ".json", ".csv", ".pdf", ".png", ".jpg", ".jpeg", ".webp", ".gif");

    @Tool(description = "Download a resource from a public HTTP/HTTPS URL into the sandbox")
    public String downloadResource(
            @ToolParam(description = "Public HTTP/HTTPS URL of the resource to download") String url,
            @ToolParam(description = "Safe file name to save the resource as") String fileName) {
        Path baseDir = Paths.get(FileConstant.FILE_SAVE_DIR, "download");
        try {
            ToolSecurityUtil.validateExternalHttpUrl(url);
            Path target = ToolSecurityUtil.resolveSafeChildPath(baseDir, fileName, ALLOWED_EXTENSIONS);
            FileUtil.mkParentDirs(target.toFile());
            HttpUtil.downloadFile(url, target.toFile(), 15_000);
            return "Resource downloaded successfully: " + target.getFileName();
        } catch (Exception e) {
            return "Error downloading resource: " + e.getMessage();
        }
    }
}
