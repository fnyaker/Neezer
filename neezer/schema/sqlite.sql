CREATE TABLE IF NOT EXISTS folder (
    id INTEGER NOT NULL PRIMARY KEY,
    root BOOLEAN NOT NULL,
    name VARCHAR(256) NOT NULL COLLATE NOCASE,
    path VARCHAR(4096) NOT NULL,
    path_hash BLOB NOT NULL,
    created DATETIME NOT NULL,
    cover_art VARCHAR(256),
    last_scan INTEGER NOT NULL,
    parent_id INTEGER REFERENCES folder
);
CREATE INDEX IF NOT EXISTS index_folder_parent_id_fk ON folder(parent_id);
CREATE UNIQUE INDEX IF NOT EXISTS index_folder_path ON folder(path_hash);

CREATE TABLE IF NOT EXISTS artist (
    id CHAR(36) PRIMARY KEY,
    name VARCHAR(256) NOT NULL COLLATE NOCASE,
    deezer_id VARCHAR(32)
);

CREATE TABLE IF NOT EXISTS album (
    id CHAR(36) PRIMARY KEY,
    name VARCHAR(256) NOT NULL COLLATE NOCASE,
    artist_id CHAR(36) NOT NULL REFERENCES artist,
    deezer_id VARCHAR(32),
    cover_md5 VARCHAR(64),
    release_date VARCHAR(10)
);
CREATE INDEX IF NOT EXISTS index_album_artist_id_fk ON album(artist_id);

CREATE TABLE IF NOT EXISTS track (
    id CHAR(36) PRIMARY KEY,
    disc INTEGER NOT NULL,
    number INTEGER NOT NULL,
    title VARCHAR(256) NOT NULL COLLATE NOCASE,
    year INTEGER,
    genre VARCHAR(256),
    duration INTEGER NOT NULL,
    has_art BOOLEAN NOT NULL DEFAULT false,
    deezer_id VARCHAR(32),
    youtube_id VARCHAR(16),
    release_date VARCHAR(10),
    deezer_bpm REAL,
    album_id CHAR(36) NOT NULL REFERENCES album,
    artist_id CHAR(36) NOT NULL REFERENCES artist,
    bitrate INTEGER NOT NULL,
    gain REAL,
    path VARCHAR(4096) NOT NULL,
    path_hash BLOB NOT NULL,
    created DATETIME NOT NULL,
    last_modification INTEGER NOT NULL,
    play_count INTEGER NOT NULL,
    last_play DATETIME,
    unavailable DATETIME,
    root_folder_id INTEGER NOT NULL REFERENCES folder,
    folder_id INTEGER NOT NULL REFERENCES folder,
    owner_id CHAR(36) REFERENCES user
);
CREATE INDEX IF NOT EXISTS index_track_album_id_fk ON track(album_id);
CREATE INDEX IF NOT EXISTS index_track_artist_id_fk ON track(artist_id);
CREATE INDEX IF NOT EXISTS index_track_folder_id_fk ON track(folder_id);
CREATE INDEX IF NOT EXISTS index_track_root_folder_id_fk ON track(root_folder_id);
CREATE UNIQUE INDEX IF NOT EXISTS index_track_path ON track(path_hash);

CREATE TABLE IF NOT EXISTS user (
    id CHAR(36) PRIMARY KEY,
    name VARCHAR(64) NOT NULL,
    name_key VARCHAR(64),
    mail VARCHAR(256),
    password VARCHAR(255) NOT NULL,
    salt CHAR(6) NOT NULL,
    password_clear VARCHAR(512),
    admin BOOLEAN NOT NULL,
    jukebox BOOLEAN NOT NULL,
    session_epoch INTEGER NOT NULL DEFAULT 0,
    disabled BOOLEAN NOT NULL DEFAULT 0,
    last_login DATETIME,
    onboarding_step VARCHAR(16) NOT NULL DEFAULT 'done',
    lan_serial INTEGER NOT NULL DEFAULT 0,
    listenbrainz_session CHAR(36),
    listenbrainz_status BOOLEAN NOT NULL,
    lastfm_session CHAR(32),
    lastfm_status BOOLEAN NOT NULL,
    last_play_id CHAR(36) REFERENCES track,
    last_play_date DATETIME
);
CREATE INDEX IF NOT EXISTS index_user_last_play_id_fk ON user(last_play_id);
CREATE UNIQUE INDEX IF NOT EXISTS index_user_name_key ON user(name_key);

CREATE TABLE IF NOT EXISTS invite (
    id VARCHAR(24) PRIMARY KEY,
    token_hash CHAR(64) NOT NULL,
    created_by CHAR(36) REFERENCES user ON DELETE SET NULL,
    created DATETIME NOT NULL,
    expires DATETIME NOT NULL,
    used_by CHAR(36) REFERENCES user ON DELETE SET NULL,
    used_at DATETIME,
    revoked_at DATETIME,
    note VARCHAR(64)
);
CREATE UNIQUE INDEX IF NOT EXISTS index_invite_token_hash ON invite(token_hash);
CREATE INDEX IF NOT EXISTS index_invite_expires ON invite(expires);
CREATE INDEX IF NOT EXISTS index_invite_created_by ON invite(created_by);
CREATE INDEX IF NOT EXISTS index_invite_used_by ON invite(used_by);

