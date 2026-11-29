PRAGMA foreign_keys = ON;

CREATE TABLE apps (
  app_id TEXT PRIMARY KEY,
  name TEXT NOT NULL,
  package_name TEXT NOT NULL,
  created_at INTEGER NOT NULL
);

CREATE TABLE channels (
  app_id TEXT NOT NULL REFERENCES apps(app_id),
  channel TEXT NOT NULL,
  min_supported_version_code INTEGER NOT NULL DEFAULT 0,
  config_version INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (app_id, channel)
);

CREATE TABLE releases (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  app_id TEXT NOT NULL REFERENCES apps(app_id),
  channel TEXT NOT NULL,
  version_code INTEGER NOT NULL CHECK(version_code > 0),
  version_name TEXT NOT NULL,
  apk_file TEXT NOT NULL DEFAULT '',
  apk_url TEXT NOT NULL DEFAULT '',
  apk_size INTEGER NOT NULL DEFAULT 0,
  apk_sha256 TEXT NOT NULL,
  release_note TEXT NOT NULL DEFAULT '',
  rollout_percent INTEGER NOT NULL DEFAULT 0 CHECK(rollout_percent BETWEEN 0 AND 100),
  min_sdk INTEGER NOT NULL DEFAULT 24,
  enabled INTEGER NOT NULL DEFAULT 1 CHECK(enabled IN (0, 1)),
  published_at INTEGER NOT NULL,
  UNIQUE(app_id, channel, version_code)
);

CREATE TABLE patches (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  app_id TEXT NOT NULL REFERENCES apps(app_id),
  channel TEXT NOT NULL,
  target_version_code INTEGER NOT NULL CHECK(target_version_code > 0),
  patch_version INTEGER NOT NULL CHECK(patch_version > 0),
  patch_file TEXT NOT NULL DEFAULT '',
  patch_url TEXT NOT NULL DEFAULT '',
  patch_size INTEGER NOT NULL DEFAULT 0,
  patch_sha256 TEXT NOT NULL,
  note TEXT NOT NULL DEFAULT '',
  rollout_percent INTEGER NOT NULL DEFAULT 0 CHECK(rollout_percent BETWEEN 0 AND 100),
  enabled INTEGER NOT NULL DEFAULT 1 CHECK(enabled IN (0, 1)),
  published_at INTEGER NOT NULL,
  UNIQUE(app_id, channel, target_version_code, patch_version)
);

CREATE TABLE remote_config (
  app_id TEXT NOT NULL REFERENCES apps(app_id),
  channel TEXT NOT NULL,
  key TEXT NOT NULL,
  value TEXT NOT NULL,
  min_version_code INTEGER,
  max_version_code INTEGER,
  PRIMARY KEY(app_id, channel, key)
);
