CREATE EXTENSION IF NOT EXISTS unaccent WITH SCHEMA public;

DO $$
DECLARE
    installed_schema TEXT;
BEGIN
    SELECT namespace.nspname
    INTO installed_schema
    FROM pg_extension extension
    JOIN pg_namespace namespace
        ON namespace.oid = extension.extnamespace
    WHERE extension.extname = 'unaccent';

    IF installed_schema IS DISTINCT FROM 'public' THEN
        RAISE EXCEPTION
            'PING V4 requires extension "unaccent" in schema "public"; found schema "%"',
            COALESCE(installed_schema, '<not installed>');
    END IF;
END
$$;

CREATE TABLE user_profiles (
    user_id UUID NOT NULL,
    username VARCHAR(24) COLLATE "C" NOT NULL,
    bio VARCHAR(160),
    avatar_object_key VARCHAR(512),
    friend_list_visibility VARCHAR(20) NOT NULL DEFAULT 'PRIVATE',
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,

    CONSTRAINT pk_user_profiles
        PRIMARY KEY (user_id),

    CONSTRAINT fk_user_profiles_user
        FOREIGN KEY (user_id)
            REFERENCES users(id)
            ON DELETE CASCADE,

    CONSTRAINT uq_user_profiles_username
        UNIQUE (username),

    CONSTRAINT chk_user_profiles_username_length
        CHECK (CHAR_LENGTH(username) BETWEEN 3 AND 24),

    CONSTRAINT chk_user_profiles_username_characters
        CHECK (username COLLATE "C" ~ '^[a-z0-9._]+$'),

    CONSTRAINT chk_user_profiles_username_boundaries
        CHECK (username COLLATE "C" ~ '^[a-z0-9].*[a-z0-9]$'),

    CONSTRAINT chk_user_profiles_username_separators
        CHECK (username COLLATE "C" !~ '[._]{2}'),

    CONSTRAINT chk_user_profiles_avatar_object_key
        CHECK (
            avatar_object_key IS NULL
            OR avatar_object_key COLLATE "C" ~ '[^[:space:]]'
        ),

    CONSTRAINT chk_user_profiles_visibility
        CHECK (
            friend_list_visibility IN (
                'PRIVATE',
                'FRIENDS_ONLY',
                'PUBLIC'
            )
        ),

    CONSTRAINT chk_user_profiles_timestamps
        CHECK (updated_at >= created_at)
);

CREATE TABLE friend_requests (
    id UUID NOT NULL,
    requester_id UUID NOT NULL,
    recipient_id UUID NOT NULL,
    status VARCHAR(20) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    resolved_at TIMESTAMPTZ,

    CONSTRAINT pk_friend_requests
        PRIMARY KEY (id),

    CONSTRAINT fk_friend_requests_requester
        FOREIGN KEY (requester_id)
            REFERENCES users(id)
            ON DELETE CASCADE,

    CONSTRAINT fk_friend_requests_recipient
        FOREIGN KEY (recipient_id)
            REFERENCES users(id)
            ON DELETE CASCADE,

    CONSTRAINT chk_friend_requests_not_self
        CHECK (requester_id <> recipient_id),

    CONSTRAINT chk_friend_requests_status
        CHECK (
            status IN (
                'PENDING',
                'ACCEPTED',
                'DECLINED',
                'CANCELLED',
                'BLOCKED'
            )
        ),

    CONSTRAINT chk_friend_requests_resolution_state
        CHECK (
            (status = 'PENDING' AND resolved_at IS NULL)
            OR
            (
                status IN (
                    'ACCEPTED',
                    'DECLINED',
                    'CANCELLED',
                    'BLOCKED'
                )
                AND resolved_at IS NOT NULL
            )
        ),

    CONSTRAINT chk_friend_requests_resolution_time
        CHECK (
            resolved_at IS NULL
            OR resolved_at >= created_at
        )
);

