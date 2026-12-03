-- user-service schema.
-- Audit columns: created_by / updated_at / updated_by are filled by Spring Data auditing
-- (Keycloak user id for HTTP requests, 'system' for background work).

CREATE TABLE user_profiles (
    id           UUID PRIMARY KEY,
    keycloak_id  VARCHAR(64)  NOT NULL UNIQUE,
    email        VARCHAR(254) NOT NULL,
    full_name    VARCHAR(100) NOT NULL,
    phone        VARCHAR(20),
    role         VARCHAR(20)  NOT NULL,
    workplace_id UUID,
    version      BIGINT       NOT NULL,
    created_at   TIMESTAMPTZ  NOT NULL,
    created_by   VARCHAR(64)  NOT NULL,
    updated_at   TIMESTAMPTZ  NOT NULL,
    updated_by   VARCHAR(64)  NOT NULL
);

CREATE INDEX idx_user_profiles_workplace ON user_profiles (workplace_id) WHERE workplace_id IS NOT NULL;

-- "Exactly one default address" is enforced by the domain (UserProfile).
CREATE TABLE addresses (
    id          UUID PRIMARY KEY,
    profile_id  UUID         NOT NULL REFERENCES user_profiles (id) ON DELETE CASCADE,
    label       VARCHAR(40)  NOT NULL,
    street      VARCHAR(120) NOT NULL,
    postal_code VARCHAR(10)  NOT NULL,
    city        VARCHAR(60)  NOT NULL,
    lat         DOUBLE PRECISION,
    lng         DOUBLE PRECISION,
    is_default  BOOLEAN      NOT NULL,
    position    INT          NOT NULL,
    created_at  TIMESTAMPTZ  NOT NULL,
    created_by  VARCHAR(64)  NOT NULL,
    updated_at  TIMESTAMPTZ  NOT NULL,
    updated_by  VARCHAR(64)  NOT NULL
);

CREATE INDEX idx_addresses_profile ON addresses (profile_id);
