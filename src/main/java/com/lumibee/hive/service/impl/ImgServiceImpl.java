package com.lumibee.hive.service.impl;

import com.lumibee.hive.service.*;

import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import javax.imageio.ImageIO;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;

import com.lumibee.hive.model.User;

@Service
public class ImgServiceImpl implements ImgService {

    private static final String AVATAR_DIRECTORY = "avatars"; // 头像目录
    private static final String BG_DIRECTORY = "backgrounds"; // 背景目录
    private static final String IMG_DIRECTORY = "images"; // 文章内图片目录
    private static final String DEFAULT_AVATAR = "/img/default.jpg";

    @Autowired
    private FileStorageService fileStorageService;

    @Autowired
    private UserService userService;

    @Autowired
    private RedisClearCacheService redisClearCacheService;

    @Value("${avatar.max.size}") // 默认2MB
    private long maxAvatarSize;

    @Value("${avatar.allowed.extensions}")
    private String allowedExtensions;

    @Override
    @Transactional
    public String uploadAvatar(Long userId, MultipartFile avatarFile) throws IOException {
        checkImg(userId, avatarFile);

        User user = userService.selectById(userId);

        // 删除旧头像
        deleteUserAvatar(user);

        // 存储新头像
        String avatarUrl = fileStorageService.storeFile(avatarFile, AVATAR_DIRECTORY);

        // 更新用户头像URL
        user.setAvatarUrl(avatarUrl);
        user.setGmtModified(LocalDateTime.now());
        userService.updateById(user);

        // 自动清理相关缓存
        try {
            redisClearCacheService.clearUserArticleCaches(userId);
        } catch (Exception e) {
            System.err.println("ImgService: 清理缓存失败: " + e.getMessage());
            // 缓存清理失败不影响头像上传的成功
        }

        return avatarUrl;
    }

    @Override
    public String getAvatarUrl(Long userId) {
        if (userId == null) {
            return DEFAULT_AVATAR;
        }

        User user = userService.selectById(userId);
        if (user == null || !StringUtils.hasText(user.getAvatarUrl())) {
            return DEFAULT_AVATAR;
        }

        return user.getAvatarUrl();
    }

    @Override
    public String uploadCover(Long userId, MultipartFile coverImageFile) throws IOException {
        checkImg(userId, coverImageFile);

        User user = userService.selectById(userId);

        // 删除旧封面
        deleteBackgroundImg(user);

        // 存储新背景
        String imgUrl = fileStorageService.storeFile(coverImageFile, BG_DIRECTORY);

        // 更新背景URL
        user.setBackgroundImgUrl(imgUrl);
        user.setGmtModified(LocalDateTime.now());
        userService.updateById(user);

        // 自动清理相关缓存
        try {
            redisClearCacheService.clearUserArticleCaches(userId);
        } catch (Exception e) {
            System.err.println("ImgService: 清理缓存失败: " + e.getMessage());
            // 缓存清理失败不影响头像上传的成功
        }
        return imgUrl;
    }

    @Override
    public String uploadImg(Long userId, MultipartFile imgFile) throws IOException {
        checkImg(userId, imgFile);

        User user = userService.selectById(userId);

        // 存储图片，获取相对路径
        String relativePath = fileStorageService.storeFile(imgFile, IMG_DIRECTORY);

        // 转换为完整 URL
        String baseUrl = fileStorageService.getBaseUrl();
        String fullUrl = baseUrl + relativePath;

        return fullUrl;
    }

    public void checkImg(Long userId, MultipartFile imgFile) throws IOException {
        // 验证参数
        if (userId == null || imgFile == null || imgFile.isEmpty()) {
            throw new IllegalArgumentException("Invalid user ID or image file");
        }

        // 检查用户是否存在
        User user = userService.selectById(userId);
        if (user == null) {
            throw new IllegalArgumentException("User not found: " + userId);
        }

        // 检查文件大小
        if (imgFile.getSize() > maxAvatarSize * 2) {
            throw new IllegalArgumentException("Image file size exceeds maximum allowed size");
        }

        // 检查文件类型
        String originalFilename = StringUtils.cleanPath(Objects.requireNonNull(imgFile.getOriginalFilename()));
        String fileExtension = extractExtension(originalFilename);
        Set<String> allowedExtensionSet = Arrays.stream(allowedExtensions.split(","))
                .map(ext -> ext.trim().toLowerCase(Locale.ROOT))
                .filter(ext -> !ext.isEmpty())
                .collect(Collectors.toSet());
        if (fileExtension.isEmpty() || !allowedExtensionSet.contains(fileExtension)) {
            throw new IllegalArgumentException("Only " + allowedExtensions + " files are allowed for avatars");
        }
        if (!isValidImageContent(imgFile, fileExtension)) {
            throw new IllegalArgumentException("Invalid image file content");
        }
    }

