package com.codearcheologist.service;

import com.codearcheologist.dto.RepositoryDetailResponse;
import com.codearcheologist.dto.RepositoryStatusResponse;
import com.codearcheologist.dto.RepositorySummary;
import com.codearcheologist.exception.ApiException;
import com.codearcheologist.exception.ErrorCode;
import com.codearcheologist.model.IndexedRepository;
import com.codearcheologist.model.IngestionJob;
import com.codearcheologist.model.IngestionJobStatus;
import com.codearcheologist.model.RepositoryStatus;
import com.codearcheologist.repository.CodeChunkRecordRepository;
import com.codearcheologist.repository.IndexedRepositoryRepository;
import com.codearcheologist.repository.IngestionJobRepository;
import com.codearcheologist.vector.CodeVectorIndex;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.jpa.repository.Query;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Method;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RepositoryManagementServiceTest {

    @Mock
    private IndexedRepositoryRepository repositoryRepository;

    @Mock
    private IngestionJobRepository jobRepository;

    @Mock
    private CodeChunkRecordRepository chunkRepository;

    @Mock
    private CodeVectorIndex vectorIndex;

    private RepositoryManagementService service;

    @BeforeEach
    void setUp() {
        PlatformTransactionManager txManager = new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) {
            }

            @Override
            public void rollback(TransactionStatus status) {
            }
        };
        service = new RepositoryManagementService(
                repositoryRepository,
                jobRepository,
                chunkRepository,
                vectorIndex,
                new TransactionTemplate(txManager)
        );
    }

    @Test
    void repositoryListQueryUsesNullsLastSoNeverIndexedReposDoNotFloatFirst() throws Exception {
        Method method = IndexedRepositoryRepository.class.getMethod("findAllByOrderByLastIndexedAtDesc");
        Query query = method.getAnnotation(Query.class);

        assertThat(query).isNotNull();
        assertThat(query.value().toLowerCase()).contains("order by r.lastindexedat desc nulls last");
    }

    @Test
    void listRepositoriesMapsOrderedSummaries() {
        IndexedRepository newer = repo(UUID.randomUUID(), "owner/newer", "Owner", "newer",
                RepositoryStatus.READY, "sha-new", Instant.parse("2027-01-02T10:00:00Z"));
        IndexedRepository neverIndexed = repo(UUID.randomUUID(), "owner/pending", "Owner", "pending",
                RepositoryStatus.INDEXING, null, null);

        when(repositoryRepository.findAllByOrderByLastIndexedAtDesc())
                .thenReturn(List.of(newer, neverIndexed));

        List<RepositorySummary> result = service.listRepositories();

        assertThat(result).hasSize(2);
        assertThat(result.get(0).slug()).isEqualTo("owner/newer");
        assertThat(result.get(0).status()).isEqualTo(RepositoryStatus.READY);
        assertThat(result.get(1).slug()).isEqualTo("owner/pending");
        assertThat(result.get(1).lastIndexedAt()).isNull();
        verifyNoInteractions(vectorIndex);
    }

    @Test
    void getRepositoryStatusReturnsUnindexedWithoutTouchingVectorIndexWhenMissing() {
        when(repositoryRepository.findBySlug("owner/repo")).thenReturn(Optional.empty());

        RepositoryStatusResponse status =
                service.getRepositoryStatus("http://www.github.com/Owner/Repo.git/");

        assertThat(status.repositoryUrl()).isEqualTo("https://github.com/Owner/Repo");
        assertThat(status.indexed()).isFalse();
        assertThat(status.repository()).isNull();
        assertThat(status.activeJob()).isNull();
        verifyNoInteractions(vectorIndex, jobRepository);
    }

    @Test
    void getRepositoryStatusMapsIndexedStatesAndActiveJobFromPostgresOnly() {
        UUID repoId = UUID.randomUUID();
        IndexedRepository readyRepo = repo(repoId, "owner/repo", "Owner", "Repo",
                RepositoryStatus.READY, "abc1234", Instant.parse("2027-01-02T10:00:00Z"));
        when(repositoryRepository.findBySlug("owner/repo")).thenReturn(Optional.of(readyRepo));
        when(jobRepository.findFirstByRepositoryIdAndStatusInOrderByCreatedAtDesc(
                repoId, IngestionJobStatus.ACTIVE_STATUSES)).thenReturn(Optional.empty());

        RepositoryStatusResponse ready = service.getRepositoryStatus("https://github.com/Owner/Repo");
        assertThat(ready.indexed()).isTrue();
        assertThat(ready.repository().id()).isEqualTo(repoId);
        assertThat(ready.activeJob()).isNull();

        readyRepo.setStatus(RepositoryStatus.COMPLETED_WITH_WARNINGS);
        assertThat(service.getRepositoryStatus("https://github.com/Owner/Repo").indexed()).isTrue();

        // Re-indexing an already-indexed repo stays indexed=true and exposes activeJob
        readyRepo.setStatus(RepositoryStatus.INDEXING);
        IngestionJob activeJob = new IngestionJob(readyRepo, true);
        ReflectionTestUtils.setField(activeJob, "id", UUID.randomUUID());
        activeJob.setStatus(IngestionJobStatus.PARSING);
        activeJob.setPhase("CHUNKING");
        when(jobRepository.findFirstByRepositoryIdAndStatusInOrderByCreatedAtDesc(
                repoId, IngestionJobStatus.ACTIVE_STATUSES)).thenReturn(Optional.of(activeJob));

        RepositoryStatusResponse reindexing = service.getRepositoryStatus("https://github.com/Owner/Repo");
        assertThat(reindexing.indexed()).isTrue();
        assertThat(reindexing.activeJob()).isNotNull();
        assertThat(reindexing.activeJob().status()).isEqualTo(IngestionJobStatus.PARSING);

        // First-time indexing (no prior commit/timestamp) is indexed=false
        IndexedRepository firstTime = repo(repoId, "owner/repo", "Owner", "Repo",
                RepositoryStatus.INDEXING, null, null);
        when(repositoryRepository.findBySlug("owner/repo")).thenReturn(Optional.of(firstTime));
        assertThat(service.getRepositoryStatus("https://github.com/Owner/Repo").indexed()).isFalse();

        // Failed or NOT_INDEXED without prior completion is indexed=false
        firstTime.setStatus(RepositoryStatus.FAILED);
        assertThat(service.getRepositoryStatus("https://github.com/Owner/Repo").indexed()).isFalse();

        firstTime.setStatus(RepositoryStatus.NOT_INDEXED);
        assertThat(service.getRepositoryStatus("https://github.com/Owner/Repo").indexed()).isFalse();

        verifyNoInteractions(vectorIndex);
    }

    @Test
    void getRepositoryStatusRejectsInvalidUrlWithoutQueryingDatabaseOrVectors() {
        assertThatThrownBy(() -> service.getRepositoryStatus("https://gitlab.com/owner/repo"))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.INVALID_REPOSITORY_URL);
        verifyNoInteractions(repositoryRepository, jobRepository, vectorIndex);
    }

    @Test
    void getRepositoryReturnsDetailWithEmptyStrataPlaceholderOr404() {
        UUID repoId = UUID.randomUUID();
        IndexedRepository repo = repo(repoId, "owner/repo", "Owner", "Repo",
                RepositoryStatus.READY, "abc1234", Instant.parse("2027-01-02T10:00:00Z"));
        when(repositoryRepository.findById(repoId)).thenReturn(Optional.of(repo));

        RepositoryDetailResponse detail = service.getRepository(repoId);
        assertThat(detail.id()).isEqualTo(repoId);
        assertThat(detail.slug()).isEqualTo("owner/repo");
        assertThat(detail.strata()).isEmpty();

        UUID missingId = UUID.randomUUID();
        when(repositoryRepository.findById(missingId)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.getRepository(missingId))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.REPOSITORY_NOT_FOUND);
    }

    @Test
    void deleteRepositoryDeletesVectorsStrictlyBeforeDeletingDatabaseRow() {
        UUID repoId = UUID.randomUUID();
        IndexedRepository repo = repo(repoId, "owner/repo", "Owner", "Repo",
                RepositoryStatus.READY, "abc1234", Instant.now());

        when(repositoryRepository.findById(repoId)).thenReturn(Optional.of(repo));
        when(repositoryRepository.findByIdForUpdate(repoId)).thenReturn(Optional.of(repo));
        when(jobRepository.findFirstByRepositoryIdAndStatusInOrderByCreatedAtDesc(
                repoId, IngestionJobStatus.ACTIVE_STATUSES)).thenReturn(Optional.empty());
        when(chunkRepository.findVectorIdsByRepositoryId(repoId))
                .thenReturn(Arrays.asList("vec-1", "vec-2", "vec-1", "  ", null));

        service.deleteRepository(repoId);

        InOrder order = inOrder(vectorIndex, repositoryRepository);
        order.verify(vectorIndex).deleteByIds(List.of("vec-1", "vec-2"));
        order.verify(repositoryRepository).findByIdForUpdate(repoId);
        order.verify(repositoryRepository).delete(repo);
    }

    @Test
    void deleteRepositorySkipsVectorStoreWhenNoVectorIdsExist() {
        UUID repoId = UUID.randomUUID();
        IndexedRepository repo = repo(repoId, "owner/repo", "Owner", "Repo",
                RepositoryStatus.FAILED, null, null);

        when(repositoryRepository.findById(repoId)).thenReturn(Optional.of(repo));
        when(repositoryRepository.findByIdForUpdate(repoId)).thenReturn(Optional.of(repo));
        when(jobRepository.findFirstByRepositoryIdAndStatusInOrderByCreatedAtDesc(
                repoId, IngestionJobStatus.ACTIVE_STATUSES)).thenReturn(Optional.empty());
        when(chunkRepository.findVectorIdsByRepositoryId(repoId)).thenReturn(List.of());

        service.deleteRepository(repoId);

        verifyNoInteractions(vectorIndex);
        verify(repositoryRepository).delete(repo);
    }

    @Test
    void deleteRepositoryReturns404WhenMissing() {
        UUID missingId = UUID.randomUUID();
        when(repositoryRepository.findById(missingId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.deleteRepository(missingId))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.REPOSITORY_NOT_FOUND);
        verifyNoInteractions(vectorIndex, chunkRepository);
    }

    @Test
    void deleteRepositoryReturns409WhenActiveJobExistsBeforeVectorCleanup() {
        UUID repoId = UUID.randomUUID();
        IndexedRepository repo = repo(repoId, "owner/repo", "Owner", "Repo",
                RepositoryStatus.INDEXING, null, null);
        IngestionJob activeJob = new IngestionJob(repo, false);
        activeJob.setStatus(IngestionJobStatus.FETCHING);

        when(repositoryRepository.findById(repoId)).thenReturn(Optional.of(repo));
        when(jobRepository.findFirstByRepositoryIdAndStatusInOrderByCreatedAtDesc(
                repoId, IngestionJobStatus.ACTIVE_STATUSES)).thenReturn(Optional.of(activeJob));

        assertThatThrownBy(() -> service.deleteRepository(repoId))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.CONFLICT);
        verifyNoInteractions(vectorIndex, chunkRepository);
        verify(repositoryRepository, never()).delete(repo);
    }

    @Test
    void deleteRepositoryKeepsDatabaseRowWhenVectorCleanupFails() {
        UUID repoId = UUID.randomUUID();
        IndexedRepository repo = repo(repoId, "owner/repo", "Owner", "Repo",
                RepositoryStatus.READY, "abc1234", Instant.now());

        when(repositoryRepository.findById(repoId)).thenReturn(Optional.of(repo));
        when(jobRepository.findFirstByRepositoryIdAndStatusInOrderByCreatedAtDesc(
                repoId, IngestionJobStatus.ACTIVE_STATUSES)).thenReturn(Optional.empty());
        when(chunkRepository.findVectorIdsByRepositoryId(repoId)).thenReturn(List.of("vec-1"));
        doThrow(new RuntimeException("Pinecone unavailable"))
                .when(vectorIndex).deleteByIds(List.of("vec-1"));

        assertThatThrownBy(() -> service.deleteRepository(repoId))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.VECTOR_STORE_ERROR);
        verify(repositoryRepository, never()).delete(repo);
    }

    @Test
    void deleteRepositoryAbortsWith409IfActiveJobAppearsDuringVectorCleanup() {
        UUID repoId = UUID.randomUUID();
        IndexedRepository repo = repo(repoId, "owner/repo", "Owner", "Repo",
                RepositoryStatus.READY, "abc1234", Instant.now());
        IngestionJob racingJob = new IngestionJob(repo, false);
        racingJob.setStatus(IngestionJobStatus.QUEUED);

        when(repositoryRepository.findById(repoId)).thenReturn(Optional.of(repo));
        when(repositoryRepository.findByIdForUpdate(repoId)).thenReturn(Optional.of(repo));
        when(chunkRepository.findVectorIdsByRepositoryId(repoId)).thenReturn(List.of("vec-1"));
        when(jobRepository.findFirstByRepositoryIdAndStatusInOrderByCreatedAtDesc(
                repoId, IngestionJobStatus.ACTIVE_STATUSES))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(racingJob));

        assertThatThrownBy(() -> service.deleteRepository(repoId))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.CONFLICT);
        verify(repositoryRepository, never()).delete(repo);
    }

    private static IndexedRepository repo(
            UUID id,
            String slug,
            String owner,
            String name,
            RepositoryStatus status,
            String commitSha,
            Instant lastIndexedAt
    ) {
        IndexedRepository repo = new IndexedRepository(
                slug, owner, name, "https://github.com/" + owner + "/" + name, "main"
        );
        ReflectionTestUtils.setField(repo, "id", id);
        repo.setStatus(status);
        repo.setLatestCommitSha(commitSha);
        repo.setLastIndexedAt(lastIndexedAt);
        return repo;
    }
}
