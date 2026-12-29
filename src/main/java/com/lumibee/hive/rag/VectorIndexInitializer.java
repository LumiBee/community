package com.lumibee.hive.rag;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.Conflicts;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.mapping.DenseVectorSimilarity;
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
import java.util.concurrent.locks.ReentrantLock;

/**
 * 向量索引初始化器：冷启动时在首批向量写入前同步创建完整映射（含 content.ik 与 metadata.*.ik），
 * 存量索引缺子字段时加锁执行 putMapping -> refresh -> updateByQuery 回填，避免冷启动首篇文档漏建倒排。
 */
@Component
@Log4j2
public class VectorIndexInitializer implements ApplicationRunner {

    private final ObjectProvider<VectorStore> vectorStoreProvider;
    private final String vectorIndexName;
    private final String activeEmbeddingModel;
    private final int vectorDimensions;
    private final AtomicBoolean ikConfigured = new AtomicBoolean(false);
    private final ReentrantLock initLock = new ReentrantLock();

    public VectorIndexInitializer(
            ObjectProvider<VectorStore> vectorStoreProvider,
            String vectorIndexName) {
        this(vectorStoreProvider, vectorIndexName, "qwen3.7-text-embedding", 1536);
    }

    public VectorIndexInitializer(
            ObjectProvider<VectorStore> vectorStoreProvider,
            String vectorIndexName,
            String activeEmbeddingModel) {
        this(vectorStoreProvider, vectorIndexName, activeEmbeddingModel, 1536);
    }

    @Autowired
    public VectorIndexInitializer(
            ObjectProvider<VectorStore> vectorStoreProvider,
            @Value("${spring.ai.vectorstore.elasticsearch.index-name:hivelumi_knowledge}")
            String vectorIndexName,
            @Value("${spring.ai.dashscope.embedding.options.model:qwen3.7-text-embedding}")
            String activeEmbeddingModel,
            @Value("${spring.ai.vectorstore.elasticsearch.dimensions:1536}")
            int vectorDimensions) {
        this.vectorStoreProvider = vectorStoreProvider;
        this.vectorIndexName = vectorIndexName;
        this.activeEmbeddingModel = activeEmbeddingModel;
        this.vectorDimensions = vectorDimensions;
    }

    @Override
    public void run(ApplicationArguments args) {
        ensureIkSubfieldAsync();
    }

    public void ensureIkSubfieldIfNeeded() {
        if (ikConfigured.get()) {
            return;
        }
        ensureIkSubfieldAsync();
    }

    public boolean ensureIndexAndIkReadySync() {
        if (ikConfigured.get()) {
            return true;
        }
        return ensureIkSubfieldSync();
    }

    private void ensureIkSubfieldAsync() {
        Thread.ofVirtual().name("es-ik-mapping-init").start(this::ensureIkSubfieldSync);
    }

    boolean ensureIkSubfieldSync() {
        if (ikConfigured.get()) {
            return true;
        }
        initLock.lock();
        try {
            if (ikConfigured.get()) {
                return true;
            }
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
                try {
                    createIndexWithIkMapping(client);
                    log.info("已冷启动创建向量索引 {}（含 IK 子字段与 {} 维 cosine 向量）", vectorIndexName, vectorDimensions);
                    ikConfigured.set(true);
                    return true;
                } catch (ElasticsearchException ex) {
                    if (ex.error() != null && "resource_already_exists_exception".equals(ex.error().type())) {
                        log.debug("并发创建向量索引已存在，转入存量映射检查: {}", vectorIndexName);
                    } else {
                        throw ex;
                    }
                }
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

                client.indices().refresh(r -> r.index(vectorIndexName));
                client.updateByQuery(u -> u
                        .index(vectorIndexName)
                        .conflicts(Conflicts.Proceed)
                        .refresh(true)
                        .waitForCompletion(true));
            }

            ikConfigured.set(true);
            checkEmbeddingModelConsistency(client);
            return true;
        } catch (Exception e) {
            log.debug("跳过向量索引 IK 子字段检查: {}", e.getMessage());
            return false;
        } finally {
            initLock.unlock();
        }
    }

    private void createIndexWithIkMapping(ElasticsearchClient client) throws Exception {
        client.indices().create(c -> c
                .index(vectorIndexName)
                .mappings(m -> m
                        .properties("embedding", p -> p.denseVector(dv -> dv
                                .dims(vectorDimensions)
                                .index(true)
                                .similarity(DenseVectorSimilarity.Cosine)))
                        .properties("content", p -> p.text(t -> t
                                .fields("keyword", f -> f.keyword(k -> k.ignoreAbove(256)))
                                .fields("ik", f -> f.text(ik -> ik
                                        .analyzer("ik_max_word")
                                        .searchAnalyzer("ik_smart")))))
                        .properties("metadata", p -> p.object(o -> o
                                .properties("user_id", mp -> mp.text(t -> t
                                        .fields("keyword", f -> f.keyword(k -> k.ignoreAbove(256)))))
                                .properties("doc_type", mp -> mp.text(t -> t
                                        .fields("keyword", f -> f.keyword(k -> k.ignoreAbove(256)))))
                                .properties("parent_key", mp -> mp.text(t -> t
                                        .fields("keyword", f -> f.keyword(k -> k.ignoreAbove(512)))))
                                .properties("chunk_type", mp -> mp.text(t -> t
                                        .fields("keyword", f -> f.keyword(k -> k.ignoreAbove(64)))))
                                .properties("embedding_model", mp -> mp.text(t -> t
                                        .fields("keyword", f -> f.keyword(k -> k.ignoreAbove(256)))))
                                .properties("source_filename", mp -> mp.text(t -> t
                                        .fields("keyword", f -> f.keyword(k -> k.ignoreAbove(512)))
                                        .fields("ik", f -> f.text(ik -> ik
                                                .analyzer("ik_max_word")
                                                .searchAnalyzer("ik_smart")))))
                                .properties("section_title", mp -> mp.text(t -> t
                                        .fields("keyword", f -> f.keyword(k -> k.ignoreAbove(512)))
                                        .fields("ik", f -> f.text(ik -> ik
                                                .analyzer("ik_max_word")
                                                .searchAnalyzer("ik_smart")))))))));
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
            if (countResp != null && countResp.count() > 0) {
                log.warn("检测到向量索引 {} 中存在 {} 条非当前模型({})的切片，请触发重建索引",
                        vectorIndexName, countResp.count(), activeEmbeddingModel);
            }
        } catch (Exception e) {
            log.debug("向量模型一致性检查跳过: {}", e.getMessage());
        }
    }
}
