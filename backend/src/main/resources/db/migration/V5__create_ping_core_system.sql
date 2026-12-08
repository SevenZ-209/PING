CREATE TABLE pings (
    id UUID NOT NULL,
    creator_id UUID NOT NULL,
    title VARCHAR(80) NOT NULL,
    category VARCHAR(30) NOT NULL,
    location_text VARCHAR(100),
    note VARCHAR(200),
    audience_type VARCHAR(20) NOT NULL,
    starts_at TIMESTAMPTZ,
    expires_at TIMESTAMPTZ NOT NULL,
    max_participants INTEGER,
    status VARCHAR(20) NOT NULL,
    cancelled_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,

    CONSTRAINT pk_pings
        PRIMARY KEY (id),

    CONSTRAINT fk_pings_creator
        FOREIGN KEY (creator_id)
            REFERENCES users(id)
            ON DELETE CASCADE,

    CONSTRAINT chk_pings_title_nonblank
        CHECK (
            CHAR_LENGTH(title) BETWEEN 1 AND 80
            AND title COLLATE "C" ~ '[^[:space:]]'
        ),

    CONSTRAINT chk_pings_category
        CHECK (
            category IN (
                'COFFEE',
                'FOOD',
                'STUDY',
                'MOVIES',
                'GAMING',
                'SPORTS',
                'HANGOUT',
                'OTHER'
            )
        ),

    CONSTRAINT chk_pings_location_nonblank
        CHECK (
            location_text IS NULL
            OR (
                CHAR_LENGTH(location_text) BETWEEN 1 AND 100
                AND location_text COLLATE "C" ~ '[^[:space:]]'
            )
        ),

    CONSTRAINT chk_pings_note_nonblank
        CHECK (
            note IS NULL
            OR (
                CHAR_LENGTH(note) BETWEEN 1 AND 200
                AND note COLLATE "C" ~ '[^[:space:]]'
            )
        ),

    CONSTRAINT chk_pings_audience_type
        CHECK (
            audience_type IN (
                'ALL_FRIENDS',
                'SELECTED_FRIENDS'
            )
        ),

    CONSTRAINT chk_pings_schedule_bounds
        CHECK (
            starts_at IS NULL
            OR (
                starts_at <= expires_at
                AND starts_at >= created_at - INTERVAL '60 seconds'
            )
        ),

    CONSTRAINT chk_pings_lifetime_bounds
        CHECK (
            expires_at >= created_at + INTERVAL '15 minutes'
            AND expires_at <= created_at + INTERVAL '24 hours'
        ),

    CONSTRAINT chk_pings_max_participants
        CHECK (
            max_participants IS NULL
            OR max_participants BETWEEN 2 AND 50
        ),

    CONSTRAINT chk_pings_status
        CHECK (
            status IN (
                'ACTIVE',
                'CANCELLED'
            )
        ),

    CONSTRAINT chk_pings_cancellation_state
        CHECK (
            (
                status = 'ACTIVE'
                AND cancelled_at IS NULL
            )
            OR
            (
                status = 'CANCELLED'
                AND cancelled_at IS NOT NULL
                AND cancelled_at >= created_at
                AND cancelled_at < expires_at
                AND cancelled_at <= updated_at
            )
        ),

    CONSTRAINT chk_pings_timestamps
        CHECK (updated_at >= created_at)
);

CREATE INDEX idx_pings_active_feed
    ON pings (created_at DESC, id ASC)
    WHERE status = 'ACTIVE';

CREATE INDEX idx_pings_creator_created
    ON pings (creator_id, created_at DESC, id ASC);

CREATE INDEX idx_pings_active_expires
    ON pings (expires_at)
    WHERE status = 'ACTIVE';

CREATE TABLE ping_recipients (
    ping_id UUID NOT NULL,
    recipient_id UUID NOT NULL,
    friendship_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,

    CONSTRAINT pk_ping_recipients
        PRIMARY KEY (ping_id, recipient_id),

    CONSTRAINT fk_ping_recipients_ping
        FOREIGN KEY (ping_id)
            REFERENCES pings(id)
            ON DELETE CASCADE,

    CONSTRAINT fk_ping_recipients_recipient
        FOREIGN KEY (recipient_id)
            REFERENCES users(id)
            ON DELETE CASCADE,

    CONSTRAINT fk_ping_recipients_friendship
        FOREIGN KEY (friendship_id)
            REFERENCES friendships(id)
            ON DELETE CASCADE
);

CREATE INDEX idx_ping_recipients_recipient
    ON ping_recipients (recipient_id, ping_id);

CREATE INDEX idx_ping_recipients_friendship
    ON ping_recipients (friendship_id);

CREATE TABLE ping_participants (
    id UUID NOT NULL,
    ping_id UUID NOT NULL,
    user_id UUID NOT NULL,
    friendship_id UUID NOT NULL,
    status VARCHAR(20) NOT NULL,
    joined_at TIMESTAMPTZ NOT NULL,
    left_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_ping_participants
        PRIMARY KEY (id),

    CONSTRAINT fk_ping_participants_ping
        FOREIGN KEY (ping_id)
            REFERENCES pings(id)
            ON DELETE CASCADE,

    CONSTRAINT fk_ping_participants_user
        FOREIGN KEY (user_id)
            REFERENCES users(id)
            ON DELETE CASCADE,

    CONSTRAINT fk_ping_participants_friendship
        FOREIGN KEY (friendship_id)
            REFERENCES friendships(id)
            ON DELETE CASCADE,

    CONSTRAINT uq_ping_participants_ping_user
        UNIQUE (ping_id, user_id),

    CONSTRAINT chk_ping_participants_status
        CHECK (
            status IN (
                'JOINED',
                'LEFT'
            )
        ),

    CONSTRAINT chk_ping_participants_leave_state
        CHECK (
            (
                status = 'JOINED'
                AND left_at IS NULL
            )
            OR
            (
                status = 'LEFT'
                AND left_at IS NOT NULL
                AND left_at >= joined_at
                AND updated_at >= left_at
            )
        ),

    CONSTRAINT chk_ping_participants_timestamps
        CHECK (updated_at >= joined_at)
);

CREATE INDEX idx_ping_participants_joined
    ON ping_participants (ping_id, joined_at ASC, user_id ASC)
    WHERE status = 'JOINED';

CREATE INDEX idx_ping_participants_user
    ON ping_participants (user_id, ping_id);

CREATE INDEX idx_ping_participants_friendship
    ON ping_participants (friendship_id);
