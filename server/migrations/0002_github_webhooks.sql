CREATE TABLE github_integrations (
  app_id TEXT PRIMARY KEY NOT NULL REFERENCES apps(app_id),
  repository TEXT NOT NULL,
  secret TEXT NOT NULL,
  enabled INTEGER NOT NULL DEFAULT 0 CHECK(enabled IN (0, 1)),
  release_channel TEXT NOT NULL DEFAULT 'release',
  prerelease_channel TEXT NOT NULL DEFAULT 'beta',
  rollout_percent INTEGER NOT NULL DEFAULT 0 CHECK(rollout_percent BETWEEN 0 AND 100),
  revision TEXT NOT NULL
);

CREATE TABLE github_deliveries (
  app_id TEXT NOT NULL REFERENCES apps(app_id),
  delivery_id TEXT NOT NULL,
  payload_sha256 TEXT NOT NULL,
  release_tag TEXT NOT NULL,
  status TEXT NOT NULL CHECK(status IN ('synced', 'failed')),
  message TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  PRIMARY KEY (app_id, delivery_id)
);

CREATE INDEX github_deliveries_recent ON github_deliveries(app_id, created_at DESC);
