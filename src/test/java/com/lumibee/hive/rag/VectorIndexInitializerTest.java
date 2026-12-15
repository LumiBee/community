package com.lumibee.hive.rag;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.mapping.Property;
import co.elastic.clients.elasticsearch._types.mapping.TextProperty;
import co.elastic.clients.elasticsearch._types.mapping.TypeMapping;
import co.elastic.clients.elasticsearch.core.CountResponse;
import co.elastic.clients.elasticsearch.core.UpdateByQueryResponse;
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesClient;
import co.elastic.clients.elasticsearch.indices.GetMappingResponse;
import co.elastic.clients.elasticsearch.indices.PutMappingResponse;
import co.elastic.clients.elasticsearch.indices.get_mapping.IndexMappingRecord;
import co.elastic.clients.transport.endpoints.BooleanResponse;
import org.junit.jupiter.api.Test;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;

import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class VectorIndexInitializerTest {

    @SuppressWarnings("unchecked")
    private <T> ObjectProvider<T> providerOf(T bean) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(bean);
        return provider;
    }

    @Test
    @SuppressWarnings("unchecked")
    void registersIkSubfieldAndTriggersUpdateByQueryWhenMissing() throws Exception {
        VectorStore vectorStore = mock(VectorStore.class);
        ElasticsearchClient esClient = mock(ElasticsearchClient.class);
        ElasticsearchIndicesClient indicesClient = mock(ElasticsearchIndicesClient.class);

        when(vectorStore.getNativeClient()).thenReturn(Optional.of(esClient));
        when(esClient.indices()).thenReturn(indicesClient);
        when(indicesClient.exists(any(Function.class))).thenReturn(new BooleanResponse(true));

        Property contentWithoutIk = Property.of(p -> p.text(TextProperty.of(t -> t)));
        TypeMapping mapping = TypeMapping.of(m -> m.properties("content", contentWithoutIk));
        IndexMappingRecord record = IndexMappingRecord.of(r -> r.mappings(mapping));
        GetMappingResponse getMappingResponse = mock(GetMappingResponse.class);
        when(getMappingResponse.get("hivelumi_knowledge")).thenReturn(record);
        when(indicesClient.getMapping(any(Function.class))).thenReturn(getMappingResponse);
        when(indicesClient.putMapping(any(Function.class))).thenReturn(mock(PutMappingResponse.class));
        when(esClient.updateByQuery(any(Function.class))).thenReturn(mock(UpdateByQueryResponse.class));
        CountResponse countResponse = mock(CountResponse.class);
        when(countResponse.count()).thenReturn(0L);
        when(esClient.count(any(Function.class))).thenReturn(countResponse);

        VectorIndexInitializer initializer = new VectorIndexInitializer(
                providerOf(vectorStore), "hivelumi_knowledge", "qwen3.7-text-embedding");

        assertTrue(initializer.ensureIkSubfieldSync());
        verify(indicesClient).putMapping(any(Function.class));
        verify(esClient).updateByQuery(any(Function.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void skipsPutMappingAndBackfillWhenIkSubfieldAlreadyExists() throws Exception {
        VectorStore vectorStore = mock(VectorStore.class);
        ElasticsearchClient esClient = mock(ElasticsearchClient.class);
        ElasticsearchIndicesClient indicesClient = mock(ElasticsearchIndicesClient.class);

        when(vectorStore.getNativeClient()).thenReturn(Optional.of(esClient));
        when(esClient.indices()).thenReturn(indicesClient);
        when(indicesClient.exists(any(Function.class))).thenReturn(new BooleanResponse(true));

        Property ikProp = Property.of(p -> p.text(TextProperty.of(t -> t.analyzer("ik_max_word"))));
        Property contentWithIk = Property.of(p -> p.text(TextProperty.of(t -> t.fields(Map.of("ik", ikProp)))));
        TypeMapping mapping = TypeMapping.of(m -> m.properties("content", contentWithIk));
        IndexMappingRecord record = IndexMappingRecord.of(r -> r.mappings(mapping));
        GetMappingResponse getMappingResponse = mock(GetMappingResponse.class);
        when(getMappingResponse.get("hivelumi_knowledge")).thenReturn(record);
        when(indicesClient.getMapping(any(Function.class))).thenReturn(getMappingResponse);
        CountResponse countResponse = mock(CountResponse.class);
        when(countResponse.count()).thenReturn(0L);
        when(esClient.count(any(Function.class))).thenReturn(countResponse);

        VectorIndexInitializer initializer = new VectorIndexInitializer(
                providerOf(vectorStore), "hivelumi_knowledge", "qwen3.7-text-embedding");

        assertTrue(initializer.ensureIkSubfieldSync());
        verify(indicesClient, never()).putMapping(any(Function.class));
        verify(esClient, never()).updateByQuery(any(Function.class));
    }
}
