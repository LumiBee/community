package com.lumibee.hive.config;

import okhttp3.*;
import okhttp3.logging.HttpLoggingInterceptor;
import org.jetbrains.annotations.NotNull;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

@Configuration
public class OkHttpConfig {

    @Value("${deepseek.api.key:}")
    private String deepseekApiKey;

    private ConnectionPool connectionPool;
    private Cache httpCache;

    @jakarta.annotation.PreDestroy
    public void shutdown() {
        if (connectionPool != null) {
            connectionPool.evictAll();
        }
        if (httpCache != null) {
            try {
                httpCache.close();
            } catch (IOException ignored) {
            }
        }
    }

    @Bean
    public OkHttpClient okHttpClient() {
        this.connectionPool = new ConnectionPool(10, 2, TimeUnit.MINUTES);

        HttpLoggingInterceptor loggingInterceptor = new HttpLoggingInterceptor();
        loggingInterceptor.setLevel(HttpLoggingInterceptor.Level.BASIC);

        File cacheDir = new File(System.getProperty("java.io.tmpdir"), "okhttp_cache");
        this.httpCache = new Cache(cacheDir, 10 * 1024 * 1024);

        return new OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .connectionPool(connectionPool)
                .cache(httpCache)
                .addInterceptor(loggingInterceptor)
                .addInterceptor(new RetryInterceptor(2))
                .addInterceptor(new AuthInterceptor(deepseekApiKey))
                .addNetworkInterceptor(new CacheControlInterceptor())
                .addInterceptor(chain -> chain.proceed(chain.request().newBuilder()
                        .addHeader("User-Agent", "Hive-Blog-System/1.0")
                        .build()))
                .protocols(Arrays.asList(Protocol.HTTP_1_1, Protocol.HTTP_2))
                .retryOnConnectionFailure(true)
                .build();
    }


    // 重试拦截器
    public class RetryInterceptor implements Interceptor {
        private final int maxRetries;

        public RetryInterceptor(int maxRetries) {
            this.maxRetries = maxRetries;
        }

        @NotNull
        @Override
        public Response intercept(@NotNull Chain chain) throws IOException {
            Request request = chain.request();
            // 仅对幂等方法自动重试，避免计费 POST 被重复提交
            if (!"GET".equalsIgnoreCase(request.method()) && !"HEAD".equalsIgnoreCase(request.method())) {
                return chain.proceed(request);
            }
            Response response = null;
            IOException exception = null;

            for (int retry = 0; retry <= maxRetries; retry++) {
                try {
                    // 如果之前有响应，关闭它以释放资源
                    if (response != null) {
                        response.close();
                    }
                    // 发送请求
                    response = chain.proceed(request);
                    // 检查响应是否成功
                    if (response.isSuccessful() || response.code() < 500) {
                        return response;
                    }
                    if (retry < maxRetries) {
                        response.close();
                        response = null;
                    } else {
                        return response;
                    }
                } catch (IOException e) {
                    exception = e;
                    if (retry == maxRetries) {
                        throw e;
                    }
                }

                try {
                    Thread.sleep((long) (Math.pow(2, retry) * 1000)); // 指数退避
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt(); // 恢复中断状态
                    throw new IOException("Interrupted while waiting to retry", e);
                }
            }

            if (response != null) {
                return response;
            }
            throw exception != null ? exception : new IOException("Request failed after retries");
        }
    }

    // 缓存控制拦截器：尊重上游响应头，避免为动态 API 响应强加公共缓存
    public class CacheControlInterceptor implements Interceptor {

        @NotNull
        @Override
        public Response intercept(@NotNull Chain chain) throws IOException {
            Request request = chain.request();
            Response response = chain.proceed(request);

            String upstreamCache = response.header("Cache-Control");
            if (upstreamCache == null || upstreamCache.isBlank()) {
                return response.newBuilder()
                        .header("Cache-Control", "no-store")
                        .build();
            }

            return response;
        }
    }

    public class AuthInterceptor implements Interceptor {
        private final String apiKey;

        public AuthInterceptor(String apiKey) {
            this.apiKey = apiKey;
        }

        @NotNull
        @Override
        public Response intercept(@NotNull Chain chain) throws IOException {
            Request original = chain.request();

            String host = original.url().host().toLowerCase();
            if ("deepseek.com".equals(host) || host.endsWith(".deepseek.com")) {
                Request.Builder builder = original.newBuilder()
                        .header("Authorization", "Bearer " + apiKey)
                        .header("Content-Type", "application/json");

                return chain.proceed(builder.build());
            }
            return chain.proceed(original);
        }
    }
}
