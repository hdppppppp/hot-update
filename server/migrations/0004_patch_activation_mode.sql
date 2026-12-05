ALTER TABLE patches ADD COLUMN activation_mode TEXT NOT NULL DEFAULT 'immediate'
  CHECK(activation_mode IN ('immediate', 'restart'));
