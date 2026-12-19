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


def run_fixture(src, allowlist="", files=None, with_registry=True, rel=REL):
    with tempfile.TemporaryDirectory() as td:
        root = Path(td)
        tree = dict(DEFAULT_FILES) if with_registry else {}
        tree.update(files or {})
        tree[rel] = src
        for rel_path, text in tree.items():
            f = root / rel_path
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
        allow = ("untagged-interactive dialpad_key_{key} "
                 "F|call:Button|onClick={} values=0,1,2,3 # fixture\n")
        r = run_fixture(src, allow)
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)

    def test_undeclared_interpolation_fails(self):
        src = """\
fun F(keys: List<Int>) {
    for (key in keys) {
        Button(onClick = {}, modifier = Modifier.testTag("dialpad_key_${key}")) { }
    }
}
"""
        r = run_fixture(src)
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("unmapped-site-tagged", r.stdout)

    def test_repeated_template_branches_with_sites_pass(self):
        src = """\
fun Key(a: () -> Unit, b: () -> Unit) {
    when (a != null) {
        true -> Box(Modifier.combinedClickable(onClick = a, onLongClick = b).testTag("key_${a}"))
        else -> Box(Modifier.combinedClickable(onClick = a, onLongClick = b).testTag("key_${a}"))
    }
}
"""
        fp = "Key|mod:combinedClickable|onClick=a,onLongClick=b"
        allow = f"untagged-interactive key_{{a}} {fp} sites=2 values=x,y # fixture\n"
        r = run_fixture(src, allow)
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

    # -- v2 allowlist: tagname + fingerprint multiset -------------------

    def test_v2_untagged_site_mapped_passes(self):
        fp = "F|call:Button|onClick=go"
        allow = f"untagged-interactive contacts_permission_allow {fp} # fixture\n"
        r = run_fixture(UNTAGGED_BUTTON, allow)
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertIn("1 baseline sites", r.stdout)

    def test_v2_moved_file_site_still_allowlisted_by_tagname(self):
        fp = "F|call:Button|onClick=go"
        allow = f"untagged-interactive contacts_permission_allow {fp} # fixture\n"
        r1 = run_fixture(UNTAGGED_BUTTON, allow)
        r2 = run_fixture(UNTAGGED_BUTTON, allow, rel=REL2)
        self.assertEqual(r1.returncode, 0, r1.stdout + r1.stderr)
        self.assertEqual(r2.returncode, 0, r2.stdout + r2.stderr)

    def test_v2_wrong_tag_literal_fails(self):
        fp = "F|call:Button|onClick=go"
        allow = f"untagged-interactive expected_tag {fp} # fixture\n"
        r = run_fixture(TAGGED_BUTTON, allow)
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("tag-mismatch", r.stdout)

    def test_v2_right_tag_literal_passes(self):
        fp = "F|call:Button|onClick=go"
        allow = f"untagged-interactive go_button {fp} # fixture\n"
        r = run_fixture(TAGGED_BUTTON, allow)
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertIn("0 stale", r.stdout)

    def test_v2_stale_tagname_fails(self):
        allow = ("untagged-interactive gone_tag "
                 "NoSuchFun|call:Button|onClick=x # fixture\n")
        r = run_fixture(TAGGED_BUTTON, allow)
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("stale-allowlist", r.stdout)
        self.assertIn("gone_tag", r.stdout)

    def test_v2_baseline_count_enforced(self):
        src = """\
fun F(a: () -> Unit) {
    Button(onClick = a) { }
    Button(onClick = a) { }
}
"""
        fp = "F|call:Button|onClick=a"
        one = f"untagged-interactive go_button {fp} # fixture\n"
        two = one * 2
        r1 = run_fixture(src, one)
        self.assertEqual(r1.returncode, 1, r1.stdout + r1.stderr)
        r2 = run_fixture(src, two)
        self.assertEqual(r2.returncode, 0, r2.stdout + r2.stderr)
        self.assertIn("2 baseline sites", r2.stdout)

    def test_v2_declared_sites_allows_branches(self):
        src = """\
fun Key(a: () -> Unit, b: () -> Unit) {
    when (a != null) {
        true -> Box(Modifier.combinedClickable(onClick = a, onLongClick = b))
        false -> Box(Modifier.combinedClickable(onClick = a, onLongClick = b))
        else -> Box(Modifier.combinedClickable(onClick = a, onLongClick = b))
    }
}
"""
        fp = "Key|mod:combinedClickable|onClick=a,onLongClick=b"
        three = f"untagged-interactive keypad{{x}} {fp} sites=3 values=0,1 # fixture\n"
        two = f"untagged-interactive keypad{{x}} {fp} sites=2 values=0,1 # fixture\n"
        r1 = run_fixture(src, three)
        self.assertEqual(r1.returncode, 0, r1.stdout + r1.stderr)
        r2 = run_fixture(src, two)
        self.assertEqual(r2.returncode, 1, r2.stdout + r2.stderr)

    def test_v2_allowlist_tagname_format_exits_2(self):
        allow = ("untagged-interactive Dialpad_Key "
                 "F|call:Button|onClick=go # fixture\n")
        r = run_fixture(UNTAGGED_BUTTON, allow)
        self.assertEqual(r.returncode, 2, r.stdout + r.stderr)

    def test_v2_duplicate_expansion_fails(self):
        allow = ("untagged-interactive key_{x} "
                 "F|call:Button|onClick=go values=dup # fixture\n"
                 "untagged-interactive key_{y} "
                 "Other|call:Button|onClick=x values=dup # fixture\n")
        r = run_fixture(UNTAGGED_BUTTON, allow)
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("duplicate-tag", r.stdout)

    def test_v2_registry_entry_does_not_hide_registry(self):
        shared = """\
fun SettingsSwitchRow(testTag: String? = null) {
    Switch(checked = true, modifier = Modifier.testTag(testTag ?: "row_tag"))
    Switch(checked = false)
}
"""
        allow = ("untagged-interactive row_tag "
                 "SettingsSwitchRow|call:Switch|checked=false # fixture\n")
        r = run_fixture(TAGGED_BUTTON, allow, files={SHARED: shared})
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("registry-untagged", r.stdout)

    def test_v2_unknown_option_exits_2(self):
        allow = ("untagged-interactive go_button "
                 "F|call:Button|onClick=go colour=red # fixture\n")
        r = run_fixture(UNTAGGED_BUTTON, allow)
        self.assertEqual(r.returncode, 2, r.stdout + r.stderr)

    def test_v2_malformed_fingerprint_exits_2(self):
        allow = "untagged-interactive go_button not-a-fingerprint # fixture\n"
        r = run_fixture(UNTAGGED_BUTTON, allow)
        self.assertEqual(r.returncode, 2, r.stdout + r.stderr)

    def test_missing_registry_file_exits_2(self):
        r = run_fixture(TAGGED_BUTTON, with_registry=False)
        self.assertEqual(r.returncode, 2, r.stdout + r.stderr)


if __name__ == "__main__":
    unittest.main()
