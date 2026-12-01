package com.lumibee.hive.tools;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

public class WebScrapingTool {

    @Tool(description = "Scrape web content from a public HTTP/HTTPS URL")
    public String scrapeWebPage(@ToolParam(description = "Public HTTP/HTTPS URL of the web page to scrape") String url) {
        try {
            ToolSecurityUtil.validateExternalHttpUrl(url);
            Document doc = Jsoup.connect(url)
                    .timeout(10_000)
                    .followRedirects(false)
                    .get();
            String text = doc.text();
            return text.length() > 20_000 ? text.substring(0, 20_000) : text;
        } catch (Exception e) {
            return "Error occurred while scraping the web page: " + e.getMessage();
        }
    }
}
