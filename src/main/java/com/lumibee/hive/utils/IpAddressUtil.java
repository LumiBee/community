package com.lumibee.hive.utils;

import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.log4j.Log4j2;
import org.springframework.util.StringUtils;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 客户端 IP 解析工具。仅当直连来源命中可信代理网段时才解析 X-Forwarded-For。
 */
@Log4j2
public class IpAddressUtil {

    private static final String UNKNOWN = "unknown";
    private static final String LOCALHOST_IPV4 = "127.0.0.1";
    private static final String LOCALHOST_IPV6 = "0:0:0:0:0:0:0:1";
    private static final Pattern IPV4_PATTERN = Pattern.compile(
            "^(25[0-5]|2[0-4]\\d|1\\d{2}|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d{2}|[1-9]?\\d)){3}$");
    private static final Pattern IPV6_CHARS = Pattern.compile("^[0-9a-fA-F:]+$");

    private static final List<String> TRUSTED_PROXY_CIDRS = List.of(
            "127.0.0.1/32",
            "::1/128",
            "10.0.0.0/8",
            "172.16.0.0/12",
            "192.168.0.0/16"
    );

    public static String getClientIpAddress(HttpServletRequest request) {
        if (request == null) {
            return UNKNOWN;
        }

        String remoteAddr = normalizeIp(request.getRemoteAddr());
        if (!StringUtils.hasText(remoteAddr)) {
            return UNKNOWN;
        }

        if (isTrustedProxy(remoteAddr)) {
            String xff = request.getHeader("X-Forwarded-For");
            if (StringUtils.hasText(xff)) {
                String[] parts = xff.split(",");
                // 从右向左跳过可信代理，取最右侧首个合法非代理客户端 IP，避免伪造最左侧头值
                for (int i = parts.length - 1; i >= 0; i--) {
                    String candidate = normalizeIp(parts[i]);
                    if (isValidIpFormat(candidate) && !isTrustedProxy(candidate)) {
                        return candidate;
                    }
                }
            }
            String xRealIp = normalizeIp(request.getHeader("X-Real-IP"));
            if (isValidIpFormat(xRealIp)) {
                return xRealIp;
            }
        }

        return remoteAddr;
    }

    private static String normalizeIp(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        String ip = raw.trim();
        if (LOCALHOST_IPV6.equals(ip)) {
            return LOCALHOST_IPV4;
        }
        return ip;
    }

    private static boolean isValidIpFormat(String ip) {
        if (!StringUtils.hasText(ip) || UNKNOWN.equalsIgnoreCase(ip) || ip.length() > 45) {
            return false;
        }
        if (IPV4_PATTERN.matcher(ip).matches()) {
            return true;
        }
        if (ip.contains(":") && IPV6_CHARS.matcher(ip).matches()) {
            try {
                InetAddress.getByName(ip);
                return true;
            } catch (Exception ignored) {
                return false;
            }
        }
        return false;
    }

    private static boolean isTrustedProxy(String ip) {
        if (!isValidIpFormat(ip)) {
            return false;
        }
        try {
            byte[] addrBytes = InetAddress.getByName(ip).getAddress();
            for (String cidr : TRUSTED_PROXY_CIDRS) {
                if (matchesCidr(addrBytes, cidr)) {
                    return true;
                }
            }
        } catch (Exception ignored) {
            return false;
        }
        return false;
    }

    private static boolean matchesCidr(byte[] addrBytes, String cidr) {
        try {
            String[] split = cidr.split("/");
            byte[] netBytes = InetAddress.getByName(split[0]).getAddress();
            int prefixLen = Integer.parseInt(split[1]);
            if (addrBytes.length != netBytes.length) {
                return false;
            }
            int fullBytes = prefixLen / 8;
            int remainingBits = prefixLen % 8;
            for (int i = 0; i < fullBytes; i++) {
                if (addrBytes[i] != netBytes[i]) {
                    return false;
                }
            }
            if (remainingBits > 0) {
                int mask = (0xFF << (8 - remainingBits)) & 0xFF;
                return (addrBytes[fullBytes] & mask) == (netBytes[fullBytes] & mask);
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static String hashIpAddress(String ip) {
        if (!StringUtils.hasText(ip) || UNKNOWN.equalsIgnoreCase(ip)) {
            return UNKNOWN;
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(ip.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hash).substring(0, 16);
        } catch (Exception e) {
            log.error("Failed to hash IP address", e);
            return UNKNOWN;
        }
    }
}
