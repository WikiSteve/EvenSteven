"""Tests for check_testtags.py (hermetic tempfile fixtures, stdlib only)."""

import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
CHK = HERE / "check_testtags.py"
REL = "app/src/main/java/org/evensteven/phone/ui/Fixture.kt"
REL2 = "app/src/main/java/org/evensteven/phone/ui/Fixture2.kt"
TILE = "app/src/main/java/org/evensteven/phone/ui/incall/InCallControlTile.kt"
SHARED = "app/src/main/java/org/evensteven/phone/ui/settings/SettingsSharedUi.kt"

# Minimal clean registry/component files: the primary composable exposes a
# testTag parameter and applies it, and no interactive call is untagged.
DEFAULT_FILES = {
    TILE: """\
fun PixelControlTile(testTag: String? = null) {
    Box(Modifier.clickable { }.testTag(testTag ?: "registry_tile"))
}
""",
    SHARED: """\
fun SettingsSwitchRow(testTag: String? = null) {
    Switch(checked = true, modifier = Modifier.testTag(testTag ?: "registry_row"))
}
""",
}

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


def run_fixture(src, allowlist="", files=None, with_registry=True):
    with tempfile.TemporaryDirectory() as td:
        root = Path(td)
        tree = dict(DEFAULT_FILES) if with_registry else {}
        tree.update(files or {})
        tree[REL] = src
        for rel, text in tree.items():
            f = root / rel
            f.parent.mkdir(parents=True, exist_ok=True)
            f.write_text(text)
        allow = root / "scripts/testtag_allowlist.txt"
        allow.parent.mkdir(parents=True, exist_ok=True)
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

    def test_untagged_clickable_brace_form_fails(self):
        src = """\
fun F(go: () -> Unit) {
    Box(modifier = Modifier.clickable { go() }) { Text("Go") }
}
"""
        r = run_fixture(src)
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("untagged-interactive", r.stdout)

    def test_interactive_declaration_not_flagged(self):
        src = """\
@Composable
fun PixelControlTile(modifier: Modifier = Modifier) {
    Box(modifier)
}
"""
        r = run_fixture(src, files={TILE: src})
        # The declaration is not a call site; the file still needs its
        # component testTag parameter, which this fixture lacks, so only
        # assert the declaration itself produced no untagged finding.
        self.assertNotIn("untagged-interactive", r.stdout)

    def test_interpolated_tag_template_format_passes(self):
        src = """\
fun F(keys: List<Int>) {
    for (key in keys) {
        Button(onClick = {}, modifier = Modifier.testTag("dialpad_key_${key}")) { }
    }
}
"""
        r = run_fixture(src)
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)

    def test_repeated_template_not_a_duplicate(self):
        src = """\
fun F(a: () -> Unit, b: () -> Unit) {
    if (a != null) Button(onClick = a, modifier = Modifier.testTag("row_${a}")) { }
    else Button(onClick = b, modifier = Modifier.testTag("row_${b}")) { }
}
"""
        r = run_fixture(src)
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)

    def test_template_bad_static_part_fails(self):
        r = run_fixture('val t = Modifier.testTag("Bad_${x}")\n')
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("tag-format", r.stdout)


        r = run_fixture(TAGGED_BUTTON, "untagged-interactive no-reason-here\n")
        self.assertEqual(r.returncode, 2, r.stdout + r.stderr)

    def test_non_untagged_rule_in_allowlist_exits_2(self):
        allow = f"registry-untagged {REL}:Button( # not an allowlistable rule\n"
        r = run_fixture(TAGGED_BUTTON, allow)
        self.assertEqual(r.returncode, 2, r.stdout + r.stderr)

    # -- folded-in arch-core rules -------------------------------------

    def test_duplicate_literal_across_files_fails(self):
        src = 'val t = Modifier.testTag("dup_tag")\n'
        r = run_fixture(src, files={REL2: 'val u = Modifier.testTag("dup_tag")\n'})
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("duplicate-tag", r.stdout)

    def test_bad_tag_format_fails(self):
        r = run_fixture('val t = Modifier.testTag("NavHome")\n')
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("tag-format", r.stdout)

    def test_empty_tag_format_fails(self):
        r = run_fixture('val t = Modifier.testTag("")\n')
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("tag-format", r.stdout)

    def test_commented_out_tag_not_counted(self):
        src = ('val a = Modifier.testTag("nav_home")\n'
               '// val b = Modifier.testTag("nav_home")\n')
        r = run_fixture(src)
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)

    def test_val_variable_not_counted(self):
        src = ('val testTag = "nav_home"\n'
               'val b = Modifier.testTag("nav_home")\n')
        r = run_fixture(src)
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)

    def test_component_missing_param_decoy_does_not_satisfy(self):
        # The decoy helper declares testTag: and applies .testTag(, but the
        # per-function check must still fail the primary composable.
        tile = """\
fun decoyHelper(testTag: String? = null) {
    Box(Modifier.testTag(testTag ?: "decoy"))
}
fun PixelControlTile(icon: Int) {
    Box(Modifier.clickable { })
}
"""
        r = run_fixture(TAGGED_BUTTON, files={TILE: tile})
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        lines = [l for l in r.stdout.splitlines() if "component-tag-param" in l]
        self.assertTrue(lines, r.stdout)
        self.assertTrue(any("PixelControlTile" in l for l in lines), r.stdout)
        self.assertTrue(any("testTag:" in l for l in lines), r.stdout)
        self.assertTrue(any(".testTag(" in l for l in lines), r.stdout)

    def test_registry_untagged_not_allowlistable(self):
        shared = """\
fun SettingsSwitchRow(testTag: String? = null) {
    Switch(checked = true, modifier = Modifier.testTag(testTag ?: "row_tag"))
    Switch(checked = false)
}
"""
        allow = f"untagged-interactive {SHARED}:Switch(checked=false) # fixture\n"
        r = run_fixture(TAGGED_BUTTON, allow, files={SHARED: shared})
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("registry-untagged", r.stdout)
        # The matching allowlist entry is not consumed: it reports stale.
        self.assertIn("stale-allowlist", r.stdout)

    def test_allowlist_overcoverage_fails(self):
        src = """\
fun F(a: () -> Unit, b: () -> Unit) {
    Button(onClick = a) { }
    Button(onClick = b) { }
}
"""
        allow = f"untagged-interactive {REL}:Button( # one entry, two sites\n"
        r = run_fixture(src, allow)
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("allowlist-overcoverage", r.stdout)

    def test_missing_registry_file_exits_2(self):
        r = run_fixture(TAGGED_BUTTON, with_registry=False)
        self.assertEqual(r.returncode, 2, r.stdout + r.stderr)


if __name__ == "__main__":
    unittest.main()