CREATE UNIQUE INDEX uq_friend_requests_pending_pair
    ON friend_requests (
        LEAST(requester_id, recipient_id),
        GREATEST(requester_id, recipient_id)
    )
    WHERE status = 'PENDING';

CREATE INDEX idx_friend_requests_requester_id
    ON friend_requests (requester_id);

CREATE INDEX idx_friend_requests_recipient_id
    ON friend_requests (recipient_id);

CREATE INDEX idx_friend_requests_pending_incoming
    ON friend_requests (recipient_id, created_at DESC, id)
    WHERE status = 'PENDING';

CREATE INDEX idx_friend_requests_pending_outgoing
    ON friend_requests (requester_id, created_at DESC, id)
    WHERE status = 'PENDING';

CREATE INDEX idx_friend_requests_declined_cooldown
    ON friend_requests (
        requester_id,
        recipient_id,
        resolved_at DESC,
        id
    )
    WHERE status = 'DECLINED';

CREATE TABLE friendships (
    id UUID NOT NULL,
    user_low_id UUID NOT NULL,
    user_high_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    ended_at TIMESTAMPTZ,
    ended_by UUID,
    end_reason VARCHAR(20),

    CONSTRAINT pk_friendships
        PRIMARY KEY (id),

    CONSTRAINT fk_friendships_user_low
        FOREIGN KEY (user_low_id)
            REFERENCES users(id)
            ON DELETE CASCADE,

    CONSTRAINT fk_friendships_user_high
        FOREIGN KEY (user_high_id)
            REFERENCES users(id)
            ON DELETE CASCADE,

    CONSTRAINT fk_friendships_ended_by
        FOREIGN KEY (ended_by)
            REFERENCES users(id)
            ON DELETE CASCADE,

    CONSTRAINT chk_friendships_canonical_pair
        CHECK (user_low_id < user_high_id),

    CONSTRAINT chk_friendships_end_reason
        CHECK (
            end_reason IS NULL
            OR end_reason IN ('UNFRIENDED', 'BLOCKED')
        ),

    CONSTRAINT chk_friendships_end_metadata
        CHECK (
            (
                ended_at IS NULL
                AND ended_by IS NULL
                AND end_reason IS NULL
            )
            OR
            (
                ended_at IS NOT NULL
                AND ended_by IS NOT NULL
                AND end_reason IS NOT NULL
            )
        ),

    CONSTRAINT chk_friendships_ended_by_member
        CHECK (
            ended_by IS NULL
            OR ended_by IN (user_low_id, user_high_id)
        ),

    CONSTRAINT chk_friendships_end_time
        CHECK (
            ended_at IS NULL
            OR ended_at >= created_at
        )
);

CREATE UNIQUE INDEX uq_friendships_active_pair
    ON friendships (user_low_id, user_high_id)
    WHERE ended_at IS NULL;

CREATE INDEX idx_friendships_pair_history
    ON friendships (
        user_low_id,
        user_high_id,
        created_at DESC,
        id
    );

CREATE INDEX idx_friendships_user_high_id
    ON friendships (user_high_id);

CREATE INDEX idx_friendships_ended_by
    ON friendships (ended_by);

CREATE INDEX idx_friendships_active_user_high
    ON friendships (user_high_id, user_low_id)
    WHERE ended_at IS NULL;

CREATE TABLE user_blocks (
    blocker_id UUID NOT NULL,
    blocked_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,

    CONSTRAINT pk_user_blocks
        PRIMARY KEY (blocker_id, blocked_id),

    CONSTRAINT fk_user_blocks_blocker
        FOREIGN KEY (blocker_id)
            REFERENCES users(id)
            ON DELETE CASCADE,

    CONSTRAINT fk_user_blocks_blocked
        FOREIGN KEY (blocked_id)
            REFERENCES users(id)
            ON DELETE CASCADE,

    CONSTRAINT chk_user_blocks_not_self
        CHECK (blocker_id <> blocked_id)
);

CREATE INDEX idx_user_blocks_blocked_id
    ON user_blocks (blocked_id, blocker_id);
