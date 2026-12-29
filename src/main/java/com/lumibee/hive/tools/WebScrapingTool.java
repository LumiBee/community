package com.lumibee.hive.tools;

import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;

public class WebScrapingTool {

    private static final int MAX_DOWNLOAD_BYTES = 2 * 1024 * 1024;
    private static final int MAX_TEXT_CHARS = 20_000;

    @Tool(description = "Scrape web content from a public HTTP/HTTPS URL")
    public String scrapeWebPage(@ToolParam(description = "Public HTTP/HTTPS URL of the web page to scrape") String url) {
        try {
            URI uri = ToolSecurityUtil.validateExternalHttpUrl(url);
            Request request = new Request.Builder()
                    .url(uri.toString())
                    .header("User-Agent", "HiveLumi-IoT-Agent/1.0")
                    .get()
                    .build();
            try (Response response = ToolSecurityUtil.safeHttpClient().newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    return "Error occurred while scraping the web page: HTTP " + response.code();
                }
                ResponseBody body = response.body();
                if (body == null) {
                    return "";
                }
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int total = 0;
                try (InputStream in = body.byteStream()) {
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        total += n;
                        if (total > MAX_DOWNLOAD_BYTES) {
                            break;
                        }
                        out.write(buf, 0, n);
                    }
                }
                Document doc = Jsoup.parse(out.toString(StandardCharsets.UTF_8), uri.toString());
                String text = doc.text();
                return text.length() > MAX_TEXT_CHARS ? text.substring(0, MAX_TEXT_CHARS) : text;
            }
        } catch (Exception e) {
            return "Error occurred while scraping the web page: " + e.getMessage();
        }
    }
}
