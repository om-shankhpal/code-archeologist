package com.codearcheologist.controller;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(HealthController.class)
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "spring.ai.vectorstore.pinecone.api-key=secret-pinecone-key",
        "spring.ai.vectorstore.pinecone.index-name=code-archeologist-vectors",
        "spring.ai.google.genai.api-key=secret-gemini-key",
        "spring.ai.google.genai.chat.model=gemini-3.6-flash",
        "github.token=secret-github-token"
})
class HealthControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private DataSource dataSource;

    @Test
    void returnsOkWithComponentReadinessWithoutLeakingSecrets() throws Exception {
        Connection connection = mock(Connection.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.isValid(2)).thenReturn(true);

        mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.components.postgres.status").value("UP"))
                .andExpect(jsonPath("$.components.pinecone.status").value("CONFIGURED"))
                .andExpect(jsonPath("$.components.pinecone.indexName").value("code-archeologist-vectors"))
                .andExpect(jsonPath("$.components.gemini.status").value("CONFIGURED"))
                .andExpect(jsonPath("$.components.gemini.chatModel").value("gemini-3.6-flash"))
                .andExpect(jsonPath("$.components.github.authenticated").value(true))
                .andExpect(content().string(not(containsString("secret-pinecone-key"))))
                .andExpect(content().string(not(containsString("secret-gemini-key"))))
                .andExpect(content().string(not(containsString("secret-github-token"))));

        verify(connection).close();
    }

    @Test
    void returns503WhenPostgresValidationReturnsFalse() throws Exception {
        Connection connection = mock(Connection.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.isValid(2)).thenReturn(false);

        mockMvc.perform(get("/api/health"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value("DOWN"))
                .andExpect(jsonPath("$.components.postgres.status").value("DOWN"));

        verify(connection).close();
    }

    @Test
    void returns503WithoutLeakingSqlDetailsWhenPostgresThrows() throws Exception {
        when(dataSource.getConnection())
                .thenThrow(new SQLException("FATAL: password authentication failed for user secret_user"));

        mockMvc.perform(get("/api/health"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value("DOWN"))
                .andExpect(jsonPath("$.components.postgres.status").value("DOWN"))
                .andExpect(content().string(not(containsString("secret_user"))))
                .andExpect(content().string(not(containsString("SQLException"))));
    }

    @Test
    void reportsMissingConfigWhenKeysAreBlank() throws Exception {
        @SuppressWarnings("unchecked")
        org.springframework.beans.factory.ObjectProvider<DataSource> provider =
                mock(org.springframework.beans.factory.ObjectProvider.class);
        Connection connection = mock(Connection.class);
        DataSource localDs = mock(DataSource.class);
        when(provider.getIfAvailable()).thenReturn(localDs);
        when(localDs.getConnection()).thenReturn(connection);
        when(connection.isValid(2)).thenReturn(true);

        HealthController controller = new HealthController(provider, "", " ", "   ", "gemini-3.6-flash", "");
        var response = controller.health();

        org.assertj.core.api.Assertions.assertThat(response.getStatusCode().value()).isEqualTo(200);
        org.assertj.core.api.Assertions.assertThat(response.getBody()).isNotNull();
        org.assertj.core.api.Assertions.assertThat(response.getBody().components().pinecone().status())
                .isEqualTo("MISSING_CONFIG");
        org.assertj.core.api.Assertions.assertThat(response.getBody().components().pinecone().indexName())
                .isNull();
        org.assertj.core.api.Assertions.assertThat(response.getBody().components().gemini().status())
                .isEqualTo("MISSING_CONFIG");
        org.assertj.core.api.Assertions.assertThat(response.getBody().components().github().authenticated())
                .isFalse();
    }

    @Test
    void returnsNotFoundForRemovedLegacyTestEndpoints() throws Exception {
        mockMvc.perform(get("/api/test/gemini"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
        mockMvc.perform(get("/api/test/embedding"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
        mockMvc.perform(get("/api/test/pinecone"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
    }
}
