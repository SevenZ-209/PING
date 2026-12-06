package com.ping.backend.repository.impl;

import com.ping.backend.repository.UserDiscoveryQueries;
import com.ping.backend.repository.UserSearchCriteria;
import com.ping.backend.service.model.DiscoveryCandidate;
import com.ping.backend.validation.UserDiscoveryPageableValidator;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.domain.SliceImpl;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Repository
public class UserDiscoveryQueriesImpl implements UserDiscoveryQueries {

    private static final String SEARCH_SQL = """
            SELECT u.id, p.username, u.display_name, p.avatar_object_key
            FROM users u
            JOIN user_profiles p ON p.user_id = u.id
            WHERE u.id <> :viewerId
              AND u.email_verified_at IS NOT NULL
              AND NOT EXISTS (
                  SELECT 1
                  FROM user_blocks b
                  WHERE (b.blocker_id = :viewerId
                         AND b.blocked_id = u.id)
                     OR (b.blocker_id = u.id
                         AND b.blocked_id = :viewerId)
              )
              AND (
                  (
                      :usernameOnly = TRUE
                      AND p.username COLLATE "C" =
                          CAST(:canonicalUsername AS text) COLLATE "C"
                  )
                  OR
                  (
                      :usernameOnly = FALSE
                      AND (
                          (
                              :hasCanonicalUsername = TRUE
                              AND p.username COLLATE "C" =
                                  CAST(:canonicalUsername AS text) COLLATE "C"
                          )
                          OR
                          replace(
                              lower(public.unaccent(u.display_name)),
                              'đ',
                              'd'
                          ) LIKE '%' || replace(
                              replace(
                                  replace(
                                      replace(
                                          lower(public.unaccent(
                                              CAST(:displayNameTerm AS text)
                                          )),
                                          'đ',
                                          'd'
                                      ),
                                      chr(92),
                                      chr(92) || chr(92)
                                  ),
                                  '%',
                                  chr(92) || '%'
                              ),
                              '_',
                              chr(92) || '_'
                          ) || '%' ESCAPE '\\'
                      )
                  )
              )
            ORDER BY
              CASE
                  WHEN :hasCanonicalUsername = TRUE
                   AND p.username COLLATE "C" =
                       CAST(:canonicalUsername AS text) COLLATE "C"
                  THEN 0
                  ELSE 1
              END,
              p.username COLLATE "C" ASC,
              u.id ASC
            """;

    private final EntityManager entityManager;
    private final UserDiscoveryPageableValidator pageableValidator;

    public UserDiscoveryQueriesImpl(
            EntityManager entityManager,
            UserDiscoveryPageableValidator pageableValidator
    ) {
        this.entityManager = entityManager;
        this.pageableValidator = pageableValidator;
    }

    @Override
    public Slice<DiscoveryCandidate> searchCandidates(
            UUID viewerId,
            UserSearchCriteria criteria,
            Pageable pageable
    ) {
        Objects.requireNonNull(viewerId, "viewerId is required");
        Objects.requireNonNull(criteria, "criteria is required");
        pageableValidator.validate(pageable);
        if (criteria.mode() == UserSearchCriteria.Mode.EMPTY) {
            return new SliceImpl<>(List.of(), pageable, false);
        }

        int pageSize = pageable.getPageSize();
        Query query = entityManager.createNativeQuery(SEARCH_SQL)
                .setParameter("viewerId", viewerId)
                .setParameter(
                        "usernameOnly",
                        criteria.mode()
                                == UserSearchCriteria.Mode.USERNAME_ONLY
                )
                .setParameter(
                        "hasCanonicalUsername",
                        criteria.canonicalUsername() != null
                )
                .setParameter(
                        "canonicalUsername",
                        criteria.canonicalUsername()
                )
                .setParameter(
                        "displayNameTerm",
                        criteria.displayNameTerm() == null
                                ? ""
                                : criteria.displayNameTerm()
                )
                .setFirstResult((int) pageable.getOffset())
                .setMaxResults(pageSize + 1);

        @SuppressWarnings("unchecked")
        List<Object[]> rows = query.getResultList();
        boolean hasNext = rows.size() > pageSize;
        List<DiscoveryCandidate> candidates = rows.stream()
                .limit(pageSize)
                .map(this::candidate)
                .toList();
        return new SliceImpl<>(candidates, pageable, hasNext);
    }

    private DiscoveryCandidate candidate(Object[] row) {
        return new DiscoveryCandidate(
                (UUID) row[0],
                (String) row[1],
                (String) row[2],
                (String) row[3]
        );
    }

}
