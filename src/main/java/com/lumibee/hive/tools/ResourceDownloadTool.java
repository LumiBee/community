package com.lumibee.hive.tools;

import cn.hutool.core.io.FileUtil;
import com.lumibee.hive.constant.FileConstant;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Set;
import java.util.concurrent.TimeUnit;

public class ResourceDownloadTool {

    private static final long MAX_DOWNLOAD_BYTES = 20L * 1024 * 1024;
    private static final OkHttpClient HTTP_CLIENT = new OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build();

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

            Request request = new Request.Builder().url(url.trim()).get().build();
            try (Response response = HTTP_CLIENT.newCall(request).execute()) {
                if (response.isRedirect()) {
                    return "Error downloading resource: HTTP redirects are not allowed";
                }
                if (!response.isSuccessful()) {
                    return "Error downloading resource: HTTP " + response.code();
                }
                ResponseBody body = response.body();
                if (body == null) {
                    return "Error downloading resource: Empty response body";
                }
                if (body.contentLength() > MAX_DOWNLOAD_BYTES) {
                    return "Error downloading resource: File exceeds 20MB limit";
                }

                try (InputStream in = body.byteStream(); OutputStream out = Files.newOutputStream(target)) {
                    byte[] buffer = new byte[8192];
                    long total = 0;
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        total += read;
                        if (total > MAX_DOWNLOAD_BYTES) {
                            Files.deleteIfExists(target);
                            return "Error downloading resource: File exceeds 20MB limit";
                        }
                        out.write(buffer, 0, read);
                    }
                } catch (IOException e) {
                    Files.deleteIfExists(target);
                    throw e;
                }
            }
            return "Resource downloaded successfully: " + target.getFileName();
        } catch (Exception e) {
            return "Error downloading resource: " + e.getMessage();
        }
    }
}
