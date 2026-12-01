# LumiBee Hive

LumiBee Hive 是一个基于 **Spring Boot 3.5 + Java 21** 构建的技术博客与开发者知识社区后端，集成多级缓存、Elasticsearch 全文/向量检索、RAG 知识库问答与 ReAct 智能体能力。

## ✨ 主要特性

- **安全认证**: 基于 Spring Security、JWT 与 GitHub OAuth2 的无状态认证授权。
- **高效数据持久化**: 使用 MySQL 8、MyBatis-Plus、Druid 连接池与 Flyway 数据库版本迁移。
- **多级缓存与高并发保护**: 融合 Caffeine 本地缓存、Redis 分布式缓存与 Redisson 分布式锁，支持缓存击穿保护、热点预热及计数器异步落库。
- **全文检索与向量存储**: 集成 Elasticsearch，同时支撑社区文章全文搜索与知识库文档向量检索。
- **AI Agent 与 RAG 问答**: 基于 Spring AI 接入阿里云通义千问（DashScope），实现 PDF 知识库向量化、查询重写、SSE 流式问答及多步 ReAct 智能体（BeeManus）。
- **站内私信与社区互动**: 支持文章发布/草稿、评论、收藏夹、作品集、关注/粉丝、每日签到及用户间站内私信。
- **可观测性与 API 文档**: 集成 OpenAPI 3 (Swagger UI)、Spring Boot Actuator 与 Prometheus 指标采集。

## 🛠️ 技术栈

| 类别 | 技术 |
| --- | --- |
| **核心框架** | Spring Boot 3.5, Spring Framework 6 |
| **编程语言** | Java 21 |
| **数据访问** | MyBatis-Plus, Druid, Flyway |
| **数据库与缓存** | MySQL 8, Redis, Caffeine, Redisson |
| **搜索与向量** | Elasticsearch |
| **安全认证** | Spring Security, JWT, GitHub OAuth2 |
| **AI 能力** | Spring AI, Alibaba DashScope, RAG, ReAct Agent |
| **API 与监控** | RESTful API, OpenAPI 3, Actuator, Prometheus |
| **部署与存储** | Maven, Docker Compose, 阿里云 OSS / 本地存储 |

## 🚀 快速开始

### 环境要求

- JDK 21+
- Maven 3.9+（或直接使用项目自带 `./mvnw`）
- MySQL 8.0+ / Redis 7.0+ / Elasticsearch 8.x

### 本地与 Docker 启动

1. **配置环境变量**
   ```bash
   cp .env.example .env
   # 编辑 .env，填入 DB_PASSWORD、JWT_SECRET、DASHSCOPE_API_KEY 等本地配置
   ```

2. **Docker Compose 一键启动（推荐）**
   ```bash
   cp docker-compose.example.yml docker-compose.yml
   docker compose up -d --build
   ```

3. **本地 Maven 运行**
   ```bash
   ./mvnw spring-boot:run
   ```

应用启动后，API 服务运行在 `http://localhost:8090/api`。

## 📄 API 文档

应用启动后，您可以访问交互式的 API 文档（由 Swagger UI 提供）：

[http://localhost:8090/swagger-ui.html](http://localhost:8090/swagger-ui.html)

## 🩺 系统监控

项目集成了 Spring Boot Actuator 来提供丰富的监控端点。

- **监控端点基础路径**: `/actuator`
- **健康检查**: `http://localhost:8090/actuator/health`
- **Prometheus 指标**: `http://localhost:8090/actuator/prometheus`

## ⚙️ 配置

应用程序的主要配置文件是 `src/main/resources/application.yml`。项目默认使用 `dev` 环境配置。

为了安全起见，在生产环境中，强烈建议通过**环境变量**或外部配置文件来覆盖敏感信息（如数据库密码、API密钥、JWT密钥）。

**示例 (通过环境变量覆盖数据库密码):**
```bash
export SPRING_DATASOURCE_PASSWORD="your_production_password"
mvn spring-boot:run
```

## 🤝 贡献

欢迎任何形式的贡献！如果您有任何想法或问题，请随时提交 Pull Request 或创建 Issue。
