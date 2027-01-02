-- One row per sync code. Only a fingerprint (SHA-256) of the code is stored, never the code itself.
CREATE TABLE IF NOT EXISTS households (
  hid INTEGER PRIMARY KEY, code TEXT NOT NULL UNIQUE, seq INTEGER NOT NULL DEFAULT 0,
  created INTEGER NOT NULL, used INTEGER NOT NULL, bytes INTEGER NOT NULL DEFAULT 0, revoked INTEGER NOT NULL DEFAULT 0
);
-- One row per favourite, resume point, setting… c = when it changed, x = deleted, seq = order of arrival.
CREATE TABLE IF NOT EXISTS records (
  hid INTEGER NOT NULL, k TEXT NOT NULL, v TEXT, c INTEGER NOT NULL, x INTEGER NOT NULL DEFAULT 0, seq INTEGER NOT NULL,
  PRIMARY KEY (hid, k)
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS records_seq ON records (hid, seq);
