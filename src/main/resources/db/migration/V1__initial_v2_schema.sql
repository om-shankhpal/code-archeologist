-- Code Archeologist v2 initial schema (PostgreSQL 16/18)
-- Safe for both brand-new empty databases and upgraded v1 databases (baseline-version=0).
-- Hibernate runs with ddl-auto=validate so Flyway is the single source of truth.

-- 1. Indexed Repositories
CREATE TABLE IF NOT EXISTS indexed_repositories (
    id                UUID         PRIMARY KEY,
    slug              VARCHAR(255) NOT NULL,
    owner             VARCHAR(120) NOT NULL,
    name              VARCHAR(120) NOT NULL,
    canonical_url     VARCHAR(500) NOT NULL,
    default_branch    VARCHAR(120) NOT NULL,
    latest_commit_sha VARCHAR(64),
    status            VARCHAR(32)  NOT NULL,
    total_files       INT          NOT NULL DEFAULT 0,
    total_chunks      INT          NOT NULL DEFAULT 0,
    total_nodes       INT          NOT NULL DEFAULT 0,
    total_edges       INT          NOT NULL DEFAULT 0,
    is_truncated      BOOLEAN      NOT NULL DEFAULT FALSE,
    last_indexed_at   TIMESTAMPTZ,
    owner_id          VARCHAR(128),
    created_at        TIMESTAMPTZ  NOT NULL,
    updated_at        TIMESTAMPTZ  NOT NULL,
    CONSTRAINT uq_indexed_repositories_slug UNIQUE (slug),
    CONSTRAINT chk_indexed_repositories_status CHECK (
        status IN ('NOT_INDEXED', 'INDEXING', 'READY', 'COMPLETED_WITH_WARNINGS', 'FAILED')
    ),
    CONSTRAINT chk_indexed_repositories_counts CHECK (
        total_files >= 0 AND total_chunks >= 0 AND total_nodes >= 0 AND total_edges >= 0
    )
);

-- 2. Ingestion Jobs
CREATE TABLE IF NOT EXISTS ingestion_jobs (
    id                UUID        PRIMARY KEY,
    repository_id     UUID        NOT NULL REFERENCES indexed_repositories(id) ON DELETE CASCADE,
    target_commit_sha VARCHAR(64),
    status            VARCHAR(32) NOT NULL,
    phase             VARCHAR(48) NOT NULL,
    force_reindex     BOOLEAN     NOT NULL DEFAULT FALSE,
    files_discovered  INT         NOT NULL DEFAULT 0,
    files_processed   INT         NOT NULL DEFAULT 0,
    files_skipped     INT         NOT NULL DEFAULT 0,
    files_unchanged   INT         NOT NULL DEFAULT 0,
    chunks_total      INT         NOT NULL DEFAULT 0,
    chunks_indexed    INT         NOT NULL DEFAULT 0,
    vectors_deleted   INT         NOT NULL DEFAULT 0,
    warning_count     INT         NOT NULL DEFAULT 0,
    is_truncated      BOOLEAN     NOT NULL DEFAULT FALSE,
    error_message     TEXT,
    started_at        TIMESTAMPTZ,
    finished_at       TIMESTAMPTZ,
    created_at        TIMESTAMPTZ NOT NULL,
    updated_at        TIMESTAMPTZ NOT NULL,
    CONSTRAINT chk_ingestion_jobs_status CHECK (
        status IN ('QUEUED', 'FETCHING', 'PARSING', 'INDEXING', 'READY', 'COMPLETED_WITH_WARNINGS', 'FAILED')
    )
);

CREATE INDEX IF NOT EXISTS idx_ingestion_jobs_repo_created
    ON ingestion_jobs (repository_id, created_at DESC);

CREATE INDEX IF NOT EXISTS idx_ingestion_jobs_active_status
    ON ingestion_jobs (status, repository_id)
    WHERE status IN ('QUEUED', 'FETCHING', 'PARSING', 'INDEXING');

