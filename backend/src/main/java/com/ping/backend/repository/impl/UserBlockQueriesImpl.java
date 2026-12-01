package com.ping.backend.repository.impl;

import com.ping.backend.entity.UserBlock;
import com.ping.backend.repository.UserBlockQueries;
import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Path;
import jakarta.persistence.criteria.Root;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.domain.SliceImpl;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Repository
public class UserBlockQueriesImpl implements UserBlockQueries {

    private final EntityManager entityManager;

    public UserBlockQueriesImpl(EntityManager entityManager) {
        this.entityManager = entityManager;
    }

    @Override
    public boolean existsEitherDirection(UUID firstId, UUID secondId) {
        Objects.requireNonNull(firstId, "firstId is required");
        Objects.requireNonNull(secondId, "secondId is required");

        if (firstId.equals(secondId)) {
            return false;
        }

        CriteriaBuilder cb = entityManager.getCriteriaBuilder();
        CriteriaQuery<Integer> query = cb.createQuery(Integer.class);
        Root<UserBlock> block = query.from(UserBlock.class);
        Path<UUID> blockerId = block.get("id").get("blockerId");
        Path<UUID> blockedId = block.get("id").get("blockedId");

        query.select(cb.literal(1))
                .where(cb.or(
                        cb.and(
                                cb.equal(blockerId, firstId),
                                cb.equal(blockedId, secondId)
                        ),
                        cb.and(
                                cb.equal(blockerId, secondId),
                                cb.equal(blockedId, firstId)
                        )
                ));

        return entityManager.createQuery(query)
                .setMaxResults(1)
                .getSingleResultOrNull() != null;
    }

    @Override
    public Slice<UUID> findBlockedUserIds(
            UUID blockerId,
            Pageable pageable
    ) {
        Objects.requireNonNull(blockerId, "blockerId is required");
        PageWindow pageWindow = validatePageable(pageable);

        CriteriaBuilder cb = entityManager.getCriteriaBuilder();
        CriteriaQuery<UUID> query = cb.createQuery(UUID.class);
        Root<UserBlock> block = query.from(UserBlock.class);
        Path<UUID> storedBlockerId = block.get("id").get("blockerId");
        Path<UUID> blockedId = block.get("id").get("blockedId");

        query.select(blockedId)
                .where(cb.equal(storedBlockerId, blockerId))
                .orderBy(
                        cb.desc(block.get("createdAt")),
                        cb.asc(blockedId)
                );

        TypedQuery<UUID> typedQuery = entityManager.createQuery(query)
                .setFirstResult(pageWindow.offset())
                .setMaxResults(pageWindow.fetchSize());
        List<UUID> rows = typedQuery.getResultList();
        boolean hasNext = rows.size() > pageable.getPageSize();
        List<UUID> content = hasNext
                ? List.copyOf(rows.subList(0, pageable.getPageSize()))
                : rows;

        return new SliceImpl<>(content, pageable, hasNext);
    }

    private PageWindow validatePageable(Pageable pageable) {
        Objects.requireNonNull(pageable, "pageable is required");

        if (pageable.isUnpaged()) {
            throw new IllegalArgumentException("pageable must be paged");
        }
        if (pageable.getSort().isSorted()) {
            throw new IllegalArgumentException(
                    "pageable sort is not supported"
            );
        }

        long offset = pageable.getOffset();
        if (offset < 0) {
            throw new IllegalArgumentException(
                    "pageable offset must not be negative"
            );
        }
        if (offset > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(
                    "pageable offset exceeds the JPA limit"
            );
        }

        int pageSize = pageable.getPageSize();
        if (pageSize <= 0) {
            throw new IllegalArgumentException(
                    "pageable size must be positive"
            );
        }
        if (pageSize == Integer.MAX_VALUE) {
            throw new IllegalArgumentException(
                    "pageable size exceeds the JPA fetch limit"
            );
        }

        return new PageWindow(
                Math.toIntExact(offset),
                Math.addExact(pageSize, 1)
        );
    }

    private record PageWindow(int offset, int fetchSize) {
    }
}
