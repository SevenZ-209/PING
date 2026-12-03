package com.ping.backend.repository;

import com.ping.backend.entity.UserProfile;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface UserProfileRepository
        extends JpaRepository<UserProfile, UUID>,
        UserProfileCommands {

    Optional<UserProfile> findByUsername(String canonicalUsername);

    boolean existsByUsername(String canonicalUsername);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM UserProfile p WHERE p.userId = :userId")
    Optional<UserProfile> findByIdForUpdate(@Param("userId") UUID userId);
}
