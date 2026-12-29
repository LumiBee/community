package com.lumibee.hive.service;

import com.lumibee.hive.dto.ArticleExcerptDTO;
import com.lumibee.hive.dto.SitemapUrl;
import com.lumibee.hive.dto.TagDTO;
import com.lumibee.hive.mapper.ArticleMapper;
import com.lumibee.hive.mapper.PortfolioMapper;
import com.lumibee.hive.mapper.TagMapper;
import com.lumibee.hive.model.Portfolio;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

@Service
public class SitemapService {

    @Value("${app.frontend.base-url:https://www.hivelumi.com}")
    private String baseUrl;

    @Autowired private ArticleMapper articleMapper;
    @Autowired private TagMapper tagMapper;
    @Autowired private PortfolioMapper portfolioMapper;

    public String generateSitemapXml() {
        String normalizedBase = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        StringBuilder xml = new StringBuilder();
        xml.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        xml.append("<urlset xmlns=\"http://www.sitemaps.org/schemas/sitemap/0.9\">\n");

        List<SitemapUrl> urls = new ArrayList<>();
        urls.add(new SitemapUrl(normalizedBase + "/", LocalDate.now()));
        urls.add(new SitemapUrl(normalizedBase + "/portfolio", LocalDate.now()));
        urls.add(new SitemapUrl(normalizedBase + "/tags", LocalDate.now()));
        urls.add(new SitemapUrl(normalizedBase + "/iot-lab", LocalDate.now()));

        List<ArticleExcerptDTO> articles = articleMapper.selectSitemapDetails();
        if (articles != null) {
            for (ArticleExcerptDTO article : articles) {
                if (article == null || article.getSlug() == null || article.getSlug().isBlank()) {
                    continue;
                }
                LocalDate mod = article.getGmtModified() != null ? article.getGmtModified().toLocalDate() : LocalDate.now();
                urls.add(new SitemapUrl(normalizedBase + "/article/" + article.getSlug(), mod));
            }
        }

        List<TagDTO> tags = tagMapper.selectSitemapDetails();
        if (tags != null) {
            for (TagDTO tag : tags) {
                if (tag == null || tag.getSlug() == null || tag.getSlug().isBlank()) {
                    continue;
                }
                urls.add(new SitemapUrl(normalizedBase + "/tags/" + tag.getSlug(), LocalDate.now()));
            }
        }

        List<Portfolio> portfolios = portfolioMapper.selectSitemapPortfolios();
        if (portfolios != null) {
            for (Portfolio portfolio : portfolios) {
                if (portfolio == null || portfolio.getId() == null) {
                    continue;
                }
                LocalDate mod = portfolio.getGmtModified() != null ? portfolio.getGmtModified().toLocalDate() : LocalDate.now();
                urls.add(new SitemapUrl(normalizedBase + "/portfolio/" + portfolio.getId(), mod));
            }
        }

        for (SitemapUrl url : urls) {
            xml.append("  <url>\n");
            xml.append("    <loc>").append(escapeXml(url.getLoc())).append("</loc>\n");
            xml.append("    <lastmod>").append(url.getLastMod()).append("</lastmod>\n");
            xml.append("    <changefreq>").append(escapeXml(url.getChangeFreq())).append("</changefreq>\n");
            xml.append("    <priority>").append(url.getPriority()).append("</priority>\n");
            xml.append("  </url>\n");
        }

        xml.append("</urlset>");
        return xml.toString();
    }

    private String escapeXml(String input) {
        if (input == null) {
            return "";
        }
        return input.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;");
    }
}
