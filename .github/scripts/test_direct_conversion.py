import re
import sqlite3
import unicodedata
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SRC = ROOT / "app/src/main/java/app/wavefold/converter"

class DirectConversionTest(unittest.TestCase):
    def test_name_only_index_lookup_across_subfolders_and_live_exports(self):
        # Run the actual packaged DDL and SELECT through SQLite, not a mock.
        source = (SRC / "DirectNameIndex.kt").read_text()
        db = sqlite3.connect(":memory:")
        for ddl in re.findall(r'db.execSQL\("(CREATE [^"]+)"\)', source):
            db.execute(ddl)
        db.executemany("INSERT INTO folders(id,path) VALUES (?,?)",
                       [("root", ""), ("a", "A/"), ("b", "B/deep/")])
        def add(id, parent, path):
            name = unicodedata.normalize("NFC", path.rsplit("/", 1)[-1]).lower()
            family = re.sub(r" \((?:[2-9]|[1-9][0-9]+)\)(?=\.[^.]+$)", "", name)
            db.execute("INSERT OR REPLACE INTO names VALUES (?,?,?,?,?)",(id,parent,path,name,family))
        add("moved","b","B/deep/01. Song (2).mp3")
        add("different","a","A/01. Song (edit).mp3")
        query = re.search(r'db.rawQuery\("""(SELECT n.id,n.parent,n.path,f.path.*?)"""',source,re.S).group(1)
        args = ("01. song.mp3","root","01. song.mp3")
        self.assertEqual(db.execute(query,args).fetchone()[0],"moved")
        add("new","root","01. Song.mp3")
        self.assertEqual(db.execute(query,args).fetchone()[0],"new")
        self.assertIn("name_family",str(db.execute("EXPLAIN QUERY PLAN "+query,args).fetchall()))
        self.assertIsNone(db.execute(query,("missing.mp3","root","missing.mp3")).fetchone())
        self.assertEqual(db.execute("SELECT count(*) FROM names").fetchone()[0],3)
        db.close()

    def test_direct_path_has_no_fingerprints_or_original_cleanup(self):
        source = (SRC / "LocalAudioConverter.kt").read_text()
        direct = source.split("private suspend fun convertDirect(",1)[1].split("private suspend fun replaceVerified(",1)[0]
        self.assertNotIn("checkExisting(",direct)
        self.assertNotIn("deleteVerifiedFlac",direct)
        self.assertIn("prepareOne(context,song,target,organize,false)",direct)
        self.assertIn("resolveConflict(DirectConflict",direct)
        self.assertIn("throw DirectSkip",direct)
        self.assertIn("verify && cleanupVerifiedFlac",(SRC / "ConverterViewModel.kt").read_text())
        self.assertIn("query(parent.uri,directoryColumns)",(SRC / "LibraryOutput.kt").read_text())

if __name__ == "__main__":
    unittest.main()