    private boolean isValidImageContent(MultipartFile file, String ext) {
        try (InputStream is = file.getInputStream()) {
            byte[] header = new byte[12];
            int read = is.read(header);
            if (read < 4) {
                return false;
            }
            if ("webp".equals(ext)) {
                return read >= 12
                        && header[0] == 'R' && header[1] == 'I' && header[2] == 'F' && header[3] == 'F'
                        && header[8] == 'W' && header[9] == 'E' && header[10] == 'B' && header[11] == 'P';
            }
            try (InputStream imgStream = file.getInputStream();
                 javax.imageio.stream.ImageInputStream iis = ImageIO.createImageInputStream(imgStream)) {
                if (iis == null) {
                    return false;
                }
                var readers = ImageIO.getImageReaders(iis);
                if (!readers.hasNext()) {
                    return false;
                }
                var reader = readers.next();
                try {
                    reader.setInput(iis, true, true);
                    int width = reader.getWidth(0);
                    int height = reader.getHeight(0);
                    return width > 0 && height > 0 && width <= 4096 && height <= 4096;
                } finally {
                    reader.dispose();
                }
            }
        } catch (IOException e) {
            return false;
        }
    }

    private void deleteUserAvatar(User user) {
        if (user == null || !StringUtils.hasText(user.getAvatarUrl())) {
            return;
        }

        // 只删除自定义上传的头像，不删除默认头像或第三方OAuth头像
        String avatarUrl = user.getAvatarUrl();
        if (avatarUrl == null || avatarUrl.isEmpty()) {
            return;
        }

        String baseUrl = fileStorageService.getBaseUrl();
        String relativePath = null;
        if (baseUrl != null && avatarUrl.startsWith(baseUrl)) {
            relativePath = avatarUrl.substring(baseUrl.length());
        } else if (avatarUrl.startsWith("avatars/") && !avatarUrl.contains("..")) {
            relativePath = avatarUrl;
        }
        if (relativePath != null) {
            boolean deleted = fileStorageService.deleteFile(relativePath);
            if (deleted) {
                user.setAvatarUrl(null);
                user.setGmtModified(LocalDateTime.now());
                userService.updateById(user);
            }
        }
    }

    private void deleteBackgroundImg(User user) {
        if (user == null || !StringUtils.hasText(user.getBackgroundImgUrl())) {
            return;
        }

        // 只删除自定义上传的背景，不删除默认背景
        String backgroundImgUrl = user.getBackgroundImgUrl();
        if (backgroundImgUrl == null || backgroundImgUrl.isEmpty()) {
            return;
        }

        String baseUrl = fileStorageService.getBaseUrl();
        String relativePath = null;
        if (baseUrl != null && backgroundImgUrl.startsWith(baseUrl)) {
            relativePath = backgroundImgUrl.substring(baseUrl.length());
        } else if ((backgroundImgUrl.startsWith("backgrounds/") || backgroundImgUrl.startsWith("images/"))
                && !backgroundImgUrl.contains("..")) {
            relativePath = backgroundImgUrl;
        }
        if (relativePath != null) {
            boolean deleted = fileStorageService.deleteFile(relativePath);
            if (deleted) {
                user.setBackgroundImgUrl(null);
                user.setGmtModified(LocalDateTime.now());
                userService.updateById(user);
            }
        }
    }

    private String extractExtension(String filename) {
        if (filename == null || !filename.contains(".")) {
            return "";
        }
        return filename.substring(filename.lastIndexOf(".") + 1).toLowerCase(Locale.ROOT);
    }
}
