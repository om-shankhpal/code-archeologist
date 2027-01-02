package com.codearcheologist.repository;

import com.codearcheologist.model.IndexedRepository;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface IndexedRepositoryRepository
        extends JpaRepository<IndexedRepository, UUID> {

    Optional<IndexedRepository> findBySlug(String slug);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from IndexedRepository r where r.id = :id")
    Optional<IndexedRepository> findByIdForUpdate(@Param("id") UUID id);

    /**
     * Lists repositories ordered most-recently indexed first, pushing never-indexed rows
     * ({@code last_indexed_at IS NULL}) to the end (overriding PostgreSQL's default
     * {@code NULLS FIRST} for {@code DESC}).
     */
    @Query("select r from IndexedRepository r order by r.lastIndexedAt desc nulls last, r.updatedAt desc")
    List<IndexedRepository> findAllByOrderByLastIndexedAtDesc();
}
