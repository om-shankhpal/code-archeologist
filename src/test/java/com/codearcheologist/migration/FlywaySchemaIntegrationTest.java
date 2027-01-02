package com.codearcheologist.migration;

import com.codearcheologist.model.ChatMessage;
import com.codearcheologist.model.CodeChunkRecord;
import com.codearcheologist.model.Conversation;
import com.codearcheologist.model.IndexedRepository;
import com.codearcheologist.model.IngestionJob;
import com.codearcheologist.model.IngestionJobWarning;
import com.codearcheologist.model.IngestionWarningCode;
import com.codearcheologist.model.RepositoryFileSnapshot;
import com.codearcheologist.model.RepositoryStatus;
import com.codearcheologist.model.SymbolKind;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.testcontainers.postgresql.PostgreSQLContainer;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Properties;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@Tag("integration")
class FlywaySchemaIntegrationTest {

    private static PostgreSQLContainer postgres;

    @BeforeAll
    static void startContainer() {
        postgres = new PostgreSQLContainer("postgres:16-alpine");
        postgres.start();
    }

    @AfterAll
    static void stopContainer() {
        if (postgres != null) {
            postgres.stop();
        }
    }

    @Test
    void migratesBlankDatabaseValidatesHibernateAndEnforcesCascadesAndFts() throws Exception {
        DataSource dataSource = createIsolatedDatabase("v2_blank");
        runFlyway(dataSource);
        validateHibernateSchema(dataSource);

        UUID repoId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        UUID warningId = UUID.randomUUID();
        UUID fileId = UUID.randomUUID();
        UUID chunkId = UUID.randomUUID();
        UUID fileNodeId = UUID.randomUUID();
        UUID symbolNodeId = UUID.randomUUID();
        UUID edgeId = UUID.randomUUID();
        UUID conversationId = UUID.randomUUID();
        UUID messageId = UUID.randomUUID();
        UUID citationId = UUID.randomUUID();
        String hash = "a".repeat(64);

        try (Connection conn = dataSource.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("""
                    INSERT INTO indexed_repositories
                        (id, slug, owner, name, canonical_url, default_branch, status, created_at, updated_at)
                    VALUES
                        ('%s', 'owner/repo', 'Owner', 'Repo', 'https://github.com/Owner/Repo', 'main', 'READY', now(), now())
                    """.formatted(repoId));

            stmt.executeUpdate("""
                    INSERT INTO ingestion_jobs
                        (id, repository_id, status, phase, created_at, updated_at)
                    VALUES
                        ('%s', '%s', 'INDEXING', 'EMBEDDING', now(), now())
                    """.formatted(jobId, repoId));

            stmt.executeUpdate("""
                    INSERT INTO ingestion_job_warnings
                        (id, job_id, file_path, code, message, created_at)
                    VALUES
                        ('%s', '%s', 'src/App.java', 'PARSE_FAILED', 'Synthetic warning', now())
                    """.formatted(warningId, jobId));

            stmt.executeUpdate("""
                    INSERT INTO repository_files
                        (id, repository_id, path, language, stratum, content_hash, line_count, size_bytes, content, commit_sha, updated_at)
                    VALUES
                        ('%s', '%s', 'src/main/OrderService.java', 'java', 'DOMAIN_SERVICES', '%s', 12, 240,
                         'public class OrderService { public void createOrder() {} }', 'deadbeef', now())
                    """.formatted(fileId, repoId, hash));

            stmt.executeUpdate("""
                    INSERT INTO code_chunks
                        (id, repository_id, file_id, vector_id, chunk_index, symbol_name, symbol_kind, language,
                         start_line, end_line, content_hash, token_estimate, content, created_at)
                    VALUES
                        ('%s', '%s', '%s', 'vec-1', 0, 'createOrder', 'METHOD', 'java',
                         1, 12, '%s', 20, 'public void createOrder() {}', now())
                    """.formatted(chunkId, repoId, fileId, hash));

            stmt.executeUpdate("""
                    INSERT INTO code_graph_nodes
                        (id, repository_id, file_id, node_type, qualified_name, display_name, file_path,
                         stratum, language, start_line, end_line, line_count)
                    VALUES
                        ('%s', '%s', '%s', 'FILE', 'src/main/OrderService.java', 'OrderService.java',
                         'src/main/OrderService.java', 'DOMAIN_SERVICES', 'java', 1, 12, 12)
                    """.formatted(fileNodeId, repoId, fileId));

            stmt.executeUpdate("""
                    INSERT INTO code_graph_nodes
                        (id, repository_id, file_id, parent_node_id, node_type, qualified_name, display_name, file_path,
                         stratum, language, start_line, end_line, line_count)
                    VALUES
                        ('%s', '%s', '%s', '%s', 'METHOD', 'OrderService#createOrder', 'createOrder',
                         'src/main/OrderService.java', 'DOMAIN_SERVICES', 'java', 1, 12, 12)
                    """.formatted(symbolNodeId, repoId, fileId, fileNodeId));

            stmt.executeUpdate("""
                    INSERT INTO code_graph_edges
                        (id, repository_id, source_node_id, target_node_id, edge_type, confidence)
                    VALUES
                        ('%s', '%s', '%s', '%s', 'CONTAINS', 'CONFIRMED')
                    """.formatted(edgeId, repoId, fileNodeId, symbolNodeId));

            stmt.executeUpdate("""
                    INSERT INTO conversations
                        (id, repository_id, repository_slug, repository_url, title, created_at, updated_at)
                    VALUES
                        ('%s', '%s', 'owner/repo', 'https://github.com/Owner/Repo', 'Order chat', now(), now())
                    """.formatted(conversationId, repoId));

            stmt.executeUpdate("""
                    INSERT INTO chat_messages
                        (id, conversation_id, role, mode, content, structured_payload, created_at)
                    VALUES
                        ('%s', '%s', 'assistant', 'ASK', 'Explanation', '{"steps":[]}'::jsonb, now())
                    """.formatted(messageId, conversationId));

            stmt.executeUpdate("""
                    INSERT INTO message_citations
                        (id, message_id, file_path, start_line, end_line, citation_order)
                    VALUES
                        ('%s', '%s', 'src/main/OrderService.java', 1, 12, 0)
                    """.formatted(citationId, messageId));

            stmt.executeUpdate("""
                    INSERT INTO ai_response_cache
                        (cache_key, repository_id, commit_sha, mode, response_text, created_at, last_accessed_at)
                    VALUES
                        ('%s', '%s', 'deadbeef', 'ASK', 'Cached answer', now(), now())
                    """.formatted("b".repeat(64), repoId));

            // Verify TSVECTOR FTS query on repository_files and trigger-populated code_chunks (including parent path)
            try (ResultSet rs = stmt.executeQuery(
                    "SELECT COUNT(*) FROM repository_files WHERE search_vector @@ plainto_tsquery('simple', 'OrderService')")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(1);
            }

            try (ResultSet rs = stmt.executeQuery(
                    "SELECT COUNT(*) FROM code_chunks WHERE search_vector @@ plainto_tsquery('simple', 'OrderService.java createOrder')")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(1);
            }

            // Delete repository: children cascade, conversation stays with repository_id = NULL and preserved slug/url
            stmt.executeUpdate("DELETE FROM indexed_repositories WHERE id = '%s'".formatted(repoId));

            assertTableCount(stmt, "ingestion_jobs", 0);
            assertTableCount(stmt, "ingestion_job_warnings", 0);
            assertTableCount(stmt, "repository_files", 0);
            assertTableCount(stmt, "code_chunks", 0);
            assertTableCount(stmt, "code_graph_nodes", 0);
            assertTableCount(stmt, "code_graph_edges", 0);
            assertTableCount(stmt, "ai_response_cache", 0);

            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT repository_id, repository_slug, repository_url FROM conversations WHERE id = ?")) {
                ps.setObject(1, conversationId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getObject("repository_id")).isNull();
                    assertThat(rs.getString("repository_slug")).isEqualTo("owner/repo");
                    assertThat(rs.getString("repository_url")).isEqualTo("https://github.com/Owner/Repo");
                }
            }