CREATE TABLE IF NOT EXISTS audit_log (
    id INTEGER PRIMARY KEY,
    at DATETIME NOT NULL,
    actor VARCHAR(64),
    action VARCHAR(64) NOT NULL,
    target VARCHAR(128),
    detail VARCHAR(200),
    result VARCHAR(16) NOT NULL
);
CREATE INDEX IF NOT EXISTS index_audit_log_at ON audit_log(at);

CREATE TABLE IF NOT EXISTS client_prefs (
    user_id CHAR(36) NOT NULL REFERENCES user,
    client_name VARCHAR(32) NOT NULL,
    format VARCHAR(8),
    bitrate INTEGER,
    PRIMARY KEY (user_id, client_name)
);
CREATE INDEX IF NOT EXISTS index_client_prefs_user_id_fk ON client_prefs(user_id);

CREATE TABLE IF NOT EXISTS starred_folder (
    user_id CHAR(36) NOT NULL REFERENCES user,
    starred_id INTEGER NOT NULL REFERENCES folder,
    date DATETIME NOT NULL,
    PRIMARY KEY (user_id, starred_id)
);
CREATE INDEX IF NOT EXISTS index_starred_folder_user_id_fk ON starred_folder(user_id);
CREATE INDEX IF NOT EXISTS index_starred_folder_starred_id_fk ON starred_folder(starred_id);

CREATE TABLE IF NOT EXISTS starred_artist (
    user_id CHAR(36) NOT NULL REFERENCES user,
    starred_id CHAR(36) NOT NULL REFERENCES artist,
    date DATETIME NOT NULL,
    PRIMARY KEY (user_id, starred_id)
);
CREATE INDEX IF NOT EXISTS index_starred_artist_user_id_fk ON starred_artist(user_id);
CREATE INDEX IF NOT EXISTS index_starred_artist_starred_id_fk ON starred_artist(starred_id);

CREATE TABLE IF NOT EXISTS starred_album (
    user_id CHAR(36) NOT NULL REFERENCES user,
    starred_id CHAR(36) NOT NULL REFERENCES album,
    date DATETIME NOT NULL,
    PRIMARY KEY (user_id, starred_id)
);
CREATE INDEX IF NOT EXISTS index_starred_album_user_id_fk ON starred_album(user_id);
CREATE INDEX IF NOT EXISTS index_starred_album_starred_id_fk ON starred_album(starred_id);

CREATE TABLE IF NOT EXISTS starred_track (
    user_id CHAR(36) NOT NULL REFERENCES user,
    starred_id CHAR(36) NOT NULL REFERENCES track,
    date DATETIME NOT NULL,
    PRIMARY KEY (user_id, starred_id)
);
CREATE INDEX IF NOT EXISTS index_starred_track_user_id_fk ON starred_track(user_id);
CREATE INDEX IF NOT EXISTS index_starred_track_starred_id_fk ON starred_track(starred_id);

CREATE TABLE IF NOT EXISTS rating_folder (
    user_id CHAR(36) NOT NULL REFERENCES user,
    rated_id INTEGER NOT NULL REFERENCES folder,
    rating INTEGER NOT NULL CHECK(rating BETWEEN 1 AND 5),
    PRIMARY KEY (user_id, rated_id)
);
CREATE INDEX IF NOT EXISTS index_rating_folder_user_id_fk ON rating_folder(user_id);
CREATE INDEX IF NOT EXISTS index_rating_folder_rated_id_fk ON rating_folder(rated_id);

CREATE TABLE IF NOT EXISTS rating_track (
    user_id CHAR(36) NOT NULL REFERENCES user,
    rated_id CHAR(36) NOT NULL REFERENCES track,
    rating INTEGER NOT NULL CHECK(rating BETWEEN 1 AND 5),
    PRIMARY KEY (user_id, rated_id)
);
CREATE INDEX IF NOT EXISTS index_rating_track_user_id_fk ON rating_track(user_id);
CREATE INDEX IF NOT EXISTS index_rating_track_rated_id_fk ON rating_track(rated_id);

CREATE TABLE IF NOT EXISTS chat_message (
    id CHAR(36) PRIMARY KEY,
    user_id CHAR(36) NOT NULL REFERENCES user,
    time INTEGER NOT NULL,
    message VARCHAR(512) NOT NULL
);
CREATE INDEX IF NOT EXISTS index_chat_message_user_id_fk ON chat_message(user_id);

