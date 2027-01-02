
package com.codearcheologist.service;

import com.codearcheologist.support.RepositoryUrlNormalizer;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class RepositoryRetrievalService {

    private final VectorStore vectorStore;

    public RepositoryRetrievalService(VectorStore vectorStore) {
        this.vectorStore = vectorStore;
    }

    public List<Document> searchRelevantCode(String question) {
        return vectorStore.similaritySearch(
                SearchRequest.builder()
                        .query(question)
                        .topK(5)
                        .build());
    }

    public List<Document> searchRelevantCode(
            String question,
            String repositoryUrl) {
        String canonicalUrl = RepositoryUrlNormalizer
                .normalize(repositoryUrl)
                .canonicalUrl();

        return vectorStore.similaritySearch(
                SearchRequest.builder()
                        .query(question)
                        .topK(5)
                        .filterExpression(
                                new FilterExpressionBuilder()
                                        .eq("repositoryUrl", canonicalUrl)
                                        .build())
                        .build());
    }

    public boolean isRepositoryIndexed(String repositoryUrl) {
        return !searchRelevantCode(
                "repository indexing verification",
                repositoryUrl).isEmpty();
    }
}
