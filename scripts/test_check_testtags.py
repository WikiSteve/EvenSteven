"""Tests for check_testtags.py (hermetic tempfile fixtures, stdlib only)."""

import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
CHK = HERE / "check_testtags.py"
REL = "app/src/main/java/org/evensteven/phone/ui/Fixture.kt"

UNTAGGED_BUTTON = """\
@Composable
fun F(go: () -> Unit) {
    Button(onClick = go) { Text("Go") }
}
"""

TAGGED_BUTTON = """\
@Composable
fun F(go: () -> Unit) {
    Button(onClick = go, modifier = Modifier.testTag("go_button")) { Text("Go") }
}
"""

TAGGED_CLICKABLE = """\
@Composable
fun F(go: () -> Unit) {
    Box(modifier = Modifier.testTag("row").clickable { go() }) { Text("Go") }
}
"""

UNTAGGED_CLICKABLE = """\
@Composable
fun F(go: () -> Unit) {
    Box(modifier = Modifier.clickable { go() }) { Text("Go") }
}
"""

NESTED_TAG_DOES_NOT_COUNT = """\
@Composable
fun F(go: () -> Unit) {
    Button(onClick = go) {
        Text("Go", modifier = Modifier.testTag("inner_text"))
    }
}
"""


def run_fixture(src, allowlist=""):
    with tempfile.TemporaryDirectory() as td:
        root = Path(td)
        f = root / REL
        f.parent.mkdir(parents=True)
        f.write_text(src)
        allow = root / "scripts/testtag_allowlist.txt"
        allow.parent.mkdir(parents=True)
        allow.write_text(allowlist)
        return subprocess.run(
            [sys.executable, str(CHK), "--root", str(root),
             "--allowlist", str(allow)],
            capture_output=True, text=True,
        )


class TestCheckTesttags(unittest.TestCase):
    def test_untagged_button_fails(self):
        r = run_fixture(UNTAGGED_BUTTON)
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("untagged-interactive", r.stdout)

    def test_tagged_button_passes(self):
        r = run_fixture(TAGGED_BUTTON)
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)

    def test_tagged_clickable_passes(self):
        r = run_fixture(TAGGED_CLICKABLE)
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)

    def test_untagged_clickable_fails(self):
        r = run_fixture(UNTAGGED_CLICKABLE)
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)

    def test_nested_child_tag_does_not_satisfy_parent(self):
        r = run_fixture(NESTED_TAG_DOES_NOT_COUNT)
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)

    def test_allowlisted_finding_passes(self):
        token = 'Button(onClick=go){Text("Go")}'
        allow = f"untagged-interactive {REL}:{token} # baseline fixture\n"
        r = run_fixture(UNTAGGED_BUTTON, allow)
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)

    def test_stale_allowlist_fails(self):
        allow = f"untagged-interactive {REL}:NoSuchToken # stale fixture\n"
        r = run_fixture(TAGGED_BUTTON, allow)
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("stale", r.stdout)

    def test_malformed_allowlist_exits_2(self):
        r = run_fixture(TAGGED_BUTTON, "untagged-interactive no-reason-here\n")
        self.assertEqual(r.returncode, 2, r.stdout + r.stderr)


if __name__ == "__main__":
    unittest.main()
