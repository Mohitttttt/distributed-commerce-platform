-- Identity schema (PROJECT_SPEC.md §4.2, §9.1–§9.3). Flyway owns the schema; JPA only validates it.
-- Every persisted deadline (lockouts, token expiry, revocation) is computed with database now().

CREATE TABLE roles (
    name        VARCHAR(32) PRIMARY KEY,
    description VARCHAR(200) NOT NULL
);

INSERT INTO roles (name, description) VALUES
    ('CUSTOMER', 'Registered shopper'),
    ('ADMIN',    'Platform administrator'),
    ('SERVICE',  'Service identity; only ever carried by client-credentials tokens');

CREATE TABLE users (
    id                 UUID PRIMARY KEY,
    email              VARCHAR(254) NOT NULL,
    password_hash      VARCHAR(100) NOT NULL,
    status             VARCHAR(16)  NOT NULL CHECK (status IN ('ACTIVE', 'DISABLED')),
    failed_login_count INTEGER      NOT NULL DEFAULT 0 CHECK (failed_login_count >= 0),
    locked_until       TIMESTAMPTZ,
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT now(),
    version            BIGINT       NOT NULL DEFAULT 0,
    -- Emails are stored normalised (trimmed, lower-case) by the application.
    CONSTRAINT users_email_normalised CHECK (email = lower(btrim(email))),
    CONSTRAINT users_email_unique UNIQUE (email)
);

CREATE TABLE user_roles (
    user_id UUID        NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    role    VARCHAR(32) NOT NULL REFERENCES roles (name),
    PRIMARY KEY (user_id, role),
    -- SERVICE can never be assigned to a user (§4.2).
    CONSTRAINT user_roles_no_service CHECK (role IN ('CUSTOMER', 'ADMIN'))
);

CREATE TABLE refresh_tokens (
    id          UUID PRIMARY KEY,
    user_id     UUID        NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    family_id   UUID        NOT NULL,
    -- SHA-256 of the opaque token, hex encoded; the token itself is never stored.
    token_hash  CHAR(64)    NOT NULL UNIQUE,
    expires_at  TIMESTAMPTZ NOT NULL,
    revoked_at  TIMESTAMPTZ,
    replaced_by UUID REFERENCES refresh_tokens (id),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX refresh_tokens_family_idx ON refresh_tokens (family_id) WHERE revoked_at IS NULL;
CREATE INDEX refresh_tokens_user_idx ON refresh_tokens (user_id);

CREATE TABLE service_clients (
    client_id         VARCHAR(64) PRIMARY KEY,
    secret_hash       VARCHAR(100) NOT NULL,
    -- Space-separated, as in OAuth2 scope strings.
    allowed_scopes    VARCHAR(1000) NOT NULL,
    allowed_audiences VARCHAR(1000) NOT NULL,
    enabled           BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    version           BIGINT       NOT NULL DEFAULT 0
);

-- Append-only audit of authentication attempts (§4.2).
CREATE TABLE login_attempts (
    id          UUID PRIMARY KEY,
    user_id     UUID REFERENCES users (id) ON DELETE SET NULL,
    client_ip   VARCHAR(45) NOT NULL,
    outcome     VARCHAR(32) NOT NULL
        CHECK (outcome IN ('SUCCESS', 'BAD_CREDENTIALS', 'UNKNOWN_USER', 'LOCKED', 'DISABLED', 'THROTTLED')),
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX login_attempts_user_idx ON login_attempts (user_id, occurred_at);

CREATE FUNCTION login_attempts_append_only() RETURNS trigger
    LANGUAGE plpgsql AS
$$
BEGIN
    -- ON DELETE SET NULL from users is the one permitted change: it only detaches the user.
    IF TG_OP = 'UPDATE'
        AND NEW.user_id IS NULL AND OLD.user_id IS NOT NULL
        AND NEW.id = OLD.id AND NEW.client_ip = OLD.client_ip
        AND NEW.outcome = OLD.outcome AND NEW.occurred_at = OLD.occurred_at THEN
        RETURN NEW;
    END IF;
    RAISE EXCEPTION 'login_attempts is append-only' USING ERRCODE = 'insufficient_privilege';
END;
$$;

CREATE TRIGGER login_attempts_no_mutation
    BEFORE UPDATE OR DELETE ON login_attempts
    FOR EACH ROW EXECUTE FUNCTION login_attempts_append_only();
