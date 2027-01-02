package com.codearcheologist.repository;

import com.codearcheologist.model.IndexedRepository;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface IndexedRepositoryRepository
        extends JpaRepository<IndexedRepository, UUID> {

    Optional<IndexedRepository> findBySlug(String slug);

    List<IndexedRepository> findAllByOrderByLastIndexedAtDesc();
}
