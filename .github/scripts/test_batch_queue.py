import sqlite3
import re
import unittest
from pathlib import Path
SRC=Path(__file__).resolve().parents[2]/"app/src/main/java/app/wavefold/converter"
class QueueTests(unittest.TestCase):
    def test_indexed_claim_and_finish(self):
        source=(SRC/"BatchQueue.kt").read_text()
        def constant(name):
            return re.search(r'const val '+name+r'="([^"]+)"',source).group(1)
        db=sqlite3.connect(":memory:")
        db.execute(constant("CREATE"))
        db.execute(constant("INDEX"))
        db.executemany("INSERT INTO work VALUES (?,0)",((i,) for i in range(1000000)))
        db.commit()
        query=constant("NEXT")
        self.assertIn("work_state_id",str(db.execute("EXPLAIN QUERY PLAN "+query,(4,)).fetchall()))
        for i in range(0,400,4):
            with db:
                rows=db.execute(query,(4,)).fetchall()
                self.assertEqual(rows,[(x,) for x in range(i,i+4)])
                db.executemany("UPDATE work SET state=1 WHERE id=? AND state=0",rows)
            with db:
                db.executemany("UPDATE work SET state=2 WHERE id=? AND state=1",reversed(rows))
        self.assertEqual(db.execute(query,(4,)).fetchall(),[(i,) for i in range(400,404)])
        self.assertEqual(db.execute("SELECT count(*) FROM work WHERE state=2").fetchone()[0],400)
        db.close()
    def test_optional_name_index_queries_large_catalog(self):
        source=(SRC/"OutputNameIndex.kt").read_text()
        def constant(name):
            return re.search(r'const val '+name+r'="([^"]+)"',source).group(1)
        db=sqlite3.connect(":memory:")
        db.execute(constant("NAMES"))
        db.execute("CREATE INDEX existing_name ON names(name_key)")
        db.execute("CREATE INDEX existing_family ON names(family)")
        db.executemany("INSERT INTO names VALUES (?,?,?,?)",
            ((str(i),f"Artist/Album/{i}.mp3",f"{i}.mp3",f"{i}.mp3") for i in range(1000000)))
        db.execute("INSERT INTO names VALUES (?,?,?,?)",("moved","Other/Folder/Song (2).mp3","song (2).mp3","song.mp3"))
        query=constant("FIND")
        plan=str(db.execute("EXPLAIN QUERY PLAN "+query,("song.mp3","song.mp3")).fetchall())
        self.assertIn("existing_name",plan)
        self.assertIn("existing_family",plan)
        self.assertEqual(db.execute(query,("song.mp3","song.mp3")).fetchone()[0],"moved")
        self.assertIsNone(db.execute(query,("missing.mp3","missing.mp3")).fetchone())
        db.close()
        converter=(SRC/"LocalAudioConverter.kt").read_text()
        self.assertIn("if(skipExistingNames){",converter)
        self.assertIn("index.scan(target,onIndexProgress)",converter)
        self.assertNotIn("LocalAudioFingerprint",converter)
        self.assertNotIn("MediaMetadataRetriever",source)

    def test_unconverted_group_and_no_auto_delete(self):
        ui=(SRC/"MainActivity.kt").read_text()
        vm=(SRC/"ConverterViewModel.kt").read_text()
        self.assertIn("unconvertedExpanded",ui)
        self.assertIn("vm.clearUnconverted()",ui)
        clear=vm.split("fun clearUnconverted()",1)[1].split("fun clear()",1)[0]
        self.assertNotIn("deleteDocument",clear)
        self.assertIn("if(s.running || s.loading)return",clear)
        self.assertIn("manualCleanup",ui)
        self.assertIn("delete_original_warning",ui)
        self.assertIn("deleteUnconvertedOriginals(tracks)",ui)
        docs=(SRC/"LocalDocuments.kt").read_text()
        self.assertIn("fun deleteSelectedOriginal",docs)
        converter=(SRC/"LocalAudioConverter.kt").read_text()
        self.assertNotIn("deleteSelectedOriginal",converter)
        self.assertIn("State.DESTINATION_EXISTS",converter)
        self.assertIn("catch(e:LibraryOutput.DestinationExists){Result(song,State.DESTINATION_EXISTS,e.path)}",converter)
        self.assertIn("publish(i,result)",converter)
        self.assertNotIn("resolveConflict",converter)
if __name__=="__main__": unittest.main()
