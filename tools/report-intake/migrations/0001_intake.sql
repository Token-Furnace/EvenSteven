CREATE TABLE reports (
  receipt TEXT PRIMARY KEY,
  submission_id TEXT NOT NULL,
  key_id TEXT NOT NULL,
  text_hash TEXT NOT NULL,
  text TEXT NOT NULL,
  -- Contact address the person typed, or NULL. Not redacted; deleted with the row.
  email TEXT,
  created_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  UNIQUE (key_id, submission_id)
);
CREATE INDEX reports_expiry ON reports (expires_at);

CREATE TABLE used_challenges (hash TEXT PRIMARY KEY, expires_at INTEGER NOT NULL) WITHOUT ROWID;
CREATE INDEX used_challenges_expiry ON used_challenges (expires_at);

CREATE TABLE counters (
  day INTEGER NOT NULL,
  scope TEXT NOT NULL,
  n INTEGER NOT NULL,
  PRIMARY KEY (day, scope)
) WITHOUT ROWID;

CREATE TABLE blocked_keys (key_id TEXT PRIMARY KEY, blocked_at INTEGER NOT NULL) WITHOUT ROWID;

-- The off switch: any value other than 'on' closes the intake at once.
CREATE TABLE settings (name TEXT PRIMARY KEY, value TEXT NOT NULL) WITHOUT ROWID;
INSERT INTO settings VALUES ('intake', 'on');