CREATE TABLE IF NOT EXISTS playlist (
    id CHAR(36) PRIMARY KEY,
    user_id CHAR(36) NOT NULL REFERENCES user,
    name VARCHAR(256) NOT NULL COLLATE NOCASE,
    comment VARCHAR(256),
    public BOOLEAN NOT NULL,
    created DATETIME NOT NULL,
    deezer_id VARCHAR(32),
    version INTEGER NOT NULL DEFAULT 1,
    members_version INTEGER NOT NULL DEFAULT 1,
    last_edited_by VARCHAR(64),
    last_edited_at DATETIME
);
CREATE INDEX IF NOT EXISTS index_playlist_user_id_fk ON playlist(user_id);

CREATE TABLE IF NOT EXISTS playlist_track (
    id CHAR(36) PRIMARY KEY,
    playlist_id CHAR(36) NOT NULL REFERENCES playlist,
    track_id CHAR(36) NOT NULL REFERENCES track,
    "index" INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS index_playlist_track_playlist_id_fk ON playlist_track(playlist_id);
CREATE INDEX IF NOT EXISTS index_playlist_track_track_id_fk ON playlist_track(track_id);

CREATE TABLE IF NOT EXISTS playlist_mark (
    user_id CHAR(36) NOT NULL REFERENCES user ON DELETE CASCADE,
    playlist_id CHAR(36) NOT NULL REFERENCES playlist ON DELETE CASCADE,
    track_id CHAR(36) REFERENCES track ON DELETE SET NULL,
    place INTEGER NOT NULL DEFAULT 0,
    position INTEGER NOT NULL DEFAULT 0,
    updated DATETIME NOT NULL,
    PRIMARY KEY (user_id, playlist_id)
);
CREATE INDEX IF NOT EXISTS index_playlist_mark_playlist_id_fk ON playlist_mark(playlist_id);
CREATE INDEX IF NOT EXISTS index_playlist_mark_track_id_fk ON playlist_mark(track_id);

CREATE TABLE IF NOT EXISTS playlist_share (
    id VARCHAR(24) PRIMARY KEY,
    playlist_id CHAR(36) NOT NULL REFERENCES playlist ON DELETE CASCADE,
    user_id CHAR(36) NOT NULL REFERENCES user ON DELETE CASCADE,
    created DATETIME NOT NULL,
    expires DATETIME,
    revoked DATETIME,
    last_used DATETIME
);
CREATE INDEX IF NOT EXISTS index_playlist_share_playlist_revoked ON playlist_share(playlist_id, revoked);
CREATE INDEX IF NOT EXISTS index_playlist_share_user_id_fk ON playlist_share(user_id);

CREATE TABLE IF NOT EXISTS track_share (
    id VARCHAR(24) PRIMARY KEY,
    track_id CHAR(36) NOT NULL REFERENCES track ON DELETE CASCADE,
    user_id CHAR(36) NOT NULL REFERENCES user ON DELETE CASCADE,
    created DATETIME NOT NULL,
    expires DATETIME,
    revoked DATETIME,
    last_used DATETIME
);
CREATE INDEX IF NOT EXISTS index_track_share_user_revoked ON track_share(user_id, revoked);
CREATE INDEX IF NOT EXISTS index_track_share_track_id_fk ON track_share(track_id);

CREATE TABLE IF NOT EXISTS playlist_member (
    playlist_id CHAR(36) NOT NULL REFERENCES playlist ON DELETE CASCADE,
    user_id CHAR(36) NOT NULL REFERENCES user ON DELETE CASCADE,
    role VARCHAR(8) NOT NULL,
    added DATETIME NOT NULL,
    PRIMARY KEY (playlist_id, user_id)
);
CREATE INDEX IF NOT EXISTS index_playlist_member_user_id_fk ON playlist_member(user_id);

CREATE TABLE IF NOT EXISTS playlist_folder (
    id CHAR(36) PRIMARY KEY,
    user_id CHAR(36) NOT NULL REFERENCES user ON DELETE CASCADE,
    name VARCHAR(255) NOT NULL,
    position INTEGER NOT NULL DEFAULT 0,
    created DATETIME NOT NULL
);
CREATE INDEX IF NOT EXISTS index_playlist_folder_user_position ON playlist_folder(user_id, position);
CREATE INDEX IF NOT EXISTS index_playlist_folder_user_id_fk ON playlist_folder(user_id);

CREATE TABLE IF NOT EXISTS playlist_placement (
    user_id CHAR(36) NOT NULL REFERENCES user ON DELETE CASCADE,
    playlist_id CHAR(36) NOT NULL REFERENCES playlist ON DELETE CASCADE,
    folder_id CHAR(36) REFERENCES playlist_folder ON DELETE CASCADE,
    position INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (user_id, playlist_id)
);
CREATE INDEX IF NOT EXISTS index_playlist_placement_user_folder_position
    ON playlist_placement(user_id, folder_id, position);
CREATE INDEX IF NOT EXISTS index_playlist_placement_playlist_id_fk ON playlist_placement(playlist_id);
CREATE INDEX IF NOT EXISTS index_playlist_placement_folder_id_fk ON playlist_placement(folder_id);

CREATE TABLE meta (
    key CHAR(32) PRIMARY KEY,
    value CHAR(256) NOT NULL
);

CREATE TABLE IF NOT EXISTS radio_station (
    id CHAR(36) PRIMARY KEY,
    stream_url VARCHAR(256) NOT NULL,
    name VARCHAR(256) NOT NULL,
    homepage_url VARCHAR(256),
    created DATETIME NOT NULL
);

CREATE TABLE IF NOT EXISTS podcast_channel (
    id CHAR(36) PRIMARY KEY,
    user_id CHAR(36) NOT NULL REFERENCES user,
    deezer_id VARCHAR(32),
    url VARCHAR(4096) NOT NULL,
    title VARCHAR(256),
    description VARCHAR(4096),
    cover_art_md5 VARCHAR(64),
    created DATETIME NOT NULL,
    last_fetched DATETIME,
    error_message VARCHAR(256),
    subscribed BOOLEAN NOT NULL DEFAULT true,
    gone DATETIME,
    auto_archive BOOLEAN NOT NULL DEFAULT false,
    auto_transcribe BOOLEAN NOT NULL DEFAULT false,
    transcribe_language VARCHAR(8)
);
CREATE INDEX IF NOT EXISTS index_podcast_channel_user_id_fk ON podcast_channel(user_id);

CREATE TABLE IF NOT EXISTS podcast_episode (
    id CHAR(36) PRIMARY KEY,
    channel_id CHAR(36) NOT NULL REFERENCES podcast_channel,
    deezer_id VARCHAR(32),
    title VARCHAR(256) NOT NULL,
    description VARCHAR(4096),
    duration INTEGER NOT NULL,
    publish_date DATETIME,
    stream_url VARCHAR(4096),
    image_md5 VARCHAR(64),
    path VARCHAR(4096),
    bitrate INTEGER,
    status VARCHAR(16) NOT NULL,
    play_offset INTEGER NOT NULL,
    created DATETIME NOT NULL
);
CREATE INDEX IF NOT EXISTS index_podcast_episode_channel_id_fk ON podcast_episode(channel_id);

CREATE TABLE IF NOT EXISTS podcast_progress (
    user_id CHAR(36) NOT NULL REFERENCES user,
    episode_id CHAR(36) NOT NULL REFERENCES podcast_episode,
    position INTEGER NOT NULL,
    duration INTEGER NOT NULL,
    finished BOOLEAN NOT NULL,
    updated DATETIME NOT NULL,
    PRIMARY KEY (user_id, episode_id)
);
CREATE INDEX IF NOT EXISTS index_podcast_progress_episode_id_fk ON podcast_progress(episode_id);

CREATE TABLE IF NOT EXISTS podcast_marker (
    id CHAR(36) PRIMARY KEY,
    user_id CHAR(36) NOT NULL REFERENCES user,
    episode_id CHAR(36) NOT NULL REFERENCES podcast_episode,
    position INTEGER NOT NULL,
    label VARCHAR(256),
    created DATETIME NOT NULL
);
CREATE INDEX IF NOT EXISTS index_podcast_marker_user_id_fk ON podcast_marker(user_id);
CREATE INDEX IF NOT EXISTS index_podcast_marker_episode_id_fk ON podcast_marker(episode_id);

CREATE TABLE IF NOT EXISTS podcast_chapter (
    id CHAR(36) PRIMARY KEY,
    episode_id CHAR(36) NOT NULL REFERENCES podcast_episode ON DELETE CASCADE,
    idx INTEGER NOT NULL,
    start_ms INTEGER NOT NULL,
    end_ms INTEGER,
    title VARCHAR(300),
    source VARCHAR(8) NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS index_podcast_chapter_episode_idx
    ON podcast_chapter(episode_id, idx);
CREATE UNIQUE INDEX IF NOT EXISTS index_podcast_chapter_episode_start
    ON podcast_chapter(episode_id, start_ms);

CREATE TABLE IF NOT EXISTS podcast_chapter_scan (
    episode_id CHAR(36) PRIMARY KEY REFERENCES podcast_episode ON DELETE CASCADE,
    scanned_at DATETIME NOT NULL,
    source VARCHAR(8) NOT NULL,
    n_chapters INTEGER NOT NULL DEFAULT 0,
    error VARCHAR(200)
);

CREATE TABLE IF NOT EXISTS podcast_transcript (
    episode_id CHAR(36) PRIMARY KEY REFERENCES podcast_episode ON DELETE CASCADE,
    status VARCHAR(10) NOT NULL,
    language VARCHAR(8),
    engine VARCHAR(16),
    model VARCHAR(64),
    engine_version VARCHAR(32),
    duration_ms INTEGER NOT NULL DEFAULT 0,
    done_ms INTEGER NOT NULL DEFAULT 0,
    n_segments INTEGER NOT NULL DEFAULT 0,
    error_code VARCHAR(24),
    error_message VARCHAR(300),
    cancel_requested BOOLEAN NOT NULL DEFAULT false,
    source VARCHAR(8) NOT NULL DEFAULT 'server',
    worker_name VARCHAR(64),
    transcript_path VARCHAR(4096),
    user_id CHAR(36) REFERENCES user ON DELETE SET NULL,
    queued_at DATETIME,
    started_at DATETIME,
    finished_at DATETIME,
    updated DATETIME NOT NULL
);
CREATE INDEX IF NOT EXISTS index_podcast_transcript_status ON podcast_transcript(status);

CREATE TABLE IF NOT EXISTS podcast_transcript_segment (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    transcript_id CHAR(36) NOT NULL REFERENCES podcast_transcript(episode_id) ON DELETE CASCADE,
    idx INTEGER NOT NULL,
    start_ms INTEGER NOT NULL,
    end_ms INTEGER NOT NULL,
    text TEXT NOT NULL,
    search_text TEXT NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS index_podcast_transcript_segment_idx
    ON podcast_transcript_segment(transcript_id, idx);
CREATE INDEX IF NOT EXISTS index_podcast_transcript_segment_start
    ON podcast_transcript_segment(transcript_id, start_ms);

CREATE TABLE IF NOT EXISTS transcribe_worker (
    id CHAR(36) PRIMARY KEY,
    name VARCHAR(64) NOT NULL,
    kind VARCHAR(8) NOT NULL,
    token TEXT NOT NULL,
    scopes VARCHAR(32) NOT NULL DEFAULT 'transcribe',
    created DATETIME NOT NULL,
    last_seen DATETIME,
    enabled BOOLEAN NOT NULL DEFAULT true,
    revoked DATETIME
);

CREATE TABLE IF NOT EXISTS podcast_transcript_lease (
    episode_id CHAR(36) PRIMARY KEY REFERENCES podcast_transcript(episode_id) ON DELETE CASCADE,
    worker_id CHAR(36) NOT NULL REFERENCES transcribe_worker(id) ON DELETE CASCADE,
    lease_token_hash CHAR(64) NOT NULL,
    acquired_at DATETIME NOT NULL,
    expires_at DATETIME NOT NULL,
    heartbeat_at DATETIME NOT NULL,
    chunk_start_ms INTEGER NOT NULL DEFAULT 0,
    attempts INTEGER NOT NULL DEFAULT 0,
    last_error VARCHAR(200)
);
CREATE INDEX IF NOT EXISTS index_transcribe_lease_expires
    ON podcast_transcript_lease(expires_at);
CREATE INDEX IF NOT EXISTS index_transcribe_lease_worker
    ON podcast_transcript_lease(worker_id);

CREATE TABLE IF NOT EXISTS track_analysis (
    track_id CHAR(36) NOT NULL PRIMARY KEY REFERENCES track,
    version INTEGER NOT NULL DEFAULT 0,
    analyzed DATETIME NOT NULL,
    bpm REAL,
    bpm_confidence REAL NOT NULL DEFAULT 0,
    bpm_source VARCHAR(16),
    style VARCHAR(64),
    style_confidence REAL NOT NULL DEFAULT 0,
    archetype VARCHAR(16),
    embed_version INTEGER NOT NULL DEFAULT 0,
    decided_head VARCHAR(40),
    data TEXT
);

CREATE TABLE IF NOT EXISTS genre_tag (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    name VARCHAR(48) NOT NULL UNIQUE,
    color VARCHAR(16),
    archetype VARCHAR(16),
    created DATETIME NOT NULL
);
CREATE TABLE IF NOT EXISTS track_tag (
    track_id CHAR(36) NOT NULL REFERENCES track,
    tag_id INTEGER NOT NULL REFERENCES genre_tag,
    created DATETIME NOT NULL,
    PRIMARY KEY (track_id, tag_id)
);
CREATE INDEX IF NOT EXISTS index_track_tag_tag_id_fk ON track_tag(tag_id);
CREATE TABLE IF NOT EXISTS genre_model (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    version INTEGER NOT NULL DEFAULT 1,
    created DATETIME NOT NULL,
    active BOOLEAN NOT NULL DEFAULT true,
    kind VARCHAR(16) NOT NULL DEFAULT 'linear',
    hidden INTEGER NOT NULL DEFAULT 0,
    labels TEXT NOT NULL,
    weights TEXT NOT NULL,
    metrics TEXT,
    dim INTEGER NOT NULL DEFAULT 1280
);

CREATE TABLE IF NOT EXISTS track_artist (
    track_id CHAR(36) NOT NULL REFERENCES track,
    artist_id CHAR(36) NOT NULL REFERENCES artist,
    role VARCHAR(32) NOT NULL,
    position INTEGER NOT NULL,
    PRIMARY KEY (track_id, artist_id)
);
CREATE INDEX IF NOT EXISTS index_track_artist_artist_id_fk ON track_artist(artist_id);

CREATE TABLE IF NOT EXISTS remote_link (
    id VARCHAR(24) PRIMARY KEY,
    user_id CHAR(36) NOT NULL REFERENCES user ON DELETE CASCADE,
    level VARCHAR(8) NOT NULL,
    device VARCHAR(40) NOT NULL,
    device_name VARCHAR(64),
    label VARCHAR(64),
    created DATETIME NOT NULL,
    expires DATETIME,
    revoked DATETIME,
    last_used DATETIME
);
CREATE INDEX IF NOT EXISTS index_remote_link_user_id_fk ON remote_link(user_id);

CREATE TABLE IF NOT EXISTS player_device (
    id VARCHAR(64) PRIMARY KEY,
    user_id CHAR(36) NOT NULL REFERENCES user ON DELETE CASCADE,
    device VARCHAR(40) NOT NULL,
    name VARCHAR(64),
    label VARCHAR(64) NOT NULL,
    kind VARCHAR(8) NOT NULL,
    seen DATETIME NOT NULL
);
CREATE INDEX IF NOT EXISTS index_player_device_user_id_fk ON player_device(user_id);

CREATE TABLE IF NOT EXISTS cast_link (
    id VARCHAR(24) PRIMARY KEY,
    user_id CHAR(36) NOT NULL REFERENCES user ON DELETE CASCADE,
    name VARCHAR(64),
    view VARCHAR(12) NOT NULL,
    quality VARCHAR(12) NOT NULL,
    created DATETIME NOT NULL,
    expires DATETIME,
    revoked DATETIME,
    last_used DATETIME
);
CREATE INDEX IF NOT EXISTS index_cast_link_user_id_fk ON cast_link(user_id);

CREATE TABLE IF NOT EXISTS service_link (
    user_id CHAR(36) NOT NULL REFERENCES user ON DELETE CASCADE,
    service VARCHAR(16) NOT NULL,
    account VARCHAR(128),
    data TEXT NOT NULL,
    updated DATETIME NOT NULL,
    PRIMARY KEY (user_id, service)
);

CREATE TABLE IF NOT EXISTS starred_playlist (
    user_id CHAR(36) NOT NULL REFERENCES user,
    starred_id CHAR(36) NOT NULL REFERENCES playlist,
    date DATETIME NOT NULL,
    PRIMARY KEY (user_id, starred_id)
);
CREATE INDEX IF NOT EXISTS index_starred_playlist_user_id_fk ON starred_playlist(user_id);
CREATE INDEX IF NOT EXISTS index_starred_playlist_starred_id_fk ON starred_playlist(starred_id);

CREATE TABLE IF NOT EXISTS track_neighbor (
    track_id CHAR(36) NOT NULL REFERENCES track ON DELETE CASCADE,
    neighbor_id CHAR(36) NOT NULL REFERENCES track ON DELETE CASCADE,
    score REAL NOT NULL,
    rank INTEGER NOT NULL,
    PRIMARY KEY (track_id, neighbor_id)
);
CREATE INDEX IF NOT EXISTS index_track_neighbor_track_id_rank ON track_neighbor(track_id, rank);
CREATE INDEX IF NOT EXISTS index_track_neighbor_neighbor_id_fk ON track_neighbor(neighbor_id);

CREATE TABLE IF NOT EXISTS track_enrichment (
    track_id CHAR(36) NOT NULL PRIMARY KEY REFERENCES track ON DELETE CASCADE,
    status VARCHAR(16) NOT NULL,
    method VARCHAR(16) NOT NULL,
    mbid VARCHAR(36),
    tried DATETIME NOT NULL,
    error VARCHAR(255)
);

-- Several sources for one title: see schema/migration/sqlite/20261020.sql.
CREATE TABLE IF NOT EXISTS track_source (
    track_id CHAR(36) NOT NULL REFERENCES track ON DELETE CASCADE,
    provider VARCHAR(16) NOT NULL,
    ref VARCHAR(128) NOT NULL,
    quality SMALLINT,
    fmt VARCHAR(8),
    bitrate INTEGER,
    added DATETIME NOT NULL,
    seen DATETIME,
    unavailable DATETIME,
    PRIMARY KEY (provider, ref)
);
CREATE INDEX IF NOT EXISTS index_track_source_track_id_fk ON track_source(track_id);
CREATE TABLE IF NOT EXISTS entity_ref (
    kind VARCHAR(8) NOT NULL,
    provider VARCHAR(16) NOT NULL,
    ref VARCHAR(128) NOT NULL,
    entity CHAR(36) NOT NULL,
    PRIMARY KEY (kind, provider, ref)
);
CREATE INDEX IF NOT EXISTS index_entity_ref_kind_entity ON entity_ref(kind, entity);
CREATE TABLE IF NOT EXISTS provider_account (
    id CHAR(36) PRIMARY KEY,
    provider VARCHAR(16) NOT NULL,
    user_id CHAR(36) REFERENCES user ON DELETE CASCADE,
    label VARCHAR(64),
    secret TEXT,
    mode VARCHAR(16),
    options TEXT,
    status VARCHAR(12) NOT NULL,
    checked DATETIME,
    created DATETIME NOT NULL,
    UNIQUE (provider, user_id)
);
CREATE INDEX IF NOT EXISTS index_provider_account_user_id_fk ON provider_account(user_id);
CREATE TABLE IF NOT EXISTS genre_parent (
    child INTEGER NOT NULL REFERENCES genre_tag ON DELETE CASCADE,
    parent INTEGER NOT NULL REFERENCES genre_tag ON DELETE CASCADE,
    weight FLOAT NOT NULL DEFAULT 1,
    PRIMARY KEY (child, parent)
);
CREATE INDEX IF NOT EXISTS index_genre_parent_parent_fk ON genre_parent(parent);
CREATE TABLE IF NOT EXISTS genre_alias (
    name VARCHAR(48) NOT NULL PRIMARY KEY,
    genre INTEGER NOT NULL REFERENCES genre_tag ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS index_genre_alias_genre_fk ON genre_alias(genre);
CREATE TABLE IF NOT EXISTS artist_watch (
    provider VARCHAR(16) NOT NULL,
    ref VARCHAR(128) NOT NULL,
    name VARCHAR(255) NOT NULL,
    picture VARCHAR(512),
    checked DATETIME,
    linked DATETIME,
    added DATETIME NOT NULL,
    PRIMARY KEY (provider, ref)
);
CREATE TABLE IF NOT EXISTS artist_release (
    provider VARCHAR(16) NOT NULL,
    ref VARCHAR(128) NOT NULL,
    artist_ref VARCHAR(128) NOT NULL,
    artist_name VARCHAR(255) NOT NULL,
    title VARCHAR(255) NOT NULL,
    cover VARCHAR(512),
    kind VARCHAR(12),
    released VARCHAR(10),
    nb_tracks INTEGER,
    tracks TEXT,
    found DATETIME NOT NULL,
    PRIMARY KEY (provider, ref)
);
CREATE INDEX IF NOT EXISTS index_artist_release_artist ON artist_release(provider, artist_ref, released);
CREATE INDEX IF NOT EXISTS index_artist_release_released ON artist_release(released);
CREATE TABLE IF NOT EXISTS artist_link (
    provider VARCHAR(16) NOT NULL,
    artist_ref VARCHAR(128) NOT NULL,
    other_ref VARCHAR(128) NOT NULL,
    other_name VARCHAR(255) NOT NULL,
    other_picture VARCHAR(512),
    score REAL NOT NULL,
    pos INTEGER NOT NULL,
    fetched DATETIME NOT NULL,
    fans INTEGER,
    source VARCHAR(16),
    PRIMARY KEY (provider, artist_ref, other_ref)
);
CREATE INDEX IF NOT EXISTS index_artist_link_other ON artist_link(provider, other_ref);
CREATE TABLE IF NOT EXISTS artist_match (
    kind VARCHAR(16) NOT NULL,
    name_key VARCHAR(191) NOT NULL,
    value VARCHAR(128),
    fans INTEGER,
    checked DATETIME NOT NULL,
    PRIMARY KEY (kind, name_key)
);
CREATE TABLE IF NOT EXISTS artist_top (
    provider VARCHAR(16) NOT NULL,
    ref VARCHAR(128) NOT NULL,
    artist_ref VARCHAR(128) NOT NULL,
    artist_name VARCHAR(255) NOT NULL,
    title VARCHAR(255) NOT NULL,
    album_ref VARCHAR(128),
    album_title VARCHAR(255),
    cover VARCHAR(512),
    duration INTEGER NOT NULL,
    pos INTEGER NOT NULL,
    fetched DATETIME NOT NULL,
    PRIMARY KEY (provider, ref)
);
CREATE INDEX IF NOT EXISTS index_artist_top_artist ON artist_top(provider, artist_ref, pos);
CREATE TABLE IF NOT EXISTS user_taste (
    user_id CHAR(36) NOT NULL REFERENCES user ON DELETE CASCADE,
    discovery REAL NOT NULL DEFAULT 0.35,
    releases_seen DATETIME,
    updated DATETIME,
    energy REAL,
    PRIMARY KEY (user_id)
);
CREATE TABLE IF NOT EXISTS artist_mute (
    user_id CHAR(36) NOT NULL REFERENCES user ON DELETE CASCADE,
    provider VARCHAR(16) NOT NULL,
    ref VARCHAR(128) NOT NULL,
    created DATETIME NOT NULL,
    PRIMARY KEY (user_id, provider, ref)
);
CREATE TABLE IF NOT EXISTS user_group (
    id CHAR(36) PRIMARY KEY,
    name VARCHAR(64) NOT NULL UNIQUE,
    created DATETIME NOT NULL
);
CREATE TABLE IF NOT EXISTS user_group_member (
    group_id CHAR(36) NOT NULL REFERENCES user_group ON DELETE CASCADE,
    user_id CHAR(36) NOT NULL REFERENCES user ON DELETE CASCADE,
    PRIMARY KEY (group_id, user_id)
);
CREATE INDEX IF NOT EXISTS index_user_group_member_user_id_fk ON user_group_member(user_id);
CREATE TABLE IF NOT EXISTS provider_grant (
    provider VARCHAR(16) NOT NULL,
    account VARCHAR(36) NOT NULL,
    feature VARCHAR(16) NOT NULL,
    subject VARCHAR(40) NOT NULL,
    PRIMARY KEY (provider, account, feature, subject)
);
CREATE TABLE IF NOT EXISTS library_item (
    account VARCHAR(36) NOT NULL,
    kind VARCHAR(12) NOT NULL,
    ref VARCHAR(64) NOT NULL,
    excluded BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY (account, kind, ref)
);
CREATE TABLE IF NOT EXISTS listen_event (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    user_id CHAR(36) NOT NULL REFERENCES user ON DELETE CASCADE,
    track_id CHAR(36) NOT NULL REFERENCES track ON DELETE CASCADE,
    at DATETIME NOT NULL,
    listened INTEGER NOT NULL DEFAULT 0,
    outcome INTEGER NOT NULL DEFAULT 0,
    source VARCHAR(16)
);
CREATE INDEX IF NOT EXISTS index_listen_event_user_at ON listen_event(user_id, at);
CREATE INDEX IF NOT EXISTS index_listen_event_user_track ON listen_event(user_id, track_id);
CREATE INDEX IF NOT EXISTS index_listen_event_track_id_fk ON listen_event(track_id);
CREATE TABLE IF NOT EXISTS track_credit (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    track_id CHAR(36) NOT NULL REFERENCES track ON DELETE CASCADE,
    source VARCHAR(16) NOT NULL,
    role VARCHAR(40) NOT NULL,
    name VARCHAR(160) NOT NULL,
    name_key VARCHAR(160) NOT NULL,
    position INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS index_track_credit_track_source ON track_credit(track_id, source);
CREATE INDEX IF NOT EXISTS index_track_credit_name_key ON track_credit(name_key);
CREATE TABLE IF NOT EXISTS track_dislike (
    user_id CHAR(36) NOT NULL REFERENCES user ON DELETE CASCADE,
    track_id CHAR(36) NOT NULL REFERENCES track ON DELETE CASCADE,
    created DATETIME NOT NULL,
    PRIMARY KEY (user_id, track_id)
);
CREATE INDEX IF NOT EXISTS index_track_dislike_track_id_fk ON track_dislike(track_id);

CREATE TABLE IF NOT EXISTS discovery (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    deezer_id VARCHAR(20) NOT NULL UNIQUE,
    state VARCHAR(10) NOT NULL DEFAULT 'new',
    target VARCHAR(48) NOT NULL,
    style VARCHAR(48),
    confidence REAL NOT NULL DEFAULT 0,
    bpm REAL,
    found DATETIME NOT NULL,
    payload TEXT
);
CREATE INDEX IF NOT EXISTS index_discovery_state ON discovery(state);

CREATE TABLE IF NOT EXISTS lan_device (
    id CHAR(24) PRIMARY KEY,
    user_id CHAR(36) NOT NULL REFERENCES user ON DELETE CASCADE,
    pubkey CHAR(64) NOT NULL UNIQUE,
    name VARCHAR(64) NOT NULL,
    platform VARCHAR(16) NOT NULL,
    created DATETIME NOT NULL,
    last_seen DATETIME NOT NULL,
    not_after DATETIME NOT NULL,
    revoked DATETIME
);
CREATE INDEX IF NOT EXISTS index_lan_device_user ON lan_device(user_id);
CREATE TABLE IF NOT EXISTS lan_device_key (
    pubkey CHAR(64) PRIMARY KEY,
    device_id CHAR(24) NOT NULL REFERENCES lan_device ON DELETE CASCADE,
    not_after DATETIME NOT NULL
);
CREATE INDEX IF NOT EXISTS index_lan_device_key_device ON lan_device_key(device_id);
CREATE TABLE IF NOT EXISTS lan_friend (
    owner_id CHAR(36) NOT NULL REFERENCES user ON DELETE CASCADE,
    friend_id CHAR(36) NOT NULL REFERENCES user ON DELETE CASCADE,
    share_all BOOLEAN NOT NULL DEFAULT FALSE,
    created DATETIME NOT NULL,
    PRIMARY KEY (owner_id, friend_id)
);
CREATE TABLE IF NOT EXISTS lan_friend_playlist (
    owner_id CHAR(36) NOT NULL REFERENCES user ON DELETE CASCADE,
    friend_id CHAR(36) NOT NULL REFERENCES user ON DELETE CASCADE,
    playlist_id CHAR(36) NOT NULL REFERENCES playlist ON DELETE CASCADE,
    PRIMARY KEY (owner_id, friend_id, playlist_id)
);

CREATE TABLE IF NOT EXISTS sound_preset (
    user_id CHAR(36) NOT NULL REFERENCES user ON DELETE CASCADE,
    id VARCHAR(40) NOT NULL,
    name VARCHAR(80) NOT NULL,
    at BIGINT NOT NULL,
    gone BOOLEAN NOT NULL DEFAULT FALSE,
    fav BOOLEAN NOT NULL DEFAULT FALSE,
    data TEXT NOT NULL,
    PRIMARY KEY (user_id, id)
);
