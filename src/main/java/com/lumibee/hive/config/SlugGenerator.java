package com.lumibee.hive.config;

import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

@Component
public class SlugGenerator {

    private static final Pattern NONLATIN = Pattern.compile("[^\\w-]");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Pattern CONSECUTIVE_HYPHENS = Pattern.compile("-{2,}");
    private static final Pattern EDGE_HYPHENS = Pattern.compile("^-|-$");

    public static String generateSlug(String input) {
        if (input == null || input.isBlank()) {
            return "";
        }

        String trimmed = input.trim();
        String title = trimmed.toLowerCase(Locale.ENGLISH);
        title = title.replaceAll("[\\u4e00-\\u9fff]", "");
        title = Normalizer.normalize(title, Normalizer.Form.NFD);
        title = title.replaceAll("\\p{InCombiningDiacriticalMarks}", "");

        title = title.replace('đ', 'd')
                .replace('ħ', 'h')
                .replace('ı', 'i')
                .replace('ĸ', 'k')
                .replace('ŀ', 'l')
                .replace('ł', 'l')
                .replace('ß', 's')
                .replace('ŧ', 't')
                .replace("n̈", "n")
                .replace('ä', 'a')
                .replace('æ', 'a')
                .replace('ö', 'o')
                .replace('ø', 'o')
                .replace('ü', 'u');

        title = WHITESPACE.matcher(title).replaceAll("-");
        title = NONLATIN.matcher(title).replaceAll("");
        title = CONSECUTIVE_HYPHENS.matcher(title).replaceAll("-");
        title = EDGE_HYPHENS.matcher(title).replaceAll("");

        if (title.length() > 100) {
            title = title.substring(0, 100);
            title = EDGE_HYPHENS.matcher(title).replaceAll("");
        }

        // 纯中文或纯符号输入退化为确定性短哈希 slug，避免空串触发唯一约束冲突
        if (title.isEmpty()) {
            return "item-" + shortHexHash(trimmed);
        }

        return title;
    }

    private static String shortHexHash(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(10);
            for (int i = 0; i < 5; i++) {
                sb.append(String.format("%02x", digest[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(Math.abs(input.hashCode()));
        }
    }
}
