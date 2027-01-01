CREATE TABLE IF NOT EXISTS catalog_meta (id INTEGER PRIMARY KEY CHECK(id=1), generation INTEGER NOT NULL);
INSERT OR IGNORE INTO catalog_meta(id,generation) VALUES(1,0);
CREATE TABLE IF NOT EXISTS files (
    rid INTEGER PRIMARY KEY,
    doc_id TEXT NOT NULL UNIQUE,
    parent_id TEXT NOT NULL,
    path TEXT NOT NULL,
    title TEXT NOT NULL,
    size INTEGER NOT NULL DEFAULT 0,
    modified INTEGER NOT NULL DEFAULT 0,
    generation INTEGER NOT NULL,
    status INTEGER NOT NULL DEFAULT 0,
    channels INTEGER NOT NULL DEFAULT 0,
    duration INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS files_title ON files(title,rid);
CREATE INDEX IF NOT EXISTS files_parent_title ON files(parent_id,title,rid);
CREATE INDEX IF NOT EXISTS files_duration ON files(generation,duration,rid);
CREATE INDEX IF NOT EXISTS files_pending ON files(generation,status,rid);
CREATE TABLE IF NOT EXISTS folders (doc_id TEXT PRIMARY KEY, path TEXT NOT NULL, rank INTEGER NOT NULL, done INTEGER NOT NULL DEFAULT 0);
CREATE INDEX IF NOT EXISTS folders_pending ON folders(done,rank DESC,doc_id);

CREATE TABLE IF NOT EXISTS batch_outputs (rid INTEGER PRIMARY KEY, duration INTEGER NOT NULL);
CREATE INDEX IF NOT EXISTS batch_outputs_duration ON batch_outputs(duration,rid);

CREATE TABLE IF NOT EXISTS match_hints (source_uri TEXT PRIMARY KEY, dest_id TEXT NOT NULL, touched INTEGER NOT NULL);
CREATE INDEX IF NOT EXISTS match_hints_touched ON match_hints(touched DESC,source_uri);

CREATE INDEX IF NOT EXISTS files_stamp ON files(generation,size,modified,rid);
CREATE TABLE IF NOT EXISTS source_receipts (
    source_key TEXT NOT NULL, dest_id TEXT NOT NULL, size INTEGER NOT NULL, modified INTEGER NOT NULL, touched INTEGER NOT NULL,
    PRIMARY KEY(source_key,dest_id)
);
CREATE INDEX IF NOT EXISTS source_receipts_key ON source_receipts(source_key,touched DESC,dest_id);
CREATE INDEX IF NOT EXISTS source_receipts_touched ON source_receipts(touched DESC,source_key,dest_id);
