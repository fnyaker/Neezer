CREATE TABLE IF NOT EXISTS folder (
    id INTEGER PRIMARY KEY AUTO_INCREMENT,
    root BOOLEAN NOT NULL,
    name VARCHAR(256) NOT NULL,
    path VARCHAR(4096) NOT NULL,
    path_hash BINARY(20) UNIQUE NOT NULL,
    created DATETIME NOT NULL,
    cover_art VARCHAR(256),
    last_scan INTEGER NOT NULL,
    parent_id INTEGER REFERENCES folder(id)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE INDEX index_folder_parent_id_fk ON folder(parent_id);

CREATE TABLE IF NOT EXISTS artist (
    id CHAR(32) PRIMARY KEY,
    name VARCHAR(256) NOT NULL,
    deezer_id VARCHAR(32)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS album (
    id CHAR(32) PRIMARY KEY,
    name VARCHAR(256) NOT NULL,
    artist_id CHAR(32) NOT NULL REFERENCES artist(id),
    deezer_id VARCHAR(32),
    cover_md5 VARCHAR(64),
    release_date VARCHAR(10)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE INDEX index_album_artist_id_fk ON album(artist_id);

CREATE TABLE IF NOT EXISTS track (
    id CHAR(32) PRIMARY KEY,
    disc INTEGER NOT NULL,
    number INTEGER NOT NULL,
    title VARCHAR(256) NOT NULL,
    year INTEGER,
    genre VARCHAR(256),
    duration INTEGER NOT NULL,
    has_art BOOLEAN NOT NULL DEFAULT false,
    deezer_id VARCHAR(32),
    youtube_id VARCHAR(16),
    release_date VARCHAR(10),
    deezer_bpm DOUBLE,
    album_id CHAR(32) NOT NULL REFERENCES album(id),
    artist_id CHAR(32) NOT NULL REFERENCES artist(id),
    bitrate INTEGER NOT NULL,
    gain DOUBLE,
    path VARCHAR(4096) NOT NULL,
    path_hash BINARY(20) UNIQUE NOT NULL,
    created DATETIME NOT NULL,
    last_modification INTEGER NOT NULL,
    play_count INTEGER NOT NULL,
    last_play DATETIME,
    unavailable DATETIME,
    root_folder_id INTEGER NOT NULL REFERENCES folder(id),
    folder_id INTEGER NOT NULL REFERENCES folder(id),
    owner_id CHAR(32)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE INDEX index_track_album_id_fk ON track(album_id);
CREATE INDEX index_track_artist_id_fk ON track(artist_id);
CREATE INDEX index_track_folder_id_fk ON track(folder_id);
CREATE INDEX index_track_root_folder_id_fk ON track(root_folder_id);

CREATE TABLE IF NOT EXISTS user (
    id CHAR(32) PRIMARY KEY,
    name VARCHAR(64) NOT NULL,
    name_key VARCHAR(64),
    mail VARCHAR(256),
    password VARCHAR(255) NOT NULL,
    salt CHAR(6) NOT NULL,
    password_clear VARCHAR(512),
    admin BOOLEAN NOT NULL,
    jukebox BOOLEAN NOT NULL,
    session_epoch INTEGER NOT NULL DEFAULT 0,
    disabled BOOLEAN NOT NULL DEFAULT FALSE,
    last_login DATETIME,
    onboarding_step VARCHAR(16) NOT NULL DEFAULT 'done',
    lan_serial INTEGER NOT NULL DEFAULT 0,
    listenbrainz_session CHAR(36),
    listenbrainz_status BOOLEAN NOT NULL,
    lastfm_session CHAR(32),
    lastfm_status BOOLEAN NOT NULL,
    last_play_id CHAR(32) REFERENCES track(id),
    last_play_date DATETIME,
    UNIQUE INDEX index_user_name_key (name_key)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE INDEX index_user_last_play_id_fk ON user(last_play_id);

CREATE TABLE IF NOT EXISTS invite (
    id VARCHAR(24) PRIMARY KEY,
    token_hash CHAR(64) NOT NULL,
    created_by CHAR(32),
    created DATETIME NOT NULL,
    expires DATETIME NOT NULL,
    used_by CHAR(32),
    used_at DATETIME,
    revoked_at DATETIME,
    note VARCHAR(64),
    CONSTRAINT invite_created_by_fk FOREIGN KEY (created_by) REFERENCES user(id) ON DELETE SET NULL,
    CONSTRAINT invite_used_by_fk FOREIGN KEY (used_by) REFERENCES user(id) ON DELETE SET NULL,
    UNIQUE INDEX index_invite_token_hash (token_hash),
    INDEX index_invite_expires (expires),
    INDEX index_invite_created_by (created_by),
    INDEX index_invite_used_by (used_by)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS audit_log (
    id INTEGER NOT NULL AUTO_INCREMENT PRIMARY KEY,
    at DATETIME NOT NULL,
    actor VARCHAR(64),
    action VARCHAR(64) NOT NULL,
    target VARCHAR(128),
    detail VARCHAR(200),
    result VARCHAR(16) NOT NULL,
    INDEX index_audit_log_at (at)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS client_prefs (
    user_id CHAR(32) NOT NULL REFERENCES user(id),
    client_name VARCHAR(32) NOT NULL,
    format VARCHAR(8),
    bitrate INTEGER,
    PRIMARY KEY (user_id, client_name)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE INDEX index_client_prefs_user_id_fk ON client_prefs(user_id);

CREATE TABLE IF NOT EXISTS starred_folder (
    user_id CHAR(32) NOT NULL REFERENCES user(id),
    starred_id INTEGER NOT NULL REFERENCES folder(id),
    date DATETIME NOT NULL,
    PRIMARY KEY (user_id, starred_id)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE INDEX index_starred_folder_user_id_fk ON starred_folder(user_id);
CREATE INDEX index_starred_folder_starred_id_fk ON starred_folder(starred_id);

CREATE TABLE IF NOT EXISTS starred_artist (
    user_id CHAR(32) NOT NULL REFERENCES user(id),
    starred_id CHAR(32) NOT NULL REFERENCES artist(id),
    date DATETIME NOT NULL,
    PRIMARY KEY (user_id, starred_id)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE INDEX index_starred_artist_user_id_fk ON starred_artist(user_id);
CREATE INDEX index_starred_artist_starred_id_fk ON starred_artist(starred_id);

CREATE TABLE IF NOT EXISTS starred_album (
    user_id CHAR(32) NOT NULL REFERENCES user(id),
    starred_id CHAR(32) NOT NULL REFERENCES album(id),
    date DATETIME NOT NULL,
    PRIMARY KEY (user_id, starred_id)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE INDEX index_starred_album_user_id_fk ON starred_album(user_id);
CREATE INDEX index_starred_album_starred_id_fk ON starred_album(starred_id);

CREATE TABLE IF NOT EXISTS starred_track (
    user_id CHAR(32) NOT NULL REFERENCES user(id),
    starred_id CHAR(32) NOT NULL REFERENCES track(id),
    date DATETIME NOT NULL,
    PRIMARY KEY (user_id, starred_id)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE INDEX index_starred_track_user_id_fk ON starred_track(user_id);
CREATE INDEX index_starred_track_starred_id_fk ON starred_track(starred_id);

CREATE TABLE IF NOT EXISTS rating_folder (
    user_id CHAR(32) NOT NULL REFERENCES user(id),
    rated_id INTEGER NOT NULL REFERENCES folder(id),
    rating INTEGER NOT NULL CHECK(rating BETWEEN 1 AND 5),
    PRIMARY KEY (user_id, rated_id)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE INDEX index_rating_folder_user_id_fk ON rating_folder(user_id);
CREATE INDEX index_rating_folder_rated_id_fk ON rating_folder(rated_id);

CREATE TABLE IF NOT EXISTS rating_track (
    user_id CHAR(32) NOT NULL REFERENCES user(id),
    rated_id CHAR(32) NOT NULL REFERENCES track(id),
    rating INTEGER NOT NULL CHECK(rating BETWEEN 1 AND 5),
    PRIMARY KEY (user_id, rated_id)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE INDEX index_rating_track_user_id_fk ON rating_track(user_id);
CREATE INDEX index_rating_track_rated_id_fk ON rating_track(rated_id);

CREATE TABLE IF NOT EXISTS chat_message (
    id CHAR(32) PRIMARY KEY,
    user_id CHAR(32) NOT NULL REFERENCES user(id),
    time INTEGER NOT NULL,
    message VARCHAR(512) NOT NULL
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE INDEX index_chat_message_user_id_fk ON chat_message(user_id);

CREATE TABLE IF NOT EXISTS playlist (
    id CHAR(32) PRIMARY KEY,
    user_id CHAR(32) NOT NULL REFERENCES user(id),
    name VARCHAR(256) NOT NULL,
    comment VARCHAR(256),
    public BOOLEAN NOT NULL,
    created DATETIME NOT NULL,
    deezer_id VARCHAR(32),
    version INT NOT NULL DEFAULT 1,
    members_version INT NOT NULL DEFAULT 1,
    last_edited_by VARCHAR(64),
    last_edited_at DATETIME
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE INDEX index_playlist_user_id_fk ON playlist(user_id);

CREATE TABLE IF NOT EXISTS playlist_track (
    id CHAR(32) PRIMARY KEY,
    playlist_id CHAR(32) NOT NULL REFERENCES playlist(id),
    track_id CHAR(32) NOT NULL REFERENCES track(id),
    `index` INTEGER NOT NULL
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE INDEX index_playlist_track_playlist_id_fk ON playlist_track(playlist_id);
CREATE INDEX index_playlist_track_track_id_fk ON playlist_track(track_id);

CREATE TABLE IF NOT EXISTS playlist_mark (
    user_id CHAR(32) NOT NULL,
    playlist_id CHAR(32) NOT NULL,
    track_id CHAR(32),
    place INTEGER NOT NULL DEFAULT 0,
    position INTEGER NOT NULL DEFAULT 0,
    updated DATETIME NOT NULL,
    CONSTRAINT playlist_mark_user_fk FOREIGN KEY (user_id) REFERENCES user(id) ON DELETE CASCADE,
    CONSTRAINT playlist_mark_playlist_fk FOREIGN KEY (playlist_id) REFERENCES playlist(id) ON DELETE CASCADE,
    CONSTRAINT playlist_mark_track_fk FOREIGN KEY (track_id) REFERENCES track(id) ON DELETE SET NULL,
    PRIMARY KEY (user_id, playlist_id),
    INDEX index_playlist_mark_playlist_id_fk (playlist_id),
    INDEX index_playlist_mark_track_id_fk (track_id)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS playlist_share (
    id VARCHAR(24) PRIMARY KEY,
    playlist_id CHAR(32) NOT NULL,
    user_id CHAR(32) NOT NULL,
    created DATETIME NOT NULL,
    expires DATETIME,
    revoked DATETIME,
    last_used DATETIME,
    CONSTRAINT playlist_share_playlist_fk FOREIGN KEY (playlist_id) REFERENCES playlist(id) ON DELETE CASCADE,
    CONSTRAINT playlist_share_user_fk FOREIGN KEY (user_id) REFERENCES user(id) ON DELETE CASCADE,
    INDEX index_playlist_share_playlist_revoked (playlist_id, revoked),
    INDEX index_playlist_share_user_id_fk (user_id)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS track_share (
    id VARCHAR(24) PRIMARY KEY,
    track_id CHAR(32) NOT NULL,
    user_id CHAR(32) NOT NULL,
    created DATETIME NOT NULL,
    expires DATETIME,
    revoked DATETIME,
    last_used DATETIME,
    CONSTRAINT track_share_track_fk FOREIGN KEY (track_id) REFERENCES track(id) ON DELETE CASCADE,
    CONSTRAINT track_share_user_fk FOREIGN KEY (user_id) REFERENCES user(id) ON DELETE CASCADE,
    INDEX index_track_share_user_revoked (user_id, revoked),
    INDEX index_track_share_track_id_fk (track_id)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS playlist_member (
    playlist_id CHAR(32) NOT NULL,
    user_id CHAR(32) NOT NULL,
    role VARCHAR(8) NOT NULL,
    added DATETIME NOT NULL,
    CONSTRAINT playlist_member_playlist_fk FOREIGN KEY (playlist_id) REFERENCES playlist(id) ON DELETE CASCADE,
    CONSTRAINT playlist_member_user_fk FOREIGN KEY (user_id) REFERENCES user(id) ON DELETE CASCADE,
    PRIMARY KEY (playlist_id, user_id),
    INDEX index_playlist_member_user_id_fk (user_id)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS playlist_folder (
    id CHAR(32) PRIMARY KEY,
    user_id CHAR(32) NOT NULL,
    name VARCHAR(255) NOT NULL,
    position INTEGER NOT NULL DEFAULT 0,
    created DATETIME NOT NULL,
    CONSTRAINT playlist_folder_user_fk FOREIGN KEY (user_id) REFERENCES user(id) ON DELETE CASCADE,
    INDEX index_playlist_folder_user_position (user_id, position),
    INDEX index_playlist_folder_user_id_fk (user_id)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS playlist_placement (
    user_id CHAR(32) NOT NULL,
    playlist_id CHAR(32) NOT NULL,
    folder_id CHAR(32),
    position INTEGER NOT NULL DEFAULT 0,
    CONSTRAINT playlist_placement_user_fk FOREIGN KEY (user_id) REFERENCES user(id) ON DELETE CASCADE,
    CONSTRAINT playlist_placement_playlist_fk FOREIGN KEY (playlist_id) REFERENCES playlist(id) ON DELETE CASCADE,
    CONSTRAINT playlist_placement_folder_fk FOREIGN KEY (folder_id) REFERENCES playlist_folder(id) ON DELETE CASCADE,
    PRIMARY KEY (user_id, playlist_id),
    INDEX index_playlist_placement_user_folder_position (user_id, folder_id, position),
    INDEX index_playlist_placement_playlist_id_fk (playlist_id),
    INDEX index_playlist_placement_folder_id_fk (folder_id)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE TABLE meta (
    `key` VARCHAR(32) PRIMARY KEY,
    value VARCHAR(256) NOT NULL
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS radio_station (
    id CHAR(32) PRIMARY KEY,
    stream_url VARCHAR(256) NOT NULL,
    name VARCHAR(256) NOT NULL,
    homepage_url VARCHAR(256),
    created DATETIME NOT NULL
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS podcast_channel (
    id CHAR(32) PRIMARY KEY,
    user_id CHAR(32) NOT NULL REFERENCES user(id),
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
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE INDEX index_podcast_channel_user_id_fk ON podcast_channel(user_id);

CREATE TABLE IF NOT EXISTS podcast_episode (
    id CHAR(32) PRIMARY KEY,
    channel_id CHAR(32) NOT NULL REFERENCES podcast_channel(id),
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
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE INDEX index_podcast_episode_channel_id_fk ON podcast_episode(channel_id);

CREATE TABLE IF NOT EXISTS podcast_progress (
    user_id CHAR(32) NOT NULL REFERENCES user(id),
    episode_id CHAR(32) NOT NULL REFERENCES podcast_episode(id),
    position INTEGER NOT NULL,
    duration INTEGER NOT NULL,
    finished BOOLEAN NOT NULL,
    updated DATETIME NOT NULL,
    PRIMARY KEY (user_id, episode_id)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE INDEX index_podcast_progress_episode_id_fk ON podcast_progress(episode_id);

CREATE TABLE IF NOT EXISTS podcast_marker (
    id CHAR(32) PRIMARY KEY,
    user_id CHAR(32) NOT NULL REFERENCES user(id),
    episode_id CHAR(32) NOT NULL REFERENCES podcast_episode(id),
    position INTEGER NOT NULL,
    label VARCHAR(256),
    created DATETIME NOT NULL
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE INDEX index_podcast_marker_user_id_fk ON podcast_marker(user_id);
CREATE INDEX index_podcast_marker_episode_id_fk ON podcast_marker(episode_id);

CREATE TABLE IF NOT EXISTS podcast_chapter (
    id CHAR(32) PRIMARY KEY,
    episode_id CHAR(32) NOT NULL,
    idx INTEGER NOT NULL,
    start_ms INTEGER NOT NULL,
    end_ms INTEGER,
    title VARCHAR(300),
    source VARCHAR(8) NOT NULL,
    CONSTRAINT podcast_chapter_episode_fk FOREIGN KEY (episode_id) REFERENCES podcast_episode(id) ON DELETE CASCADE,
    UNIQUE INDEX index_podcast_chapter_episode_idx (episode_id, idx),
    UNIQUE INDEX index_podcast_chapter_episode_start (episode_id, start_ms)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS podcast_chapter_scan (
    episode_id CHAR(32) PRIMARY KEY,
    scanned_at DATETIME NOT NULL,
    source VARCHAR(8) NOT NULL,
    n_chapters INTEGER NOT NULL DEFAULT 0,
    error VARCHAR(200),
    CONSTRAINT podcast_chapter_scan_episode_fk FOREIGN KEY (episode_id) REFERENCES podcast_episode(id) ON DELETE CASCADE
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS podcast_transcript (
    episode_id CHAR(32) PRIMARY KEY,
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
    cancel_requested BOOLEAN NOT NULL DEFAULT FALSE,
    source VARCHAR(8) NOT NULL DEFAULT 'server',
    worker_name VARCHAR(64),
    transcript_path VARCHAR(4096),
    user_id CHAR(32),
    queued_at DATETIME,
    started_at DATETIME,
    finished_at DATETIME,
    updated DATETIME NOT NULL,
    CONSTRAINT podcast_transcript_episode_fk FOREIGN KEY (episode_id) REFERENCES podcast_episode(id) ON DELETE CASCADE,
    CONSTRAINT podcast_transcript_user_fk FOREIGN KEY (user_id) REFERENCES user(id) ON DELETE SET NULL,
    INDEX index_podcast_transcript_status (status)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS podcast_transcript_segment (
    id INTEGER NOT NULL AUTO_INCREMENT PRIMARY KEY,
    transcript_id CHAR(32) NOT NULL,
    idx INTEGER NOT NULL,
    start_ms INTEGER NOT NULL,
    end_ms INTEGER NOT NULL,
    text TEXT NOT NULL,
    search_text TEXT NOT NULL,
    CONSTRAINT podcast_transcript_segment_transcript_fk FOREIGN KEY (transcript_id) REFERENCES podcast_transcript(episode_id) ON DELETE CASCADE,
    UNIQUE INDEX index_podcast_transcript_segment_idx (transcript_id, idx),
    INDEX index_podcast_transcript_segment_start (transcript_id, start_ms)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS transcribe_worker (
    id CHAR(32) PRIMARY KEY,
    name VARCHAR(64) NOT NULL,
    kind VARCHAR(8) NOT NULL,
    token TEXT NOT NULL,
    scopes VARCHAR(32) NOT NULL DEFAULT 'transcribe',
    created DATETIME NOT NULL,
    last_seen DATETIME,
    enabled BOOLEAN NOT NULL DEFAULT true,
    revoked DATETIME
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS podcast_transcript_lease (
    episode_id CHAR(32) PRIMARY KEY,
    worker_id CHAR(32) NOT NULL,
    lease_token_hash CHAR(64) NOT NULL,
    acquired_at DATETIME NOT NULL,
    expires_at DATETIME NOT NULL,
    heartbeat_at DATETIME NOT NULL,
    chunk_start_ms INTEGER NOT NULL DEFAULT 0,
    attempts INTEGER NOT NULL DEFAULT 0,
    last_error VARCHAR(200),
    CONSTRAINT podcast_transcript_lease_episode_fk FOREIGN KEY (episode_id) REFERENCES podcast_transcript(episode_id) ON DELETE CASCADE,
    CONSTRAINT podcast_transcript_lease_worker_fk FOREIGN KEY (worker_id) REFERENCES transcribe_worker(id) ON DELETE CASCADE,
    INDEX index_transcribe_lease_expires (expires_at),
    INDEX index_transcribe_lease_worker (worker_id)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS track_analysis (
    track_id CHAR(32) NOT NULL PRIMARY KEY REFERENCES track(id),
    version INTEGER NOT NULL DEFAULT 0,
    analyzed DATETIME NOT NULL,
    bpm DOUBLE,
    bpm_confidence DOUBLE NOT NULL DEFAULT 0,
    bpm_source VARCHAR(16),
    style VARCHAR(64),
    style_confidence DOUBLE NOT NULL DEFAULT 0,
    archetype VARCHAR(16),
    embed_version INTEGER NOT NULL DEFAULT 0,
    decided_head VARCHAR(40),
    data TEXT
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS genre_tag (
    id INTEGER NOT NULL AUTO_INCREMENT PRIMARY KEY,
    name VARCHAR(48) NOT NULL UNIQUE,
    color VARCHAR(16),
    archetype VARCHAR(16),
    created DATETIME NOT NULL
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS track_tag (
    track_id CHAR(32) NOT NULL REFERENCES track(id),
    tag_id INTEGER NOT NULL REFERENCES genre_tag(id),
    created DATETIME NOT NULL,
    PRIMARY KEY (track_id, tag_id)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE INDEX index_track_tag_tag_id_fk ON track_tag(tag_id);
CREATE TABLE IF NOT EXISTS genre_model (
    id INTEGER NOT NULL AUTO_INCREMENT PRIMARY KEY,
    version INTEGER NOT NULL DEFAULT 1,
    created DATETIME NOT NULL,
    active BOOLEAN NOT NULL DEFAULT true,
    kind VARCHAR(16) NOT NULL DEFAULT 'linear',
    hidden INTEGER NOT NULL DEFAULT 0,
    labels MEDIUMTEXT NOT NULL,
    weights LONGTEXT NOT NULL,
    metrics LONGTEXT,
    dim INTEGER NOT NULL DEFAULT 1280
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS track_artist (
    track_id CHAR(32) NOT NULL REFERENCES track(id),
    artist_id CHAR(32) NOT NULL REFERENCES artist(id),
    role VARCHAR(32) NOT NULL,
    position INTEGER NOT NULL,
    PRIMARY KEY (track_id, artist_id)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE INDEX index_track_artist_artist_id_fk ON track_artist(artist_id);

CREATE TABLE IF NOT EXISTS remote_link (
    id VARCHAR(24) PRIMARY KEY,
    user_id CHAR(32) NOT NULL,
    level VARCHAR(8) NOT NULL,
    device VARCHAR(40) NOT NULL,
    device_name VARCHAR(64),
    label VARCHAR(64),
    created DATETIME NOT NULL,
    expires DATETIME,
    revoked DATETIME,
    last_used DATETIME,
    CONSTRAINT remote_link_user_fk FOREIGN KEY (user_id) REFERENCES user(id) ON DELETE CASCADE
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE INDEX index_remote_link_user_id_fk ON remote_link(user_id);

CREATE TABLE IF NOT EXISTS player_device (
    id VARCHAR(64) PRIMARY KEY,
    user_id CHAR(32) NOT NULL,
    device VARCHAR(40) NOT NULL,
    name VARCHAR(64),
    label VARCHAR(64) NOT NULL,
    kind VARCHAR(8) NOT NULL,
    seen DATETIME NOT NULL,
    INDEX index_player_device_user_id_fk (user_id),
    CONSTRAINT player_device_user_fk FOREIGN KEY (user_id) REFERENCES user(id) ON DELETE CASCADE
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS cast_link (
    id VARCHAR(24) PRIMARY KEY,
    user_id CHAR(32) NOT NULL,
    name VARCHAR(64),
    view VARCHAR(12) NOT NULL,
    quality VARCHAR(12) NOT NULL,
    created DATETIME NOT NULL,
    expires DATETIME,
    revoked DATETIME,
    last_used DATETIME,
    INDEX index_cast_link_user_id_fk (user_id),
    CONSTRAINT cast_link_user_fk FOREIGN KEY (user_id) REFERENCES user(id) ON DELETE CASCADE
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS service_link (
    user_id CHAR(32) NOT NULL,
    service VARCHAR(16) NOT NULL,
    account VARCHAR(128),
    data TEXT NOT NULL,
    updated DATETIME NOT NULL,
    PRIMARY KEY (user_id, service),
    CONSTRAINT service_link_user_fk FOREIGN KEY (user_id) REFERENCES user(id) ON DELETE CASCADE
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS starred_playlist (
    user_id CHAR(32) NOT NULL REFERENCES user(id),
    starred_id CHAR(32) NOT NULL REFERENCES playlist(id),
    date DATETIME NOT NULL,
    PRIMARY KEY (user_id, starred_id)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE INDEX index_starred_playlist_user_id_fk ON starred_playlist(user_id);
CREATE INDEX index_starred_playlist_starred_id_fk ON starred_playlist(starred_id);

CREATE TABLE IF NOT EXISTS track_neighbor (
    track_id CHAR(32) NOT NULL,
    neighbor_id CHAR(32) NOT NULL,
    score DOUBLE NOT NULL,
    `rank` INTEGER NOT NULL,
    PRIMARY KEY (track_id, neighbor_id),
    CONSTRAINT track_neighbor_track_fk FOREIGN KEY (track_id) REFERENCES track(id) ON DELETE CASCADE,
    CONSTRAINT track_neighbor_neighbor_fk FOREIGN KEY (neighbor_id) REFERENCES track(id) ON DELETE CASCADE
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE INDEX index_track_neighbor_track_id_rank ON track_neighbor(track_id, `rank`);
CREATE INDEX index_track_neighbor_neighbor_id_fk ON track_neighbor(neighbor_id);

CREATE TABLE IF NOT EXISTS track_enrichment (
    track_id CHAR(32) NOT NULL PRIMARY KEY,
    status VARCHAR(16) NOT NULL,
    method VARCHAR(16) NOT NULL,
    mbid VARCHAR(36),
    tried DATETIME NOT NULL,
    error VARCHAR(255),
    CONSTRAINT track_enrichment_track_fk FOREIGN KEY (track_id) REFERENCES track(id) ON DELETE CASCADE
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

-- Several sources for one title: see schema/migration/mysql/20261020.sql.
CREATE TABLE IF NOT EXISTS track_source (
    track_id CHAR(32) NOT NULL,
    provider VARCHAR(16) NOT NULL,
    ref VARCHAR(128) NOT NULL,
    quality SMALLINT,
    fmt VARCHAR(8),
    bitrate INTEGER,
    added DATETIME NOT NULL,
    seen DATETIME,
    unavailable DATETIME,
    PRIMARY KEY (provider, ref),
    INDEX index_track_source_track_id_fk (track_id),
    CONSTRAINT track_source_track_fk FOREIGN KEY (track_id) REFERENCES track(id) ON DELETE CASCADE
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS entity_ref (
    kind VARCHAR(8) NOT NULL,
    provider VARCHAR(16) NOT NULL,
    ref VARCHAR(128) NOT NULL,
    entity CHAR(32) NOT NULL,
    PRIMARY KEY (kind, provider, ref),
    INDEX index_entity_ref_kind_entity (kind, entity)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS provider_account (
    id CHAR(32) PRIMARY KEY,
    provider VARCHAR(16) NOT NULL,
    user_id CHAR(32),
    label VARCHAR(64),
    secret TEXT,
    mode VARCHAR(16),
    options TEXT,
    status VARCHAR(12) NOT NULL,
    checked DATETIME,
    created DATETIME NOT NULL,
    UNIQUE (provider, user_id),
    CONSTRAINT provider_account_user_fk FOREIGN KEY (user_id) REFERENCES user(id) ON DELETE CASCADE
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS genre_parent (
    child INTEGER NOT NULL,
    parent INTEGER NOT NULL,
    weight FLOAT NOT NULL DEFAULT 1,
    PRIMARY KEY (child, parent),
    INDEX index_genre_parent_parent_fk (parent),
    CONSTRAINT genre_parent_child_fk FOREIGN KEY (child) REFERENCES genre_tag(id) ON DELETE CASCADE,
    CONSTRAINT genre_parent_parent_fk FOREIGN KEY (parent) REFERENCES genre_tag(id) ON DELETE CASCADE
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS genre_alias (
    name VARCHAR(48) NOT NULL PRIMARY KEY,
    genre INTEGER NOT NULL,
    INDEX index_genre_alias_genre_fk (genre),
    CONSTRAINT genre_alias_genre_fk FOREIGN KEY (genre) REFERENCES genre_tag(id) ON DELETE CASCADE
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS artist_watch (
    provider VARCHAR(16) NOT NULL,
    ref VARCHAR(128) NOT NULL,
    name VARCHAR(255) NOT NULL,
    picture VARCHAR(512),
    checked DATETIME,
    linked DATETIME,
    added DATETIME NOT NULL,
    PRIMARY KEY (provider, ref)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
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
    PRIMARY KEY (provider, ref),
    INDEX index_artist_release_artist (provider, artist_ref, released),
    INDEX index_artist_release_released (released)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS artist_link (
    provider VARCHAR(16) NOT NULL,
    artist_ref VARCHAR(128) NOT NULL,
    other_ref VARCHAR(128) NOT NULL,
    other_name VARCHAR(255) NOT NULL,
    other_picture VARCHAR(512),
    score FLOAT NOT NULL,
    pos INTEGER NOT NULL,
    fetched DATETIME NOT NULL,
    fans INTEGER,
    source VARCHAR(16),
    PRIMARY KEY (provider, artist_ref, other_ref),
    INDEX index_artist_link_other (provider, other_ref)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS artist_match (
    kind VARCHAR(16) NOT NULL,
    name_key VARCHAR(191) NOT NULL,
    value VARCHAR(128),
    fans INTEGER,
    checked DATETIME NOT NULL,
    PRIMARY KEY (kind, name_key)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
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
    PRIMARY KEY (provider, ref),
    INDEX index_artist_top_artist (provider, artist_ref, pos)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS user_taste (
    user_id CHAR(32) NOT NULL,
    discovery FLOAT NOT NULL DEFAULT 0.35,
    releases_seen DATETIME,
    updated DATETIME,
    energy FLOAT,
    CONSTRAINT user_taste_user_fk FOREIGN KEY (user_id) REFERENCES user(id) ON DELETE CASCADE,
    PRIMARY KEY (user_id)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS artist_mute (
    user_id CHAR(32) NOT NULL,
    provider VARCHAR(16) NOT NULL,
    ref VARCHAR(128) NOT NULL,
    created DATETIME NOT NULL,
    CONSTRAINT artist_mute_user_fk FOREIGN KEY (user_id) REFERENCES user(id) ON DELETE CASCADE,
    PRIMARY KEY (user_id, provider, ref)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS user_group (
    id CHAR(32) PRIMARY KEY,
    name VARCHAR(64) NOT NULL UNIQUE,
    created DATETIME NOT NULL
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS user_group_member (
    group_id CHAR(32) NOT NULL,
    user_id CHAR(32) NOT NULL,
    CONSTRAINT user_group_member_group_fk FOREIGN KEY (group_id) REFERENCES user_group(id) ON DELETE CASCADE,
    CONSTRAINT user_group_member_user_fk FOREIGN KEY (user_id) REFERENCES user(id) ON DELETE CASCADE,
    PRIMARY KEY (group_id, user_id),
    INDEX index_user_group_member_user_id_fk (user_id)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS provider_grant (
    provider VARCHAR(16) NOT NULL,
    account VARCHAR(36) NOT NULL,
    feature VARCHAR(16) NOT NULL,
    subject VARCHAR(40) NOT NULL,
    PRIMARY KEY (provider, account, feature, subject)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS listen_event (
    id INTEGER NOT NULL AUTO_INCREMENT PRIMARY KEY,
    user_id CHAR(32) NOT NULL,
    track_id CHAR(32) NOT NULL,
    at DATETIME NOT NULL,
    listened INTEGER NOT NULL DEFAULT 0,
    outcome INTEGER NOT NULL DEFAULT 0,
    source VARCHAR(16),
    CONSTRAINT listen_event_user_fk FOREIGN KEY (user_id) REFERENCES user(id) ON DELETE CASCADE,
    CONSTRAINT listen_event_track_fk FOREIGN KEY (track_id) REFERENCES track(id) ON DELETE CASCADE,
    INDEX index_listen_event_user_at (user_id, at),
    INDEX index_listen_event_user_track (user_id, track_id)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS library_item (
    account VARCHAR(36) NOT NULL,
    kind VARCHAR(12) NOT NULL,
    ref VARCHAR(64) NOT NULL,
    excluded BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY (account, kind, ref)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS track_credit (
    id INTEGER NOT NULL AUTO_INCREMENT PRIMARY KEY,
    track_id CHAR(32) NOT NULL,
    source VARCHAR(16) NOT NULL,
    role VARCHAR(40) NOT NULL,
    name VARCHAR(160) NOT NULL,
    name_key VARCHAR(160) NOT NULL,
    position INTEGER NOT NULL DEFAULT 0,
    CONSTRAINT track_credit_track_fk FOREIGN KEY (track_id) REFERENCES track(id) ON DELETE CASCADE,
    INDEX index_track_credit_track_source (track_id, source),
    INDEX index_track_credit_name_key (name_key)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS track_dislike (
    user_id CHAR(32) NOT NULL,
    track_id CHAR(32) NOT NULL,
    created DATETIME NOT NULL,
    CONSTRAINT track_dislike_user_fk FOREIGN KEY (user_id) REFERENCES user(id) ON DELETE CASCADE,
    CONSTRAINT track_dislike_track_fk FOREIGN KEY (track_id) REFERENCES track(id) ON DELETE CASCADE,
    PRIMARY KEY (user_id, track_id)
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS discovery (
    id INTEGER NOT NULL AUTO_INCREMENT PRIMARY KEY,
    deezer_id VARCHAR(20) NOT NULL UNIQUE,
    state VARCHAR(10) NOT NULL DEFAULT 'new',
    target VARCHAR(48) NOT NULL,
    style VARCHAR(48),
    confidence DOUBLE NOT NULL DEFAULT 0,
    bpm DOUBLE,
    found DATETIME NOT NULL,
    payload TEXT
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE INDEX index_discovery_state ON discovery(state);

CREATE TABLE IF NOT EXISTS lan_device (
    id CHAR(24) PRIMARY KEY,
    user_id CHAR(32) NOT NULL,
    pubkey CHAR(64) NOT NULL,
    name VARCHAR(64) NOT NULL,
    platform VARCHAR(16) NOT NULL,
    created DATETIME NOT NULL,
    last_seen DATETIME NOT NULL,
    not_after DATETIME NOT NULL,
    revoked DATETIME,
    UNIQUE INDEX index_lan_device_pubkey (pubkey),
    INDEX index_lan_device_user (user_id),
    CONSTRAINT lan_device_user_fk FOREIGN KEY (user_id) REFERENCES user(id) ON DELETE CASCADE
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS lan_device_key (
    pubkey CHAR(64) PRIMARY KEY,
    device_id CHAR(24) NOT NULL,
    not_after DATETIME NOT NULL,
    INDEX index_lan_device_key_device (device_id),
    CONSTRAINT lan_device_key_device_fk FOREIGN KEY (device_id) REFERENCES lan_device(id) ON DELETE CASCADE
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS lan_friend (
    owner_id CHAR(32) NOT NULL,
    friend_id CHAR(32) NOT NULL,
    share_all BOOLEAN NOT NULL DEFAULT FALSE,
    created DATETIME NOT NULL,
    PRIMARY KEY (owner_id, friend_id),
    CONSTRAINT lan_friend_owner_fk FOREIGN KEY (owner_id) REFERENCES user(id) ON DELETE CASCADE,
    CONSTRAINT lan_friend_friend_fk FOREIGN KEY (friend_id) REFERENCES user(id) ON DELETE CASCADE
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS lan_friend_playlist (
    owner_id CHAR(32) NOT NULL,
    friend_id CHAR(32) NOT NULL,
    playlist_id CHAR(32) NOT NULL,
    PRIMARY KEY (owner_id, friend_id, playlist_id),
    CONSTRAINT lan_friend_playlist_owner_fk FOREIGN KEY (owner_id) REFERENCES user(id) ON DELETE CASCADE,
    CONSTRAINT lan_friend_playlist_friend_fk FOREIGN KEY (friend_id) REFERENCES user(id) ON DELETE CASCADE,
    CONSTRAINT lan_friend_playlist_playlist_fk FOREIGN KEY (playlist_id) REFERENCES playlist(id) ON DELETE CASCADE
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS sound_preset (
    user_id CHAR(32) NOT NULL,
    id VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    name VARCHAR(80) NOT NULL,
    at BIGINT NOT NULL,
    gone BOOLEAN NOT NULL DEFAULT FALSE,
    fav BOOLEAN NOT NULL DEFAULT FALSE,
    data TEXT NOT NULL,
    PRIMARY KEY (user_id, id),
    CONSTRAINT sound_preset_user_fk FOREIGN KEY (user_id) REFERENCES user(id) ON DELETE CASCADE
) DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
