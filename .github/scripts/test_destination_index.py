"""Run the actual Android catalog SQL on an on-disk million-track SQLite database."""
import pathlib
import re
import sqlite3
import tempfile
import time
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]
SCHEMA = (ROOT / "app/src/main/assets/destination-index.sql").read_text()
CODE = (ROOT / "app/src/main/java/app/wavefold/converter/DestinationCatalog.kt").read_text()

def query(name):
    value = re.search(fr'const val {name}="([^"]+)"', CODE).group(1)
    for child in ("COLUMNS","PAGE"):
        if "$"+child in value:
            m = re.search(fr'const val {child}=(?:"([^"]+)"|(\d+))',CODE)
            value=value.replace("$"+child,m.group(1) or m.group(2))
    return value

class DestinationIndexTest(unittest.TestCase):
    def test_android_schema_execution_and_partial_beta13_upgrade(self):
        # The JVM test asserts the actual CatalogSchema output matches this DDL
        # sequence. Execute each statement separately, exactly as Android does,
        # rather than executescript (which masked the beta.13 startup failure).
        statements=[q.strip() for q in "\n".join(line for line in SCHEMA.splitlines() if not line.lstrip().startswith("--")).split(";") if q.strip()]
        self.assertEqual(len(statements),24)
        def install(db):
            with db:
                for stmt in statements: db.execute(stmt)
        with tempfile.TemporaryDirectory() as folder:
            db=sqlite3.connect(pathlib.Path(folder)/"old.db")
            # Reproduce the shipped beta.13 split until its syntax error, retaining
            # the earlier tables exactly as on a failed Android initialization.
            with self.assertRaisesRegex(sqlite3.OperationalError,"near \"stamps\"|near \".*\"|syntax error"):
                for stmt in SCHEMA.split(";"):
                    if stmt.strip(): db.execute(stmt.strip())
            db.commit()
            db.execute(query("INSERT_DOCUMENT"),("old","album","Artist/old.mp3","old",123,456,1))
            db.commit()
            install(db)
            install(db)  # subsequent startup is idempotent
            self.assertEqual(db.execute("SELECT doc_id FROM files").fetchall(),[("old",)])
            self.assertEqual(db.execute("SELECT COUNT(*) FROM verified_content").fetchone(),(0,))
            db.close()
        db=sqlite3.connect(":memory:")
        install(db)
        self.assertEqual(db.execute("SELECT generation FROM catalog_meta WHERE id=1").fetchone(),(0,))
        self.assertEqual(db.execute("SELECT COUNT(*) FROM verified_content").fetchone(),(0,))
        db.close()

    def test_stamp_refresh_keeps_only_reliable_unchanged_headers(self):
        conn=sqlite3.connect(":memory:")
        conn.executescript(SCHEMA)
        update=re.search(r'const val UPDATE_DOCUMENT="""(.*?)"""',CODE,re.S).group(1)
        ins=query("INSERT_DOCUMENT")
        conn.execute(ins,("id","a","Artist/song.mp3","song",1000,123,1))
        conn.execute("UPDATE files SET channels=2,duration=123456000,status=1 WHERE doc_id='id'")
        conn.execute(update,(1000,123,"b","Moved/renamed.mp3","renamed",1000,123,2,"id"))
        self.assertEqual(conn.execute("SELECT status,channels,duration,generation FROM files").fetchone(),(1,2,123456000,2))
        conn.execute(update,(1001,123,"b","Moved/renamed.mp3","renamed",1001,123,3,"id"))
        self.assertEqual(conn.execute("SELECT status,duration,generation FROM files").fetchone(),(0,0,3))
        conn.execute("UPDATE files SET status=2")
        conn.execute(update,(1001,123,"b","Moved/renamed.mp3","renamed",1001,123,4,"id"))
        self.assertEqual(conn.execute("SELECT status FROM files").fetchone(),(0,))
        conn.execute("UPDATE files SET status=1,duration=10")
        conn.execute(update,(1001,0,"b","Moved/renamed.mp3","renamed",1001,0,5,"id"))
        self.assertEqual(conn.execute("SELECT status,duration FROM files").fetchone(),(0,0))
        conn.close()

    def test_unchanged_generation_touch_only_reuses_exact_stable_rows(self):
        db=sqlite3.connect(":memory:")
        db.executescript(SCHEMA)
        db.execute(query("INSERT_DOCUMENT"),("d","a","Artist/song.mp3","song",1000,123,1))
        db.execute("UPDATE files SET status=1,channels=2,duration=10000000")
        touch=query("TOUCH_UNCHANGED")
        self.assertEqual(db.execute(touch,(2,"d","a","Artist/song.mp3",1000,123)).rowcount,1)
        self.assertEqual(db.execute("SELECT status,channels,duration,generation FROM files").fetchone(),(1,2,10000000,2))
        for parent,path,size,mtime in (("b","Artist/song.mp3",1000,123),("a","Artist/new.mp3",1000,123),("a","Artist/song.mp3",1001,123),("a","Artist/song.mp3",1000,124),("a","Artist/song.mp3",1000,0)):
            self.assertEqual(db.execute(touch,(3,"d",parent,path,size,mtime)).rowcount,0)
        db.execute("UPDATE files SET status=2")
        self.assertEqual(db.execute(touch,(3,"d","a","Artist/song.mp3",1000,123)).rowcount,0)
        db.execute(query("PRUNE_STALE_BEFORE"),(3,))
        db.execute(query("PRUNE_STALE_AFTER"),(3,))
        self.assertEqual(db.execute("SELECT COUNT(*) FROM files").fetchone(),(0,))
        db.close()

    def test_verified_content_receipt_is_versioned_scoped_and_bounded(self):
        db=sqlite3.connect(":memory:")
        db.executescript(SCHEMA)
        db.execute("INSERT INTO verified_content VALUES('key','target',1,?, ?,1)",("a"*64,"b"*64))
        self.assertEqual(db.execute(query("PROOF_LOOKUP"),("key","target",1)).fetchone(),("a"*64,"b"*64))
        self.assertEqual(db.execute(query("PROOF_SOURCE_LOOKUP"),("key",1)).fetchall(),[("a"*64,"b"*64)])
        for args in (("key","other",1),("other","target",1),("key","target",2)):
            self.assertIsNone(db.execute(query("PROOF_LOOKUP"),args).fetchone())
        db.executemany("INSERT INTO verified_content VALUES(?,?,1,?,?,?)",((f"src{i}",f"dst{i}","a"*64,"b"*64,i+2) for i in range(26000)))
        db.execute(query("PRUNE_PROOFS"))
        self.assertEqual(db.execute("SELECT COUNT(*) FROM verified_content").fetchone(),(25000,))
        self.assertIsNone(db.execute(query("PROOF_LOOKUP"),("key","target",1)).fetchone())
        db.close()

    def test_directory_frontier_is_disk_backed_ranked_and_resumable(self):
        with tempfile.TemporaryDirectory() as folder:
            path=pathlib.Path(folder)/"catalog.db"
            db=sqlite3.connect(path)
            db.executescript(SCHEMA)
            db.execute("INSERT INTO folders(doc_id,path,rank) VALUES('root','',0)")
            db.execute("UPDATE folders SET done=1 WHERE doc_id='root'")
            db.executemany("INSERT OR IGNORE INTO folders(doc_id,path,rank) VALUES(?,?,?)",
                ((f"a{i}",f"Artist {i}/",0) for i in range(50000)))
            db.execute("INSERT OR IGNORE INTO folders(doc_id,path,rank) VALUES('wanted','Artist/Album/',1000)")
            db.execute("INSERT OR IGNORE INTO folders(doc_id,path,rank) VALUES('wanted','alias/',0)")
            db.commit()
            self.assertEqual(db.execute(query("NEXT_DIRECTORY")).fetchone(),("wanted","Artist/Album/"))
            db.execute("UPDATE folders SET done=1 WHERE doc_id='wanted'")
            db.commit();db.close()
            db=sqlite3.connect(path)
            self.assertEqual(db.execute("SELECT COUNT(*) FROM folders WHERE done=0").fetchone()[0],50000)
            self.assertNotEqual(db.execute(query("NEXT_DIRECTORY")).fetchone()[0],"wanted")
            self.assertTrue(any("folders_pending" in str(r) for r in db.execute("EXPLAIN QUERY PLAN "+query("NEXT_DIRECTORY"))))
            db.close()

    def test_positive_match_hints_are_bounded_and_scoped_to_catalog(self):
        conn=sqlite3.connect(":memory:")
        conn.executescript(SCHEMA)
        conn.executemany("INSERT INTO match_hints(source_uri,dest_id,touched) VALUES(?,?,?)",
            ((f"source:{i}",f"dest:{i}",i) for i in range(26000)))
        conn.execute("DELETE FROM match_hints WHERE source_uri IN (SELECT source_uri FROM match_hints ORDER BY touched DESC,source_uri LIMIT -1 OFFSET 25000)")
        self.assertEqual(conn.execute("SELECT COUNT(*) FROM match_hints").fetchone()[0],25000)
        self.assertIsNone(conn.execute("SELECT dest_id FROM match_hints WHERE source_uri='source:0'").fetchone())
        self.assertEqual(conn.execute("SELECT dest_id FROM match_hints WHERE source_uri='source:25999'").fetchone(),("dest:25999",))
        conn.close()

    def test_conversion_receipt_points_to_current_moved_file_by_stamp(self):
        conn=sqlite3.connect(":memory:")
        conn.executescript(SCHEMA)
        conn.execute("INSERT INTO source_receipts(source_key,dest_id,size,modified,touched) VALUES('flac:key','old-location',123,456,1)")
        conn.execute("INSERT INTO files(doc_id,parent_id,path,title,size,modified,generation,status,channels,duration) VALUES('new-location','b','Moved/title.mp3','title',123,456,2,1,2,10000000)")
        receipt=conn.execute(query("RECEIPTS"),("flac:key",)).fetchall()
        self.assertEqual(receipt,[("old-location",123,456)])
        self.assertEqual([r[1] for r in conn.execute(query("BY_STAMP"),(2,123,456))],["new-location"])
        self.assertTrue(any("files_stamp" in str(r) for r in conn.execute("EXPLAIN QUERY PLAN "+query("BY_STAMP"),(2,123,456))))
        conn.executemany("INSERT INTO source_receipts(source_key,dest_id,size,modified,touched) VALUES(?,?,?,?,?)",
            ((f"key:{i}",f"dest:{i}",123,456,i+2) for i in range(26000)))
        conn.execute(query("PRUNE_RECEIPTS"))
        self.assertEqual(conn.execute("SELECT COUNT(*) FROM source_receipts").fetchone()[0],25000)
        conn.close()

    def test_persistent_prefix_cache_and_rejections_are_versioned_stamp_bound_and_bounded(self):
        conn=sqlite3.connect(":memory:")
        conn.executescript(SCHEMA)
        conn.execute("INSERT INTO audio_prefixes VALUES('a',100,20,1,2,X'010203',1)")
        self.assertEqual(conn.execute(query("PREFIX_LOOKUP"),("a",100,20)).fetchone(),(1,2,b"\x01\x02\x03"))
        for size,modified in ((101,20),(100,21),(100,0)):
            self.assertIsNone(conn.execute(query("PREFIX_LOOKUP"),("a",size,modified)).fetchone())
        conn.executemany("INSERT INTO audio_prefixes VALUES(?,100,20,1,2,X'00',?)",((f"d{i}",i+2) for i in range(1600)))
        conn.execute(query("PRUNE_PREFIXES"))
        self.assertEqual(conn.execute("SELECT COUNT(*) FROM audio_prefixes").fetchone()[0],1536)
        self.assertIsNone(conn.execute(query("PREFIX_LOOKUP"),("a",100,20)).fetchone())
        conn.execute("INSERT INTO prefix_rejections VALUES('hash','a',100,20,1,1)")
        self.assertTrue(conn.execute(query("REJECTION_LOOKUP"),("hash","a",100,20,1)).fetchone())
        for key,size,modified,version in (("other",100,20,1),("hash",101,20,1),("hash",100,21,1),("hash",100,20,2)):
            self.assertIsNone(conn.execute(query("REJECTION_LOOKUP"),(key,"a",size,modified,version)).fetchone())
        conn.executemany("INSERT INTO prefix_rejections VALUES('hash',?,100,20,1,?)",((f"d{i}",i+2) for i in range(101000)))
        conn.execute(query("PRUNE_REJECTIONS"))
        self.assertEqual(conn.execute("SELECT COUNT(*) FROM prefix_rejections").fetchone()[0],100000)
        self.assertIsNone(conn.execute(query("REJECTION_LOOKUP"),("hash","a",100,20,1)).fetchone())
        conn.close()

    def test_multi_directory_frontier_is_ranked_bounded_and_marks_each_done(self):
        db=sqlite3.connect(":memory:")
        db.executescript(SCHEMA)
        db.executemany("INSERT INTO folders(doc_id,path,rank,done) VALUES(?,?,?,?)",
            (("root","/",0,1),("a","A/",1,0),("b","B/",8,0),("c","C/",5,0),("d","D/",3,0)))
        self.assertEqual([r[0] for r in db.execute(query("NEXT_DIRECTORIES"),(3,))],["b","c","d"])
        db.execute("UPDATE folders SET done=1 WHERE doc_id='b'")
        self.assertEqual([r[0] for r in db.execute(query("NEXT_DIRECTORIES"),(3,))],["c","d","a"])
        db.close()

    def test_one_million_tracks_bounded_pages_and_indexed_duration(self):
        with tempfile.TemporaryDirectory() as folder:
            path=pathlib.Path(folder)/"catalog.db"
            db=sqlite3.connect(path)
            db.execute("PRAGMA cache_size=-2048")
            db.execute("PRAGMA temp_store=FILE")
            db.executescript(SCHEMA)
            n=1_000_000
            ins="INSERT INTO files(doc_id,parent_id,path,title,size,modified,generation,status,channels,duration) VALUES(?,?,?,?,?,?,?,?,?,?)"
            start=time.perf_counter()
            # Generate lazily; do not hold the million synthetic rows in memory.
            db.executemany(ins,((f"primary:Artist{i//20}/Album/{i}.mp3",f"Artist{i//20}/Album",f"Artist{i//20}/Album/{i}.mp3",f"song {i}",100000,456,2,1,2,60_000_000+i*1000) for i in range(n)))
            db.commit()
            seeded=time.perf_counter()-start
            self.assertEqual(db.execute("SELECT COUNT(*) FROM files").fetchone()[0],n)
            near=query("NEARBY")
            params=(2,2,557500000,562500000,0,0)
            plan=db.execute("EXPLAIN QUERY PLAN "+near,params).fetchall()
            self.assertTrue(any("files_duration" in str(r) for r in plan),plan)
            self.assertFalse(any("TEMP B-TREE" in str(r) for r in plan),plan)
            t=time.perf_counter()
            last_duration,last_id=0,0
            count=0
            while True:
                page=db.execute(near,(2,2,557500000,562500000,last_duration,last_id)).fetchall()
                self.assertLessEqual(len(page),128)
                if not page:break
                count+=len(page)
                last_id,last_duration=page[-1][0],page[-1][7]
            elapsed=time.perf_counter()-t
            self.assertEqual(count,5001)
            title=db.execute("SELECT rid,doc_id FROM files WHERE title=? AND rid>? ORDER BY rid LIMIT 128",("song 999999",0)).fetchall()
            self.assertEqual(len(title),1)
            self.assertIn("999999.mp3",title[0][1])
            # Real indexed title query used by the quick phase over a 5000-track queue.
            started=time.perf_counter()
            hits=0
            for i in range(0,n,200):
                hits+=len(db.execute("SELECT rid,doc_id FROM files WHERE title=? AND rid>? ORDER BY rid LIMIT 128",(f"song {i}",0)).fetchall())
            self.assertEqual(hits,5000)
            print(f"1M catalog: 5000 queue title lookups {(time.perf_counter()-started)*1000:.1f} ms (SQLite only)",flush=True)
            # Compare the actual old update statement to the short unchanged-row path,
            # on identical rows within the full on-disk million-track database.
            old_update=re.search(r'const val UPDATE_DOCUMENT="""(.*?)"""',CODE,re.S).group(1)
            ids=list(range(0,n,100))
            def original_params(g):
                for i in ids:
                    parent=f"Artist{i//20}/Album";path=f"{parent}/{i}.mp3"
                    yield (100000,456,parent,path,f"song {i}",100000,456,g,f"primary:{path}")
            def touch_params(g):
                for i in ids:
                    parent=f"Artist{i//20}/Album";path=f"{parent}/{i}.mp3"
                    yield (g,f"primary:{path}",parent,path,100000,456)
            start=time.perf_counter();db.executemany(old_update,original_params(3));db.commit();old_elapsed=time.perf_counter()-start
            start=time.perf_counter();changed=db.executemany(query("TOUCH_UNCHANGED"),touch_params(2)).rowcount;db.commit();new_elapsed=time.perf_counter()-start
            self.assertEqual(changed,len(ids))
            self.assertEqual(db.execute("SELECT COUNT(*) FROM files WHERE generation=3").fetchone(),(0,))
            print(f"1M catalog, 10000 unchanged refreshes: {old_elapsed*1000:.1f} ms old vs {new_elapsed*1000:.1f} ms new",flush=True)
            # A receipt can find a moved destination by its reliable size/time
            # as a positive-only hint, without reading the million-track catalog.
            db.execute("UPDATE files SET size=111111,modified=999999 WHERE rid=500001")
            db.execute("INSERT INTO source_receipts(source_key,dest_id,size,modified,touched) VALUES('flac:source','moved-away',111111,999999,1)")
            start_lookup=time.perf_counter()
            receipt=db.execute(query("RECEIPTS"),("flac:source",)).fetchone()
            moved=db.execute(query("BY_STAMP"),(2,receipt[1],receipt[2])).fetchall()
            lookup_ms=(time.perf_counter()-start_lookup)*1000
            self.assertEqual([r[0] for r in moved],[500001])
            print(f"1M receipt + moved file lookup: {lookup_ms:.3f} ms",flush=True)
            # After preflight, encoding only compares files exported by THIS batch.
            # Even with a million old candidates, the sparse index returns only new IDs.
            db.executemany("INSERT INTO batch_outputs(rid,duration) SELECT rid,duration FROM files WHERE rid=?",[(497501,),(497502,),(500001,)])
            added=query("NEW_NEARBY")
            new_rows=db.execute(added,(557500000,562500000,0,0)).fetchall()
            self.assertEqual([r[0] for r in new_rows],[497501,497502,500001])
            self.assertTrue(any("batch_outputs_duration" in str(r) for r in db.execute("EXPLAIN QUERY PLAN "+added,(557500000,562500000,0,0))))
            db.execute("DELETE FROM batch_outputs")
            self.assertEqual(db.execute(added,(557500000,562500000,0,0)).fetchall(),[])
            # Pending pages have an index even when sparse, and rows removed between scans disappear.
            db.execute("UPDATE files SET status=0,duration=0,channels=0 WHERE rid IN (1,500000,1000000)")
            pending=db.execute(query("PENDING"),("2",)).fetchall()
            self.assertEqual([r[0] for r in pending],[1,500000,1000000])
            db.execute("UPDATE files SET generation=1 WHERE rid=1000000")
            db.execute("DELETE FROM files WHERE generation<>?",(2,))
            self.assertEqual(db.execute("SELECT COUNT(*) FROM files").fetchone()[0],n-1)
            db.commit()
            print(f"1M disk catalog: seed {seeded:.2f}s, {count} duration matches paged in {elapsed:.3f}s, database {path.stat().st_size/1024**2:.1f} MiB",flush=True)
            db.close()

if __name__=="__main__": unittest.main()
