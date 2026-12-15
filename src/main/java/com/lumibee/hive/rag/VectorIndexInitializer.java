package com.lumibee.hive.rag;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.Conflicts;
import lombok.extern.log4j.Log4j2;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 为知识库向量索引补充 IK 中文分词子字段（content.ik），
 * 在不影响现有 HNSW 向量字段的前提下提升 Elasticsearch BM25 中文词法召回精度。
 * 同时支持启动时检查与首次冷启动建索引后的按需补调。
 */
@Component
@Log4j2
public class VectorIndexInitializer implements ApplicationRunner {

    private final ObjectProvider<VectorStore> vectorStoreProvider;
    private final String vectorIndexName;
    private final String activeEmbeddingModel;
    private final AtomicBoolean ikConfigured = new AtomicBoolean(false);

    public VectorIndexInitializer(
            ObjectProvider<VectorStore> vectorStoreProvider,
            String vectorIndexName) {
        this(vectorStoreProvider, vectorIndexName, "qwen3.7-text-embedding");
    }

    @Autowired
    public VectorIndexInitializer(
            ObjectProvider<VectorStore> vectorStoreProvider,
            @Value("${spring.ai.vectorstore.elasticsearch.index-name:hivelumi_knowledge}")
            String vectorIndexName,
            @Value("${spring.ai.dashscope.embedding.options.model:qwen3.7-text-embedding}")
            String activeEmbeddingModel) {
        this.vectorStoreProvider = vectorStoreProvider;
        this.vectorIndexName = vectorIndexName;
        this.activeEmbeddingModel = activeEmbeddingModel;
    }

    @Override
    public void run(ApplicationArguments args) {
        ensureIkSubfieldAsync();
    }

    /**
     * 供首次向量写入后触发：若启动时索引尚未创建，在首次建索引后补齐 content.ik 子字段。
     */
    public void ensureIkSubfieldIfNeeded() {
        if (ikConfigured.get()) {
            return;
        }
        ensureIkSubfieldAsync();
    }

    private void ensureIkSubfieldAsync() {
        Thread.ofVirtual().name("es-ik-mapping-init").start(this::ensureIkSubfieldSync);
    }

    boolean ensureIkSubfieldSync() {
        if (ikConfigured.get()) {
            return true;
        }
        try {
            VectorStore vectorStore = vectorStoreProvider.getIfAvailable();
            if (vectorStore == null) {
                return false;
            }
            Optional<ElasticsearchClient> clientOpt = vectorStore.getNativeClient();
            if (clientOpt.isEmpty()) {
                return false;
            }
            ElasticsearchClient client = clientOpt.get();
            boolean exists = client.indices().exists(e -> e.index(vectorIndexName)).value();
            if (!exists) {
                return false;
            }

            var mappingResp = client.indices().getMapping(g -> g.index(vectorIndexName));
            var props = mappingResp.get(vectorIndexName) != null
                    ? mappingResp.get(vectorIndexName).mappings().properties()
                    : null;
            boolean hasIkSubfield = false;
            if (props != null && props.containsKey("content")) {
                var contentProp = props.get("content");
                if (contentProp.isText() && contentProp.text().fields().containsKey("ik")) {
                    hasIkSubfield = true;
                }
            }

            if (!hasIkSubfield) {
                client.indices().putMapping(p -> p
                        .index(vectorIndexName)
                        .properties("content", prop -> prop.text(t -> t
                                .fields("keyword", f -> f.keyword(k -> k.ignoreAbove(256)))
                                .fields("ik", f -> f.text(ik -> ik
                                        .analyzer("ik_max_word")
                                        .searchAnalyzer("ik_smart"))))));
                log.info("已为向量索引 {} 注册 content.ik 中文分词子字段", vectorIndexName);

                // 动态新增子字段不会自动重索引已有文档，需立即触发回填以保证冷启动首篇文档可被 IK BM25 命中
                try {
                    client.updateByQuery(u -> u
                            .index(vectorIndexName)
                            .conflicts(Conflicts.Proceed)
                            .refresh(true));
                } catch (Exception backfillEx) {
                    log.debug("回填既有切片 content.ik 索引跳过: {}", backfillEx.getMessage());
                }
            }

            ikConfigured.set(true);
            checkEmbeddingModelConsistency(client);
            return true;
        } catch (Exception e) {
            log.debug("跳过向量索引 IK 子字段检查: {}", e.getMessage());
            return false;
        }
    }

    private void checkEmbeddingModelConsistency(ElasticsearchClient client) {
        if (activeEmbeddingModel == null || activeEmbeddingModel.isBlank()) {
            return;
        }
        try {
            var countResp = client.count(c -> c
                    .index(vectorIndexName)
                    .query(q -> q.bool(b -> b
                            .must(m -> m.exists(e -> e.field("metadata.embedding_model")))
                            .mustNot(mn -> mn.term(t -> t
                                    .field("metadata.embedding_model.keyword")
                                    .value(activeEmbeddingModel))))));
            if (countResp.count() > 0) {
                log.warn("检测到向量索引 {} 中存在 {} 条非当前 Embedding 模型 ({}) 生成的切片，建议触发全量重索引以保障向量空间一致性",
                        vectorIndexName, countResp.count(), activeEmbeddingModel);
            }
        } catch (Exception e) {
            log.debug("跳过 Embedding 模型一致性检查: {}", e.getMessage());
        }
    }
}
