package com.codearcheologist.controller;

import com.codearcheologist.dto.ConversationResponse;
import com.codearcheologist.exception.ApiException;
import com.codearcheologist.exception.ErrorCode;
import com.codearcheologist.exception.WebErrorAdvice;
import com.codearcheologist.service.CodeFlowAnalysisService;
import com.codearcheologist.service.CodeQuestionService;
import com.codearcheologist.service.ConversationService;
import com.codearcheologist.service.RepositoryArchitectureService;
import com.codearcheologist.service.RepositoryIndexingService;
import com.codearcheologist.service.RepositoryRetrievalService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.converter.PineconeFilterExpressionConverter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest({
        RepositoryController.class,
        RepositoryStatusController.class,
        RepositoryArchitectureController.class,
        CodeFlowAnalysisController.class,
        CodeQuestionController.class,
        ConversationController.class
})
@Import(WebErrorAdvice.class)
@ActiveProfiles("test")
class RepositoryUrlValidationWebTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private RepositoryIndexingService indexingService;

    @MockitoBean
    private RepositoryRetrievalService retrievalService;

    @MockitoBean
    private RepositoryArchitectureService architectureService;

    @MockitoBean
    private CodeFlowAnalysisService flowAnalysisService;

    @MockitoBean
    private CodeQuestionService questionService;

    @MockitoBean
    private ConversationService conversationService;

    @Test
    void normalizesValidVariantAcrossExistingEndpoints() throws Exception {
        String variant = "http://www.github.com/Owner/Repo.git/";
        String canonical = "https://github.com/Owner/Repo";

        when(indexingService.indexRepository(canonical))
                .thenReturn(new RepositoryIndexingService.IndexingResult(5, 12));
        mockMvc.perform(post("/api/repositories/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repositoryUrl\":\"" + variant + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalFiles").value(5))
                .andExpect(jsonPath("$.totalChunks").value(12));
        verify(indexingService).indexRepository(canonical);

        when(retrievalService.isRepositoryIndexed(canonical)).thenReturn(true);
        mockMvc.perform(get("/api/repositories/status").param("repositoryUrl", variant))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.repositoryUrl").value(canonical))
                .andExpect(jsonPath("$.indexed").value(true));
        verify(retrievalService).isRepositoryIndexed(canonical);

        when(architectureService.analyzeArchitecture(canonical)).thenReturn("# Architecture");
        mockMvc.perform(post("/api/repositories/architecture")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repositoryUrl\":\"" + variant + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.architecture").value("# Architecture"));
        verify(architectureService).analyzeArchitecture(canonical);

        when(flowAnalysisService.analyzeCodeFlow(canonical, "trace login")).thenReturn("# Flow");
        mockMvc.perform(post("/api/repositories/flow")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repositoryUrl\":\"" + variant + "\",\"flowDescription\":\"trace login\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.flowAnalysis").value("# Flow"));
        verify(flowAnalysisService).analyzeCodeFlow(canonical, "trace login");

        when(questionService.askQuestion(canonical, "how does auth work?"))
                .thenReturn(new CodeQuestionService.CodeAnswer("It uses JWT.", List.of("Auth.java")));
        mockMvc.perform(post("/api/repositories/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repositoryUrl\":\"" + variant + "\",\"question\":\"how does auth work?\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.answer").value("It uses JWT."));
        verify(questionService).askQuestion(canonical, "how does auth work?");
    }

    @Test
    void rejectsInvalidUrlsWithStandardInvalidRepositoryUrlEnvelope() throws Exception {
        mockMvc.perform(post("/api/repositories/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repositoryUrl\":\"https://gitlab.com/owner/repo\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REPOSITORY_URL"))
                .andExpect(jsonPath("$.fieldErrors.repositoryUrl").isNotEmpty());

        mockMvc.perform(get("/api/repositories/status")
                        .param("repositoryUrl", "https://github.com/owner/repo/tree/main"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REPOSITORY_URL"))
                .andExpect(jsonPath("$.fieldErrors.repositoryUrl").isNotEmpty());

        mockMvc.perform(post("/api/repositories/flow")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repositoryUrl\":\"https://github.com/owner/repo' OR '1'='1\",\"flowDescription\":\"trace\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REPOSITORY_URL"))
                .andExpect(jsonPath("$.fieldErrors.repositoryUrl").isNotEmpty());

        mockMvc.perform(post("/api/repositories/ask")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repositoryUrl\":\"https://github.com/owner\",\"question\":\"hi\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REPOSITORY_URL"))
                .andExpect(jsonPath("$.fieldErrors.repositoryUrl").isNotEmpty());

        verifyNoInteractions(indexingService, retrievalService, flowAnalysisService, questionService);
    }

    @Test
    void conversationCreatePreservesBlankUrlAndNormalizesNonBlankUrl() throws Exception {
        UUID id = UUID.randomUUID();
        Instant now = Instant.now();

        when(conversationService.createConversation(""))
                .thenReturn(new ConversationResponse(id, "New chat", "", now, now, List.of()));
        mockMvc.perform(post("/api/conversations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repositoryUrl\":\"\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.repositoryUrl").value(""));

        String canonical = "https://github.com/Owner/Repo";
        when(conversationService.createConversation(canonical))
                .thenReturn(new ConversationResponse(id, "New chat", canonical, now, now, List.of()));
        mockMvc.perform(post("/api/conversations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repositoryUrl\":\"http://www.github.com/Owner/Repo.git/\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.repositoryUrl").value(canonical));

        mockMvc.perform(post("/api/conversations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repositoryUrl\":\"https://evil.com/owner/repo\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REPOSITORY_URL"));
    }

    @Test
    void retrievalServiceUsesStructuredFilterAndRejectsInjection() {
        VectorStore vectorStore = mock(VectorStore.class);
        RepositoryRetrievalService service = new RepositoryRetrievalService(vectorStore);

        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());

        service.searchRelevantCode("where is main?", "http://www.github.com/Owner/Repo.git/");

        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(vectorStore).similaritySearch(captor.capture());
        String filter = new PineconeFilterExpressionConverter()
                .convertExpression(captor.getValue().getFilterExpression());
        assertThat(filter).isEqualTo("{\"repositoryUrl\": {\"$eq\": \"https://github.com/Owner/Repo\"}}");

        assertThatThrownBy(() -> service.searchRelevantCode("q", "https://github.com/owner/repo' OR '1'='1"))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.INVALID_REPOSITORY_URL);
    }
}