-- 3. Ingestion Job Warnings
CREATE TABLE IF NOT EXISTS ingestion_job_warnings (
    id         UUID          PRIMARY KEY,
    job_id     UUID          NOT NULL REFERENCES ingestion_jobs(id) ON DELETE CASCADE,
    file_path  VARCHAR(1000),
    code       VARCHAR(48)   NOT NULL,
    message    TEXT          NOT NULL,
    created_at TIMESTAMPTZ   NOT NULL,
    CONSTRAINT chk_ingestion_job_warnings_code CHECK (
        code IN ('PARSE_FAILED', 'FILE_TOO_LARGE', 'FILE_CAP_REACHED', 'EMBED_RETRY', 'BINARY_SKIPPED')
    )
);

CREATE INDEX IF NOT EXISTS idx_ingestion_job_warnings_job
    ON ingestion_job_warnings (job_id);

-- 4. Repository File Snapshots
CREATE TABLE IF NOT EXISTS repository_files (
    id            UUID          PRIMARY KEY,
    repository_id UUID          NOT NULL REFERENCES indexed_repositories(id) ON DELETE CASCADE,
    path          VARCHAR(1000) NOT NULL,
    language      VARCHAR(40)   NOT NULL,
    stratum       VARCHAR(64)   NOT NULL,
    content_hash  CHAR(64)      NOT NULL,
    line_count    INT           NOT NULL,
    size_bytes    INT           NOT NULL,
    is_test       BOOLEAN       NOT NULL DEFAULT FALSE,
    content       TEXT          NOT NULL,
    search_vector TSVECTOR GENERATED ALWAYS AS (
        setweight(to_tsvector('simple', replace(replace(coalesce(path, ''), '/', ' '), '\', ' ')), 'A') ||
        setweight(to_tsvector('simple', coalesce(content, '')), 'B')
    ) STORED,
    commit_sha    VARCHAR(64)   NOT NULL,
    updated_at    TIMESTAMPTZ   NOT NULL,
    CONSTRAINT uq_repository_files_repo_path UNIQUE (repository_id, path),
    CONSTRAINT chk_repository_files_line_count CHECK (line_count >= 0),
    CONSTRAINT chk_repository_files_size_bytes CHECK (size_bytes >= 0)
);

CREATE INDEX IF NOT EXISTS idx_repository_files_search_vector
    ON repository_files USING GIN (search_vector);

CREATE INDEX IF NOT EXISTS idx_repository_files_repo_stratum
    ON repository_files (repository_id, stratum);

-- 5. Code Chunks (linked to Pinecone vector_id)
CREATE TABLE IF NOT EXISTS code_chunks (
    id             UUID         PRIMARY KEY,
    repository_id  UUID         NOT NULL REFERENCES indexed_repositories(id) ON DELETE CASCADE,
    file_id        UUID         NOT NULL REFERENCES repository_files(id) ON DELETE CASCADE,
    vector_id      VARCHAR(128) NOT NULL,
    chunk_index    INT          NOT NULL,
    symbol_name    VARCHAR(255),
    symbol_kind    VARCHAR(40),
    language       VARCHAR(40)  NOT NULL,
    start_line     INT          NOT NULL,
    end_line       INT          NOT NULL,
    content_hash   CHAR(64)     NOT NULL,
    is_test        BOOLEAN      NOT NULL DEFAULT FALSE,
    token_estimate INT          NOT NULL,
    content        TEXT         NOT NULL,
    search_vector  TSVECTOR     NOT NULL DEFAULT ''::tsvector,
    created_at     TIMESTAMPTZ  NOT NULL,
    CONSTRAINT uq_code_chunks_vector_id UNIQUE (vector_id),
    CONSTRAINT chk_code_chunks_symbol_kind CHECK (
        symbol_kind IS NULL OR symbol_kind IN (
            'CLASS', 'INTERFACE', 'ENUM', 'RECORD', 'FUNCTION', 'METHOD', 'COMPONENT', 'BLOCK'
        )
    ),
    CONSTRAINT chk_code_chunks_chunk_index CHECK (chunk_index >= 0),
    CONSTRAINT chk_code_chunks_line_range CHECK (start_line >= 1 AND end_line >= start_line),
    CONSTRAINT chk_code_chunks_token_estimate CHECK (token_estimate >= 0)
);

CREATE INDEX IF NOT EXISTS idx_code_chunks_repo_file
    ON code_chunks (repository_id, file_id);

CREATE INDEX IF NOT EXISTS idx_code_chunks_search_vector
    ON code_chunks USING GIN (search_vector);

CREATE INDEX IF NOT EXISTS idx_code_chunks_repo_symbol
    ON code_chunks (repository_id, symbol_name);

-- Maintains weighted TSVECTOR on code_chunks across symbol_name (A), parent file path (B), and content (C).
-- Note: (repository_id, path) is the stable natural identity for repository_files.
CREATE OR REPLACE FUNCTION update_code_chunks_search_vector()
RETURNS TRIGGER AS $$
DECLARE
    v_file_path TEXT;
BEGIN
    SELECT rf.path INTO v_file_path
    FROM repository_files rf
    WHERE rf.id = NEW.file_id;

    NEW.search_vector :=
        setweight(to_tsvector('simple', coalesce(NEW.symbol_name, '')), 'A') ||
        setweight(to_tsvector('simple', replace(replace(coalesce(v_file_path, ''), '/', ' '), '\', ' ')), 'B') ||
        setweight(to_tsvector('simple', coalesce(NEW.content, '')), 'C');
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_code_chunks_search_vector ON code_chunks;
CREATE TRIGGER trg_code_chunks_search_vector
    BEFORE INSERT OR UPDATE OF file_id, symbol_name, content
    ON code_chunks
    FOR EACH ROW
    EXECUTE FUNCTION update_code_chunks_search_vector();

-- 6. Code Graph Nodes
CREATE TABLE IF NOT EXISTS code_graph_nodes (
    id             UUID          PRIMARY KEY,
    repository_id  UUID          NOT NULL REFERENCES indexed_repositories(id) ON DELETE CASCADE,
    file_id        UUID          NOT NULL REFERENCES repository_files(id) ON DELETE CASCADE,
    parent_node_id UUID          REFERENCES code_graph_nodes(id) ON DELETE CASCADE,
    node_type      VARCHAR(32)   NOT NULL,
    qualified_name VARCHAR(600)  NOT NULL,
    display_name   VARCHAR(255)  NOT NULL,
    file_path      VARCHAR(1000) NOT NULL,
    stratum        VARCHAR(64)   NOT NULL,
    language       VARCHAR(40)   NOT NULL,
    start_line     INT           NOT NULL,
    end_line       INT           NOT NULL,
    line_count     INT           NOT NULL,
    is_test        BOOLEAN       NOT NULL DEFAULT FALSE,
    is_entry_point BOOLEAN       NOT NULL DEFAULT FALSE,
    fan_in         INT           NOT NULL DEFAULT 0,
    fan_out        INT           NOT NULL DEFAULT 0,
    metadata_json  JSONB         NOT NULL DEFAULT '{}'::jsonb,
    CONSTRAINT uq_code_graph_nodes_repo_qname UNIQUE (repository_id, qualified_name),
    CONSTRAINT chk_code_graph_nodes_node_type CHECK (
        node_type IN ('FILE', 'CLASS', 'INTERFACE', 'ENUM', 'RECORD', 'FUNCTION', 'METHOD', 'COMPONENT')
    )
);

CREATE INDEX IF NOT EXISTS idx_code_graph_nodes_repo_type
    ON code_graph_nodes (repository_id, node_type);

CREATE INDEX IF NOT EXISTS idx_code_graph_nodes_repo_file
    ON code_graph_nodes (repository_id, file_id);

CREATE INDEX IF NOT EXISTS idx_code_graph_nodes_repo_stratum
    ON code_graph_nodes (repository_id, stratum);

-- 7. Code Graph Edges
CREATE TABLE IF NOT EXISTS code_graph_edges (
    id              UUID         PRIMARY KEY,
    repository_id   UUID         NOT NULL REFERENCES indexed_repositories(id) ON DELETE CASCADE,
    source_node_id  UUID         NOT NULL REFERENCES code_graph_nodes(id) ON DELETE CASCADE,
    target_node_id  UUID         NOT NULL REFERENCES code_graph_nodes(id) ON DELETE CASCADE,
    edge_type       VARCHAR(32)  NOT NULL,
    confidence      VARCHAR(16)  NOT NULL,
    evidence_line   INT,
    evidence_detail VARCHAR(255),
    CONSTRAINT uq_code_graph_edges_unique UNIQUE (repository_id, source_node_id, target_node_id, edge_type),
    CONSTRAINT chk_code_graph_edges_type CHECK (
        edge_type IN ('IMPORTS', 'CALLS', 'EXTENDS', 'IMPLEMENTS', 'CONTAINS', 'REFERENCES')
    ),
    CONSTRAINT chk_code_graph_edges_confidence CHECK (
        confidence IN ('CONFIRMED', 'INFERRED')
    )
);

CREATE INDEX IF NOT EXISTS idx_code_graph_edges_repo_source
    ON code_graph_edges (repository_id, source_node_id);

CREATE INDEX IF NOT EXISTS idx_code_graph_edges_repo_target
    ON code_graph_edges (repository_id, target_node_id);

-- 8. Conversations (evolved cleanly from v1; nullable repository_id preserves legacy & deleted-repo history)
CREATE TABLE IF NOT EXISTS conversations (
    id              UUID         PRIMARY KEY,
    repository_id   UUID,
    repository_slug VARCHAR(255),
    repository_url  VARCHAR(500),
    title           VARCHAR(200) NOT NULL DEFAULT 'New chat',
    owner_id        VARCHAR(128),
    created_at      TIMESTAMPTZ  NOT NULL,
    updated_at      TIMESTAMPTZ  NOT NULL
);

ALTER TABLE conversations ADD COLUMN IF NOT EXISTS repository_id UUID;
ALTER TABLE conversations ADD COLUMN IF NOT EXISTS repository_slug VARCHAR(255);
ALTER TABLE conversations ADD COLUMN IF NOT EXISTS owner_id VARCHAR(128);
ALTER TABLE conversations ALTER COLUMN title SET DEFAULT 'New chat';

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1
        FROM pg_constraint
        WHERE conname = 'fk_conversations_repository'
          AND conrelid = 'conversations'::regclass
    ) THEN
        ALTER TABLE conversations
            ADD CONSTRAINT fk_conversations_repository
            FOREIGN KEY (repository_id) REFERENCES indexed_repositories(id) ON DELETE SET NULL;
    END IF;
END $$;

CREATE INDEX IF NOT EXISTS idx_conversations_updated_at
    ON conversations (updated_at DESC);

CREATE INDEX IF NOT EXISTS idx_conversations_repository_id
    ON conversations (repository_id);

-- 9. Chat Messages (evolved cleanly from v1)
CREATE TABLE IF NOT EXISTS chat_messages (
    id                 UUID        PRIMARY KEY,
    conversation_id    UUID        NOT NULL,
    role               VARCHAR(20) NOT NULL,
    mode               VARCHAR(32) NOT NULL DEFAULT 'ASK',
    content            TEXT        NOT NULL,
    structured_payload JSONB,
    cache_hit          BOOLEAN     NOT NULL DEFAULT FALSE,
    created_at         TIMESTAMPTZ NOT NULL
);

ALTER TABLE chat_messages ADD COLUMN IF NOT EXISTS mode VARCHAR(32) NOT NULL DEFAULT 'ASK';
ALTER TABLE chat_messages ADD COLUMN IF NOT EXISTS structured_payload JSONB;
ALTER TABLE chat_messages ADD COLUMN IF NOT EXISTS cache_hit BOOLEAN NOT NULL DEFAULT FALSE;

-- Replace any non-cascading v1 Hibernate FK on chat_messages(conversation_id) with ON DELETE CASCADE
DO $$
DECLARE
    v_fk_name TEXT;
    v_has_cascade BOOLEAN := FALSE;
BEGIN
    FOR v_fk_name IN
        SELECT c.conname
        FROM pg_constraint c
        JOIN pg_attribute a
          ON a.attrelid = c.conrelid AND a.attnum = ANY(c.conkey)
        WHERE c.contype = 'f'
          AND c.conrelid = 'chat_messages'::regclass
          AND c.confrelid = 'conversations'::regclass
          AND a.attname = 'conversation_id'
          AND array_length(c.conkey, 1) = 1
          AND c.confdeltype <> 'c'
    LOOP
        EXECUTE format('ALTER TABLE chat_messages DROP CONSTRAINT %I', v_fk_name);
    END LOOP;

    SELECT EXISTS (
        SELECT 1
        FROM pg_constraint c
        JOIN pg_attribute a
          ON a.attrelid = c.conrelid AND a.attnum = ANY(c.conkey)
        WHERE c.contype = 'f'
          AND c.conrelid = 'chat_messages'::regclass
          AND c.confrelid = 'conversations'::regclass
          AND a.attname = 'conversation_id'
          AND array_length(c.conkey, 1) = 1
          AND c.confdeltype = 'c'
    ) INTO v_has_cascade;

    IF NOT v_has_cascade THEN
        ALTER TABLE chat_messages
            ADD CONSTRAINT fk_chat_messages_conversation
            FOREIGN KEY (conversation_id) REFERENCES conversations(id) ON DELETE CASCADE;
    END IF;

    IF NOT EXISTS (
        SELECT 1
        FROM pg_constraint
        WHERE conname = 'chk_chat_messages_role'
          AND conrelid = 'chat_messages'::regclass
    ) THEN
        ALTER TABLE chat_messages
            ADD CONSTRAINT chk_chat_messages_role
            CHECK (role IN ('user', 'assistant'));
    END IF;

    IF NOT EXISTS (
        SELECT 1
        FROM pg_constraint
        WHERE conname = 'chk_chat_messages_mode'
          AND conrelid = 'chat_messages'::regclass
    ) THEN
        ALTER TABLE chat_messages
            ADD CONSTRAINT chk_chat_messages_mode
            CHECK (mode IN ('ASK', 'ARCHITECTURE', 'FLOW', 'BLAST_RADIUS', 'HEALTH'));
    END IF;
END $$;

CREATE INDEX IF NOT EXISTS idx_chat_messages_conversation_created
    ON chat_messages (conversation_id, created_at ASC);

-- 10. Message Citations
CREATE TABLE IF NOT EXISTS message_citations (
    id              UUID             PRIMARY KEY,
    message_id      UUID             NOT NULL REFERENCES chat_messages(id) ON DELETE CASCADE,
    file_path       VARCHAR(1000)    NOT NULL,
    symbol_name     VARCHAR(255),
    start_line      INT,
    end_line        INT,
    excerpt         TEXT,
    relevance_score DOUBLE PRECISION,
    citation_order  INT              NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_message_citations_message_order
    ON message_citations (message_id, citation_order);

-- 11. AI Response Cache
CREATE TABLE IF NOT EXISTS ai_response_cache (
    cache_key          CHAR(64)    PRIMARY KEY,
    repository_id      UUID        NOT NULL REFERENCES indexed_repositories(id) ON DELETE CASCADE,
    commit_sha         VARCHAR(64) NOT NULL,
    mode               VARCHAR(32) NOT NULL,
    response_text      TEXT        NOT NULL,
    structured_payload JSONB,
    citations_json     JSONB       NOT NULL DEFAULT '[]'::jsonb,
    created_at         TIMESTAMPTZ NOT NULL,
    last_accessed_at   TIMESTAMPTZ NOT NULL,
    CONSTRAINT chk_ai_response_cache_mode CHECK (
        mode IN ('ASK', 'ARCHITECTURE', 'FLOW', 'BLAST_RADIUS', 'HEALTH')
    )
);

CREATE INDEX IF NOT EXISTS idx_ai_response_cache_repo_commit
    ON ai_response_cache (repository_id, commit_sha);