            assertTableCount(stmt, "chat_messages", 1);
            assertTableCount(stmt, "message_citations", 1);
        }
    }

    @Test
    void upgradesSimulatedV1DatabaseWithoutLosingLegacyRows() throws Exception {
        DataSource dataSource = createIsolatedDatabase("v1_legacy");
        UUID conversationId = UUID.randomUUID();
        UUID messageId = UUID.randomUUID();

        // Simulate exact Hibernate v1 schema (no Flyway history, non-cascading FK on chat_messages)
        try (Connection conn = dataSource.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("""
                    CREATE TABLE conversations (
                        id UUID NOT NULL PRIMARY KEY,
                        title VARCHAR(200) NOT NULL,
                        repository_url VARCHAR(500),
                        created_at TIMESTAMP(6) WITH TIME ZONE NOT NULL,
                        updated_at TIMESTAMP(6) WITH TIME ZONE NOT NULL
                    )
                    """);
            stmt.executeUpdate("""
                    CREATE TABLE chat_messages (
                        id UUID NOT NULL PRIMARY KEY,
                        conversation_id UUID NOT NULL,
                        role VARCHAR(20) NOT NULL,
                        content TEXT NOT NULL,
                        created_at TIMESTAMP(6) WITH TIME ZONE NOT NULL,
                        CONSTRAINT fk_legacy_v1_chat_messages_conv
                            FOREIGN KEY (conversation_id) REFERENCES conversations(id)
                    )
                    """);
            stmt.executeUpdate("""
                    INSERT INTO conversations (id, title, repository_url, created_at, updated_at)
                    VALUES ('%s', 'Legacy Chat', 'http://github.com/a/b.git', now(), now())
                    """.formatted(conversationId));
            stmt.executeUpdate("""
                    INSERT INTO chat_messages (id, conversation_id, role, content, created_at)
                    VALUES ('%s', '%s', 'user', 'Hello legacy v1', now())
                    """.formatted(messageId, conversationId));
        }

        runFlyway(dataSource);
        validateHibernateSchema(dataSource);

        try (Connection conn = dataSource.getConnection(); Statement stmt = conn.createStatement()) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT title, repository_id, repository_slug, repository_url FROM conversations WHERE id = ?")) {
                ps.setObject(1, conversationId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getString("title")).isEqualTo("Legacy Chat");
                    assertThat(rs.getObject("repository_id")).isNull();
                    assertThat(rs.getString("repository_slug")).isNull();
                    assertThat(rs.getString("repository_url")).isEqualTo("http://github.com/a/b.git");
                }
            }

            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT mode, cache_hit, structured_payload FROM chat_messages WHERE id = ?")) {
                ps.setObject(1, messageId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getString("mode")).isEqualTo("ASK");
                    assertThat(rs.getBoolean("cache_hit")).isFalse();
                    assertThat(rs.getString("structured_payload")).isNull();
                }
            }

            // Confirm legacy non-cascading FK was upgraded to ON DELETE CASCADE
            stmt.executeUpdate("DELETE FROM conversations WHERE id = '%s'".formatted(conversationId));
            assertTableCount(stmt, "chat_messages", 0);
        }
    }

    @Test
    void persistsEntitiesViaHibernateAndUpdatesSearchVectorOnInsertAndUpdateWithNulls() throws Exception {
        DataSource dataSource = createIsolatedDatabase("v2_jpa_roundtrip");
        runFlyway(dataSource);

        LocalContainerEntityManagerFactoryBean emfBean = createValidatedEntityManagerFactory(dataSource);
        try {
            EntityManagerFactory emf = emfBean.getObject();
            assertThat(emf).isNotNull();

            UUID repoId;
            UUID fileId;
            UUID file2Id;
            UUID chunkId;
            UUID v1ConvId;
            UUID jsonMsgId;
            UUID nullJsonMsgId;
            String hash = "c".repeat(64);

            try (EntityManager em = emf.createEntityManager()) {
                em.getTransaction().begin();

                IndexedRepository repo = new IndexedRepository(
                        "acme/widget", "Acme", "Widget", "https://github.com/Acme/Widget", "main"
                );
                repo.setStatus(RepositoryStatus.READY);
                em.persist(repo);

                IngestionJob job = new IngestionJob(repo, false);
                em.persist(job);

                IngestionJobWarning warning = new IngestionJobWarning(
                        job, "src/broken.ts", IngestionWarningCode.PARSE_FAILED, "Syntax error"
                );
                em.persist(warning);

                RepositoryFileSnapshot file = new RepositoryFileSnapshot(
                        repo, "src/main/Alpha.java", "java", "DOMAIN_SERVICES",
                        hash, 10, 180, false, "public class Alpha {}", "abc123"
                );
                em.persist(file);

                RepositoryFileSnapshot file2 = new RepositoryFileSnapshot(
                        repo, "src/main/Beta.java", "java", "DOMAIN_SERVICES",
                        hash, 8, 120, false, "public class Beta {}", "abc123"
                );
                em.persist(file2);

                CodeChunkRecord chunk = new CodeChunkRecord(
                        repo, file, "vec-null-sym", 0, null, SymbolKind.BLOCK,
                        "java", 1, 10, hash, false, 15, "int x = 1;"
                );
                em.persist(chunk);

                Conversation v1Conversation = new Conversation();
                v1Conversation.setRepositoryUrl("http://github.com/acme/widget.git");
                em.persist(v1Conversation);

                ChatMessage nullJsonMsg = new ChatMessage(v1Conversation, "user", "Explain Alpha");
                em.persist(nullJsonMsg);

                ChatMessage jsonMsg = new ChatMessage(v1Conversation, "assistant", "Flow summary");
                jsonMsg.setStructuredPayload("{\"steps\":[1,2],\"ok\":true}");
                em.persist(jsonMsg);

                em.getTransaction().commit();

                repoId = repo.getId();
                fileId = file.getId();
                file2Id = file2.getId();
                chunkId = chunk.getId();
                v1ConvId = v1Conversation.getId();
                nullJsonMsgId = nullJsonMsg.getId();
                jsonMsgId = jsonMsg.getId();
            }

            // Verify raw JDBC state: non-null tsvector on NULL symbol_name insert, raw JSONB object (not double-encoded string)
            try (Connection conn = dataSource.getConnection()) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT search_vector IS NOT NULL, search_vector::text FROM code_chunks WHERE id = ?")) {
                    ps.setObject(1, chunkId);
                    try (ResultSet rs = ps.executeQuery()) {
                        assertThat(rs.next()).isTrue();
                        assertThat(rs.getBoolean(1)).isTrue();
                        assertThat(rs.getString(2)).contains("alpha.java");
                    }
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT jsonb_typeof(structured_payload), structured_payload->>'ok' FROM chat_messages WHERE id = ?")) {
                    ps.setObject(1, jsonMsgId);
                    try (ResultSet rs = ps.executeQuery()) {
                        assertThat(rs.next()).isTrue();
                        assertThat(rs.getString(1)).isEqualTo("object");
                        assertThat(rs.getString(2)).isEqualTo("true");
                    }
                }
            }

            // Verify Hibernate reload of nullable repository, CHAR(64) hash, and JSONB payload
            try (EntityManager em = emf.createEntityManager()) {
                Conversation reloadedConv = em.find(Conversation.class, v1ConvId);
                assertThat(reloadedConv.getRepository()).isNull();
                assertThat(reloadedConv.getTitle()).isEqualTo("New chat");

                ChatMessage reloadedNullMsg = em.find(ChatMessage.class, nullJsonMsgId);
                assertThat(reloadedNullMsg.getMode()).isEqualTo("ASK");
                assertThat(reloadedNullMsg.isCacheHit()).isFalse();
                assertThat(reloadedNullMsg.getStructuredPayload()).isNull();

                ChatMessage reloadedJsonMsg = em.find(ChatMessage.class, jsonMsgId);
                assertThat(reloadedJsonMsg.getStructuredPayload())
                        .contains("\"steps\"")
                        .contains("\"ok\"");

                RepositoryFileSnapshot reloadedFile = em.find(RepositoryFileSnapshot.class, fileId);
                assertThat(reloadedFile.getContentHash()).isEqualTo(hash);
                assertThat(repoId).isNotNull();

                // Trigger UPDATE path: non-null symbol_name + content + file_id change
                em.getTransaction().begin();
                CodeChunkRecord reloadedChunk = em.find(CodeChunkRecord.class, chunkId);
                RepositoryFileSnapshot reloadedFile2 = em.find(RepositoryFileSnapshot.class, file2Id);
                reloadedChunk.setSymbolName("computeTotal");
                reloadedChunk.setContent("return totalAmount;");
                reloadedChunk.setFile(reloadedFile2);
                em.getTransaction().commit();
            }

            try (Connection conn = dataSource.getConnection();
                 PreparedStatement ps = conn.prepareStatement(
                         "SELECT search_vector IS NOT NULL, search_vector::text FROM code_chunks WHERE id = ?")) {
                ps.setObject(1, chunkId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getBoolean(1)).isTrue();
                    String tsv = rs.getString(2);
                    assertThat(tsv).contains("computetotal").contains("totalamount").contains("beta.java");
                    assertThat(tsv).doesNotContain("alpha.java");
                }
            }

            // Trigger UPDATE path: setting symbol_name back to NULL never yields a NULL tsvector
            try (EntityManager em = emf.createEntityManager()) {
                em.getTransaction().begin();
                CodeChunkRecord reloadedChunk = em.find(CodeChunkRecord.class, chunkId);
                reloadedChunk.setSymbolName(null);
                em.getTransaction().commit();
            }

            try (Connection conn = dataSource.getConnection();
                 PreparedStatement ps = conn.prepareStatement(
                         "SELECT search_vector IS NOT NULL, search_vector::text FROM code_chunks WHERE id = ?")) {
                ps.setObject(1, chunkId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getBoolean(1)).isTrue();
                    assertThat(rs.getString(2)).doesNotContain("computetotal").contains("beta.java");
                }
            }
        } finally {
            emfBean.destroy();
        }
    }

    private DataSource createIsolatedDatabase(String dbName) throws Exception {
        try (Connection adminConn = DriverManagerDataSourceFactory.create(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()).getConnection();
             Statement stmt = adminConn.createStatement()) {
            stmt.executeUpdate("DROP DATABASE IF EXISTS " + dbName);
            stmt.executeUpdate("CREATE DATABASE " + dbName);
        }
        String baseUrl = postgres.getJdbcUrl().substring(0, postgres.getJdbcUrl().lastIndexOf('/') + 1);
        return DriverManagerDataSourceFactory.create(baseUrl + dbName, postgres.getUsername(), postgres.getPassword());
    }

    private void runFlyway(DataSource dataSource) {
        Flyway.configure()
                .dataSource(dataSource)
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .locations("classpath:db/migration")
                .load()
                .migrate();
    }

    private void validateHibernateSchema(DataSource dataSource) {
        LocalContainerEntityManagerFactoryBean emfBean = createValidatedEntityManagerFactory(dataSource);
        try {
            assertThat(emfBean.getObject()).isNotNull();
        } finally {
            emfBean.destroy();
        }
    }

    private LocalContainerEntityManagerFactoryBean createValidatedEntityManagerFactory(DataSource dataSource) {
        LocalContainerEntityManagerFactoryBean emfBean = new LocalContainerEntityManagerFactoryBean();
        emfBean.setDataSource(dataSource);
        emfBean.setPackagesToScan("com.codearcheologist.model");
        emfBean.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
        Properties jpaProps = new Properties();
        jpaProps.setProperty("hibernate.hbm2ddl.auto", "validate");
        emfBean.setJpaProperties(jpaProps);
        emfBean.afterPropertiesSet();
        return emfBean;
    }

    private void assertTableCount(Statement stmt, String table, int expected) throws Exception {
        try (ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM " + table)) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).as("Expected %d rows in %s", expected, table).isEqualTo(expected);
        }
    }

    private static final class DriverManagerDataSourceFactory {
        static DataSource create(String url, String username, String password) {
            return new DriverManagerDataSource(url, username, password);
        }
    }
}
