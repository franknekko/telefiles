-- Telefiles Web: anonymous usage statistics and error reports (no phone numbers, names, files or messages).
-- uid: a hash of the Telegram user id (the id itself is never sent); dev: a random id per browser.
CREATE TABLE IF NOT EXISTS users (
  uid TEXT PRIMARY KEY,
  first_seen INTEGER NOT NULL,   -- ms
  last_seen INTEGER NOT NULL,    -- ms
  active_sec INTEGER NOT NULL DEFAULT 0,
  platform TEXT,
  version TEXT
);
CREATE TABLE IF NOT EXISTS days (
  uid TEXT NOT NULL,
  day INTEGER NOT NULL,          -- days since 1970
  active_sec INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (uid, day)
);
CREATE TABLE IF NOT EXISTS events (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  ts INTEGER NOT NULL,
  uid TEXT,
  dev TEXT,
  kind TEXT NOT NULL,            -- error | hang | flood | stream
  msg TEXT NOT NULL,
  detail TEXT,
  version TEXT,
  platform TEXT
);
CREATE INDEX IF NOT EXISTS events_ts ON events (ts);
CREATE INDEX IF NOT EXISTS events_msg ON events (kind, msg);
