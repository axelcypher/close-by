-- A database as the first version of the backend left it. It stands for the installations
-- that have to survive the next update: never adapt it to a changed schema.
CREATE TABLE persons (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    display_name TEXT,
    is_admin INTEGER NOT NULL DEFAULT 0,
    avatar BLOB,
    avatar_type TEXT,
    avatar_version INTEGER,
    created_at INTEGER NOT NULL
);
CREATE TABLE devices (
    id TEXT PRIMARY KEY,
    kind TEXT NOT NULL,
    name TEXT NOT NULL,
    person_id TEXT REFERENCES persons(id) ON DELETE CASCADE,
    token_hash TEXT NOT NULL UNIQUE,
    fcm_token TEXT,
    app_version INTEGER,
    status TEXT,
    last_seen INTEGER,
    created_at INTEGER NOT NULL
);
CREATE TABLE frames (
    device_id TEXT PRIMARY KEY REFERENCES devices(id) ON DELETE CASCADE,
    album_id TEXT,
    settings TEXT NOT NULL
);
CREATE TABLE frame_contacts (
    frame_id TEXT NOT NULL REFERENCES frames(device_id) ON DELETE CASCADE,
    person_id TEXT NOT NULL REFERENCES persons(id) ON DELETE CASCADE,
    position INTEGER NOT NULL,
    auto_answer INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (frame_id, person_id)
);
CREATE TABLE invites (
    code TEXT PRIMARY KEY,
    created_by TEXT NOT NULL,
    expires_at INTEGER NOT NULL
);
CREATE TABLE pairings (
    id TEXT PRIMARY KEY,
    code TEXT NOT NULL UNIQUE,
    poll_hash TEXT NOT NULL,
    kind TEXT NOT NULL,
    name TEXT NOT NULL,
    expires_at INTEGER NOT NULL,
    device_id TEXT,
    person_id TEXT,
    token TEXT
);
PRAGMA user_version = 1;

INSERT INTO persons VALUES ('alice', 'Alice', 'Daughter', 1, x'0102', 'image/png', 7, 1);
INSERT INTO persons VALUES ('bob', 'Bob', NULL, 0, NULL, NULL, NULL, 2);
-- a status with a field that is gone by now, settings that lack what came later
INSERT INTO devices VALUES ('phone', 'phone', 'Phone', 'alice', 'hash-phone', 'fcm-alice', 12, '{"battery":80,"flashlight":true}', 5, 1);
INSERT INTO devices VALUES ('pc', 'desktop', 'PC', 'bob', 'hash-pc', NULL, NULL, NULL, NULL, 2);
INSERT INTO devices VALUES ('frame', 'frame', 'Living room', NULL, 'hash-frame', NULL, 12, NULL, 6, 3);
INSERT INTO frames VALUES ('frame', 'album', '{"slideshowIntervalSeconds":30,"clock":"analog"}');
INSERT INTO frame_contacts VALUES ('frame', 'bob', 0, 0);
INSERT INTO frame_contacts VALUES ('frame', 'alice', 1, 1);
INSERT INTO invites VALUES ('ABCDEFGHJK', 'alice', 2000);
