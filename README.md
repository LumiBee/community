# LumiBee Hive

LumiBee Hive 是一个基于 **Spring Boot 3.5 + Java 21** 构建的技术博客与开发者知识社区后端，集成 L1 Caffeine + L2 Redis 二级缓存、Elasticsearch IK 全文/向量混合检索、Advanced RAG 知识库溯源问答与 ReAct 智能体能力。

## ✨ 主要特性

- **安全认证**: 基于 Spring Security、JWT 与 GitHub OAuth2（HMAC-SHA256 签名 Cookie）的无状态认证授权，支持按用户/IP 的 AI 概览缓存与限流防护。
- **高效数据持久化**: 使用 MySQL 8、MyBatis-Plus、Druid 连接池与 Flyway 数据库版本迁移（`V1`~`V13`）。
- **真二级缓存与高并发保护**: 融合 **L1 Caffeine 本地缓存 + L2 Redis 分布式缓存**，通过 Redis Pub/Sub 广播跨节点 L1 失效事件；结合请求级防御性浅拷贝、本地热点计数快照、分层随机偏移 TTL、白名单多态序列化、Redisson 分布式锁防缓存击穿与热点计数器异步落库。
- **全文检索与向量存储**: 内置 `elasticsearch-analysis-ik` 中文分词插件，支撑社区文章全文搜索与知识库文档向量检索，并在无 ES 环境下自动延迟初始化并降级至 MySQL；支持 ES-MySQL Saga 补偿写入一致性。
- **Advanced RAG 与在线消融评测**: 基于 Spring AI 对接通义千问与硅基流动重排模型，支持 PDF/DOCX/MD/TXT 解析与个人+社区公开双域联合检索、Parent-Child 父子切片（含短父切片邻接聚合）、`QueryRouter` 零延迟路由（含 `MULTI_HOP` 并行子问题拆解）、多轮上下文改写 + 自适应 CRAG 症状回退、ES IK BM25 + 向量 + 开放启发式 & Entity IDF 轻量图谱 RRF 融合、双通道 Cross-Encoder 重排、真实分数与多源分散感知 MMR 去重、基于用户/社区版本号 `O(1)` 失效的检索缓存，以及 44 题（含物联网 MQTT/CoAP/Modbus/ESP32/STM32 专题）6 策略在线消融评测与全上下文声明忠实度评估。
- **多助手智能体与物联网工程工具**: 提供按用户隔离的 Java 学习指导、支持多轮会话持久化与上下文裁剪/20s 工具超时保护的 BeeManus 智能体（集成个人/社区双域知识检索、Modbus-RTU CRC-16/0xA001 帧解码校验、MQTT 通配符/KeepAlive/CleanSession 排障诊断工具），以及文章发布/草稿、评论、收藏夹、作品集、关注/粉丝、签到及站内私信。
- **可观测性与 API 文档**: 集成 OpenAPI 3 (Swagger UI)、Spring Boot Actuator 与 Prometheus 指标采集。

## 🛠️ 技术栈

| 类别 | 技术 |
| --- | --- |
| **核心框架** | Spring Boot 3.5, Spring Framework 6 |
| **编程语言** | Java 21 |
| **数据访问** | MyBatis-Plus, Druid, Flyway |
| **数据库与缓存** | MySQL 8, Caffeine (L1), Redis + Pub/Sub (L2), Redisson |
| **搜索与向量** | Elasticsearch 8.18 (内置 `analysis-ik` 中文分词) |
| **安全认证** | Spring Security, JWT, GitHub OAuth2 |
| **AI 能力** | Spring AI, Alibaba DashScope, SiliconFlow Reranker, Advanced RAG, ReAct Agent |
| **API 与监控** | RESTful API, OpenAPI 3, Actuator, Prometheus |
| **部署与存储** | Maven, Docker Compose, 阿里云 OSS / 本地存储 |

## 🚀 快速开始

### 环境要求

- JDK 21+
- Maven 3.9+（或直接使用项目自带 `./mvnw`）
- MySQL 8.0+ / Redis 7.0+ / Elasticsearch 8.x（Docker Compose 已通过 `./elasticsearch/Dockerfile` 自动内置 IK 分词插件）

### 本地与 Docker 启动

1. **配置环境变量**
   ```bash
   cp .env.example .env
   # 编辑 .env，填入 DB_PASSWORD、JWT_SECRET、DASHSCOPE_API_KEY、SILICONFLOW_API_KEY 等配置
   ```

2. **Docker Compose 一键启动（推荐，自动构建含 IK 分词插件的 ES 镜像）**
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

## 🤝 贡献

欢迎任何形式的贡献！如果您有任何想法或问题，请随时提交 Pull Request 或创建 Issue。
