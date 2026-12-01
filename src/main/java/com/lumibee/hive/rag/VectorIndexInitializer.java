package com.lumibee.hive.rag;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import lombok.extern.log4j.Log4j2;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * 为知识库向量索引补充 IK 中文分词子字段（content.ik），
 * 在不影响现有 HNSW 向量字段的前提下提升 Elasticsearch BM25 中文词法召回精度。
 */
@Component
@Log4j2
public class VectorIndexInitializer implements ApplicationRunner {

    private final ObjectProvider<VectorStore> vectorStoreProvider;
    private final String vectorIndexName;

    public VectorIndexInitializer(
            ObjectProvider<VectorStore> vectorStoreProvider,
            @Value("${spring.ai.vectorstore.elasticsearch.index-name:knowledge_base_vector_idx}")
            String vectorIndexName) {
        this.vectorStoreProvider = vectorStoreProvider;
        this.vectorIndexName = vectorIndexName;
    }

    @Override
    public void run(ApplicationArguments args) {
        ensureIkSubfieldAsync();
    }

    private void ensureIkSubfieldAsync() {
        Thread.ofVirtual().name("es-ik-mapping-init").start(() -> {
            try {
                VectorStore vectorStore = vectorStoreProvider.getIfAvailable();
                if (vectorStore == null) {
                    return;
                }
                Optional<ElasticsearchClient> clientOpt = vectorStore.getNativeClient();
                if (clientOpt.isEmpty()) {
                    return;
                }
                ElasticsearchClient client = clientOpt.get();
                boolean exists = client.indices().exists(e -> e.index(vectorIndexName)).value();
                if (!exists) {
                    return;
                }

                var mappingResp = client.indices().getMapping(g -> g.index(vectorIndexName));
                var props = mappingResp.get(vectorIndexName) != null
                        ? mappingResp.get(vectorIndexName).mappings().properties()
                        : null;
                if (props != null && props.containsKey("content")) {
                    var contentProp = props.get("content");
                    if (contentProp.isText() && contentProp.text().fields().containsKey("ik")) {
                        return;
                    }
                }

                client.indices().putMapping(p -> p
                        .index(vectorIndexName)
                        .properties("content", prop -> prop.text(t -> t
                                .fields("keyword", f -> f.keyword(k -> k.ignoreAbove(256)))
                                .fields("ik", f -> f.text(ik -> ik
                                        .analyzer("ik_max_word")
                                        .searchAnalyzer("ik_smart"))))));
                log.info("已为向量索引 {} 注册 content.ik 中文分词子字段", vectorIndexName);
            } catch (Exception e) {
                log.debug("跳过向量索引 IK 子字段检查: {}", e.getMessage());
            }
        });
    }
}
