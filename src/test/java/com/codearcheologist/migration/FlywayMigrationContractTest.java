package com.codearcheologist.migration;

import com.codearcheologist.model.ChatMessage;
import com.codearcheologist.model.CodeChunkRecord;
import com.codearcheologist.model.Conversation;
import com.codearcheologist.model.IndexedRepository;
import com.codearcheologist.model.IngestionJob;
import com.codearcheologist.model.IngestionJobStatus;
import com.codearcheologist.model.IngestionJobWarning;
import com.codearcheologist.model.RepositoryFileSnapshot;
import jakarta.persistence.Column;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Table;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

class FlywayMigrationContractTest {

    private static final List<String> REQUIRED_TABLES = List.of(
            "indexed_repositories",
            "ingestion_jobs",
            "ingestion_job_warnings",
            "repository_files",
            "code_chunks",
            "code_graph_nodes",
            "code_graph_edges",
            "conversations",
            "chat_messages",
            "message_citations",
            "ai_response_cache"
    );

    private static final List<Class<?>> M1_ENTITIES = List.of(
            IndexedRepository.class,
            IngestionJob.class,
            IngestionJobWarning.class,
            RepositoryFileSnapshot.class,
            CodeChunkRecord.class,
            Conversation.class,
            ChatMessage.class
    );

    private String loadMigrationSql() throws IOException {
        ClassPathResource resource = new ClassPathResource("db/migration/V1__initial_v2_schema.sql");
        assertThat(resource.exists())
                .as("Flyway migration V1__initial_v2_schema.sql must exist on the classpath")
                .isTrue();
        return resource.getContentAsString(StandardCharsets.UTF_8);
    }

    @Test
    void definesAllRequiredTablesWithGuardedCreateStatements() throws IOException {
        String sql = loadMigrationSql();

        for (String table : REQUIRED_TABLES) {
            assertThat(sql)
                    .as("Expected guarded CREATE TABLE IF NOT EXISTS for %s", table)
                    .contains("CREATE TABLE IF NOT EXISTS " + table + " (");
        }
    }

    @Test
    void includesLegacyV1UpgradeGuardsAndRequiredIndexes() throws IOException {
        String sql = loadMigrationSql();

        assertThat(sql)
                .contains("ALTER TABLE conversations ADD COLUMN IF NOT EXISTS repository_id UUID;")
                .contains("ALTER TABLE conversations ADD COLUMN IF NOT EXISTS repository_slug VARCHAR(255);")
                .contains("ALTER TABLE conversations ADD COLUMN IF NOT EXISTS owner_id VARCHAR(128);")
                .contains("ALTER TABLE chat_messages ADD COLUMN IF NOT EXISTS mode VARCHAR(32) NOT NULL DEFAULT 'ASK';")
                .contains("ALTER TABLE chat_messages ADD COLUMN IF NOT EXISTS structured_payload JSONB;")
                .contains("ALTER TABLE chat_messages ADD COLUMN IF NOT EXISTS cache_hit BOOLEAN NOT NULL DEFAULT FALSE;")
                .contains("ON DELETE SET NULL")
                .contains("ON DELETE CASCADE")
                .contains("WHERE status IN ('QUEUED', 'FETCHING', 'PARSING', 'INDEXING')")
                .contains("ON repository_files USING GIN (search_vector)")
                .contains("ON code_chunks USING GIN (search_vector)")
                .contains("trg_code_chunks_search_vector");
    }

    @Test
    void everyM1EntityMapsToColumnsPresentInV1Migration() throws IOException {
        Map<String, Set<String>> tableColumns = parseTableColumns(loadMigrationSql());

        for (Class<?> entityClass : M1_ENTITIES) {
            Table tableAnnotation = entityClass.getAnnotation(Table.class);
            assertThat(tableAnnotation)
                    .as("%s must declare @Table", entityClass.getSimpleName())
                    .isNotNull();

            String tableName = tableAnnotation.name();
            Set<String> columnsInSql = tableColumns.get(tableName);
            assertThat(columnsInSql)
                    .as("Table %s for entity %s must exist in V1 SQL", tableName, entityClass.getSimpleName())
                    .isNotNull();

            for (Field field : entityClass.getDeclaredFields()) {
                Column column = field.getAnnotation(Column.class);
                if (column != null) {
                    String colName = column.name().isBlank() ? camelToSnake(field.getName()) : column.name();
                    assertThat(columnsInSql)
                            .as("%s.%s expects column %s.%s in V1 SQL",
                                    entityClass.getSimpleName(), field.getName(), tableName, colName)
                            .contains(colName);
                }

                JoinColumn joinColumn = field.getAnnotation(JoinColumn.class);
                if (joinColumn != null) {
                    String colName = joinColumn.name();
                    assertThat(columnsInSql)
                            .as("%s.%s expects FK column %s.%s in V1 SQL",
                                    entityClass.getSimpleName(), field.getName(), tableName, colName)
                            .contains(colName);
                }
            }
        }
    }

    @Test
    void activeIngestionStatusesMatchPartialIndexAndLegacyDefaultsStayIntact() {
        assertThat(IngestionJobStatus.ACTIVE_STATUSES)
                .containsExactlyInAnyOrder(
                        IngestionJobStatus.QUEUED,
                        IngestionJobStatus.FETCHING,
                        IngestionJobStatus.PARSING,
                        IngestionJobStatus.INDEXING
                );
        assertThat(IngestionJobStatus.QUEUED.isActive()).isTrue();
        assertThat(IngestionJobStatus.READY.isActive()).isFalse();
        assertThat(IngestionJobStatus.COMPLETED_WITH_WARNINGS.isActive()).isFalse();
        assertThat(IngestionJobStatus.FAILED.isActive()).isFalse();

        Conversation conversation = new Conversation();
        conversation.setRepositoryUrl("http://github.com/a/b.git");
        assertThat(conversation.getTitle()).isEqualTo("New chat");
        assertThat(conversation.getRepository()).isNull();
        assertThat(conversation.getRepositorySlug()).isNull();
        assertThat(conversation.getRepositoryUrl()).isEqualTo("http://github.com/a/b.git");

        ChatMessage message = new ChatMessage(conversation, "user", "Explain architecture");
        assertThat(message.getMode()).isEqualTo("ASK");
        assertThat(message.isCacheHit()).isFalse();
        assertThat(message.getStructuredPayload()).isNull();
    }

    private Map<String, Set<String>> parseTableColumns(String sql) {
        Map<String, Set<String>> result = new HashMap<>();
        Pattern tablePattern = Pattern.compile(
                "CREATE TABLE IF NOT EXISTS\\s+(\\w+)\\s*\\((.*?)\\n\\);",
                Pattern.DOTALL
        );
        Matcher matcher = tablePattern.matcher(sql);
        while (matcher.find()) {
            String tableName = matcher.group(1);
            String body = matcher.group(2);
            Set<String> columns = new HashSet<>();
            for (String rawLine : body.split("\\r?\\n")) {
                String line = rawLine.trim();
                if (line.isEmpty() || line.startsWith("--") || line.startsWith("CONSTRAINT")
                        || line.startsWith(")") || line.startsWith("'")) {
                    continue;
                }
                Matcher colMatcher = Pattern.compile("^([a-z_][a-z0-9_]*)\\s+[A-Z]").matcher(line);
                if (colMatcher.find()) {
                    columns.add(colMatcher.group(1));
                }
            }
            result.put(tableName, columns);
        }
        return result;
    }

    private String camelToSnake(String name) {
        return name.replaceAll("([a-z])([A-Z])", "$1_$2").toLowerCase();
    }
}
