"""JDK 21 + Python 3. Run from any directory, without a database server or API key."""
from pathlib import Path
import re
import sqlite3
import subprocess
import tempfile
import unittest

BACKEND = Path(__file__).resolve().parents[1]
BASE = BACKEND / "src/main/java/com/paperai"
RECOVERY = BASE / "service/recovery"


class RecoveryTests(unittest.TestCase):
    def test_java_replay(self):
        files = [BASE / "agent/AgentContext.java", BASE / "model/enums/AgentRole.java",
                 RECOVERY / "StepContext.java", RECOVERY / "StepReplay.java",
                 BACKEND / "checks/RecoveryChecks.java"]
        with tempfile.TemporaryDirectory() as output:
            subprocess.run(["java", "-m", "jdk.compiler/com.sun.tools.javac.Main",
                            "-encoding", "UTF-8", "-d", output, *files], check=True)
            subprocess.run(["java", "-cp", output, "RecoveryChecks"], check=True)

    def test_attempt_fencing(self):
        # Run the actual conditional updates. This does not test MySQL row locks.
        source = (RECOVERY / "WriteRuns.java").read_text(encoding="utf8")
        def update(method):
            body = source.split(" " + method + "(", 1)[1]
            sql = re.search(r'jdbc.update\("""(.*?)"""', body, re.S)[1]
            return sql.replace("CURRENT_TIMESTAMP(6)", "CURRENT_TIMESTAMP")

        db = sqlite3.connect(":memory:")
        self.addCleanup(db.close)
        db.execute("""CREATE TABLE paper_write_run (paper_id INTEGER PRIMARY KEY, attempt_id TEXT,
                   state TEXT, touched_at TEXT)""")
        db.execute("INSERT INTO paper_write_run VALUES(5, 'v1', 'QUEUED', NULL)")
        def apply(method, *args):
            return db.execute(update(method), args).rowcount
        self.assertEqual(apply("claim", 5, "other"), 0)
        self.assertEqual(apply("claim", 5, "v1"), 1)
        self.assertEqual(apply("claim", 5, "v1"), 0)
        self.assertEqual(apply("fail", 5, "v1"), 1)
        self.assertEqual(apply("resume", "v2", 5), 1)
        self.assertEqual(apply("fail", 5, "v1"), 0)
        self.assertEqual(apply("claim", 5, "v1"), 0)
        self.assertEqual(apply("claim", 5, "v2"), 1)
        db.execute("UPDATE paper_write_run SET state='COMPLETED'")
        self.assertEqual(apply("fail", 5, "v2"), 0)
        self.assertEqual(apply("claim", 5, "v2"), 0)

    def test_ddl_matches_fresh_install(self):
        sql = BACKEND / "sql"
        self.assertIn((sql / "002_write_run.sql").read_text(encoding="utf8").strip(),
                      (sql / "init.sql").read_text(encoding="utf8"))


if __name__ == "__main__":
    unittest.main(verbosity=2)
