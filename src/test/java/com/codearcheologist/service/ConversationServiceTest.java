package com.codearcheologist.service;

import com.codearcheologist.dto.ConversationResponse;
import com.codearcheologist.exception.ApiException;
import com.codearcheologist.exception.ErrorCode;
import com.codearcheologist.model.Conversation;
import com.codearcheologist.model.IndexedRepository;
import com.codearcheologist.repository.ChatMessageRepository;
import com.codearcheologist.repository.ConversationRepository;
import com.codearcheologist.repository.IndexedRepositoryRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ConversationServiceTest {

    @Mock
    private ConversationRepository conversationRepository;

    @Mock
    private ChatMessageRepository messageRepository;

    @Mock
    private IndexedRepositoryRepository indexedRepositoryRepository;

    private ConversationService service;

    @BeforeEach
    void setUp() {
        service = new ConversationService(
                conversationRepository,
                messageRepository,
                indexedRepositoryRepository
        );
    }

    @Test
    void deleteConversationReliesOnDatabaseCascadeWithoutDeletingMessagesSeparately() {
        UUID id = UUID.randomUUID();
        Conversation conversation = new Conversation();
        ReflectionTestUtils.setField(conversation, "id", id);

        when(conversationRepository.findById(id)).thenReturn(Optional.of(conversation));

        service.deleteConversation(id);

        verify(conversationRepository).delete(conversation);
        verifyNoInteractions(messageRepository);
    }

    @Test
    void deleteConversationThrowsConversationNotFoundWhenMissing() {
        UUID missingId = UUID.randomUUID();
        when(conversationRepository.findById(missingId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.deleteConversation(missingId))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.CONVERSATION_NOT_FOUND);
        verifyNoInteractions(messageRepository);
    }

    @Test
    void createConversationLinksIndexedRepositoryAndStoresCanonicalUrlAndSlug() {
        IndexedRepository repo = new IndexedRepository(
                "owner/repo", "Owner", "Repo", "https://github.com/Owner/Repo", "main"
        );
        ReflectionTestUtils.setField(repo, "id", UUID.randomUUID());

        when(indexedRepositoryRepository.findBySlug("owner/repo")).thenReturn(Optional.of(repo));
        when(conversationRepository.save(any(Conversation.class))).thenAnswer(inv -> {
            Conversation saved = inv.getArgument(0);
            ReflectionTestUtils.setField(saved, "id", UUID.randomUUID());
            return saved;
        });

        ConversationResponse response = service.createConversation("http://www.github.com/Owner/Repo.git/");

        ArgumentCaptor<Conversation> captor = ArgumentCaptor.forClass(Conversation.class);
        verify(conversationRepository).save(captor.capture());
        Conversation saved = captor.getValue();
        assertThat(saved.getRepository()).isSameAs(repo);
        assertThat(saved.getRepositorySlug()).isEqualTo("owner/repo");
        assertThat(saved.getRepositoryUrl()).isEqualTo("https://github.com/Owner/Repo");
        assertThat(response.repositoryUrl()).isEqualTo("https://github.com/Owner/Repo");
    }

    @Test
    void createConversationPreservesSlugWhenRepositoryNotYetIndexed() {
        when(indexedRepositoryRepository.findBySlug("owner/repo")).thenReturn(Optional.empty());
        when(conversationRepository.save(any(Conversation.class))).thenAnswer(inv -> inv.getArgument(0));

        service.createConversation("https://github.com/Owner/Repo");

        ArgumentCaptor<Conversation> captor = ArgumentCaptor.forClass(Conversation.class);
        verify(conversationRepository).save(captor.capture());
        assertThat(captor.getValue().getRepository()).isNull();
        assertThat(captor.getValue().getRepositorySlug()).isEqualTo("owner/repo");
        assertThat(captor.getValue().getRepositoryUrl()).isEqualTo("https://github.com/Owner/Repo");
    }

    @Test
    void createConversationPreservesBlankUrlWithoutRepositoryLookup() {
        when(conversationRepository.save(any(Conversation.class))).thenAnswer(inv -> inv.getArgument(0));

        ConversationResponse response = service.createConversation("");

        assertThat(response.repositoryUrl()).isEqualTo("");
        verifyNoInteractions(indexedRepositoryRepository);
    }
}
