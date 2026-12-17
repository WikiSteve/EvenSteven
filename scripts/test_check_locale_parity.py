"""Locale parity checker tests. Hermetic tempfile trees + one real-tree run."""

import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SCRIPT = ROOT / "scripts" / "check_locale_parity.py"
MAIN_KT = "app/src/main/java/com/example/Main.kt"

MANIFEST_OK = """<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android">
    <application
        android:localeConfig="@xml/locales_config"
        android:supportsRtl="true" />
</manifest>
"""


def run_checker(root, *extra):
    return subprocess.run(
        [sys.executable, "-B", str(SCRIPT), "--root", str(root), *extra],
        capture_output=True,
        text=True,
    )


class Case(unittest.TestCase):
    def setUp(self):
        self._t = tempfile.TemporaryDirectory()
        self.root = Path(self._t.name) / "co"
        self.root.mkdir(parents=True)
        self.write_base()

    def tearDown(self):
        self._t.cleanup()

    def write(self, rel, content):
        p = self.root / rel
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(content, encoding="utf-8")
        return p

    def write_strings(self, qual, pairs):
        body = "".join(
            f'    <string name="{k}">{v}</string>\n' for k, v in pairs
        )
        return self.write(
            f"app/src/main/res/{qual}/strings.xml",
            '<?xml version="1.0" encoding="utf-8"?>\n<resources>\n'
            + body
            + "</resources>\n",
        )

    def write_locales_config(self, names=("en", "de")):
        body = "".join(
            f'    <locale android:name="{n}" />\n' for n in names
        )
        return self.write(
            "app/src/main/res/xml/locales_config.xml",
            '<?xml version="1.0" encoding="utf-8"?>\n'
            '<locale-config xmlns:android="http://schemas.android.com/apk/res/android">\n'
            + body
            + "</locale-config>\n",
        )

    def write_base(self):
        self.write_strings("values", [("hello", "Hello"), ("bye", "Bye")])
        self.write_strings("values-de", [("hello", "Hallo"), ("bye", "Tschuss")])
        self.write_locales_config()
        self.write("app/src/main/AndroidManifest.xml", MANIFEST_OK)
        self.write(
            MAIN_KT,
            "fun F() { Text(text = stringResource(R.string.hello)) }\n",
        )

    def write_plurals(self, qual, blocks):
        """blocks: list of (plurals_name, [(quantity, value), ...])"""
        body = "".join(
            f'    <plurals name="{name}">\n'
            + "".join(
                f'        <item quantity="{q}">{v}</item>\n' for q, v in items
            )
            + "    </plurals>\n"
            for name, items in blocks
        )
        return self.write(
            f"app/src/main/res/{qual}/strings.xml",
            '<?xml version="1.0" encoding="utf-8"?>\n<resources>\n'
            + body
            + "</resources>\n",
        )

    def write_allowlist(self, entries):
        self.write(
            "scripts/locale_allowlist.txt",
            "".join(f"{e}\n" for e in entries),
        )


class ParityTests(Case):
    def test_parity_pass_clean_tree(self):
        r = run_checker(self.root)
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertIn("failures=0", r.stdout)
        self.assertNotIn("parity-", r.stdout)

    def test_missing_key_fails(self):
        self.write_strings("values-de", [("hello", "Hallo")])
        r = run_checker(self.root)
        self.assertEqual(r.returncode, 1, r.stdout)
        self.assertIn("parity-missing", r.stdout)
        self.assertIn("'bye'", r.stdout)

    def test_duplicate_key_fails(self):
        self.write_strings(
            "values-de",
            [("hello", "Hallo"), ("hello", "Hallo2"), ("bye", "Tschuss")],
        )
        r = run_checker(self.root)
        self.assertEqual(r.returncode, 1, r.stdout)
        self.assertIn("parity-duplicate", r.stdout)
        self.assertIn("'hello'", r.stdout)

    def test_empty_value_fails(self):
        self.write_strings(
            "values-de", [("hello", "Hallo"), ("bye", "   ")]
        )
        r = run_checker(self.root)
        self.assertEqual(r.returncode, 1, r.stdout)
        self.assertIn("parity-empty", r.stdout)
        self.assertIn("'bye'", r.stdout)

    def test_extra_key_warn_only_exit0(self):
        self.write_strings(
            "values-de",
            [("hello", "Hallo"), ("bye", "Tschuss"), ("extra", "Extra")],
        )
        r = run_checker(self.root)
        self.assertEqual(r.returncode, 0, r.stdout)
        self.assertIn("parity-extra", r.stdout)
        self.assertIn("failures=0", r.stdout)

    def test_extra_key_strict_fails(self):
        self.write_strings(
            "values-de",
            [("hello", "Hallo"), ("bye", "Tschuss"), ("extra", "Extra")],
        )
        r = run_checker(self.root, "--strict")
        self.assertEqual(r.returncode, 1, r.stdout)
        self.assertIn("parity-extra", r.stdout)

    def test_stale_locale_dir_warns(self):
        self.write_strings("values-fr", [("hello", "Bonjour"), ("bye", "Au revoir")])
        r = run_checker(self.root)
        self.assertEqual(r.returncode, 0, r.stdout)
        self.assertIn("parity-stale-locale", r.stdout)
        self.assertIn("values-fr", r.stdout)

    def test_iw_he_and_zh_r_mapping_not_stale(self):
        self.write_strings("values-iw", [("hello", "Shalom"), ("bye", "Lehitraot")])
        self.write_strings("values-zh-rCN", [("hello", "Nihao"), ("bye", "Zaijian")])
        self.write_locales_config(("en", "de", "he", "zh-CN"))
        r = run_checker(self.root)
        self.assertEqual(r.returncode, 0, r.stdout)
        self.assertNotIn("parity-stale-locale", r.stdout)


class PluralQuantityTests(Case):
    def _base_with_plurals(self):
        self.write_plurals(
            "values",
            [
                ("msgs", [("one", "%d message"), ("other", "%d messages"), ("few", "%d few")]),
            ],
        )
        self.write_plurals(
            "values-de",
            [
                ("msgs", [("one", "%d Nachricht"), ("other", "%d Nachrichten")]),
            ],
        )

    def test_missing_plural_quantity_fails(self):
        self._base_with_plurals()
        r = run_checker(self.root)
        self.assertEqual(r.returncode, 1, r.stdout)
        self.assertIn("parity-plural-quantity", r.stdout)
        self.assertIn("'few'", r.stdout)

    def test_missing_plural_quantity_json_shape(self):
        self._base_with_plurals()
        r = run_checker(self.root, "--json")
        self.assertEqual(r.returncode, 1, r.stdout)
        data = json.loads(r.stdout)
        matches = [f for f in data["findings"] if f["rule"] == "parity-plural-quantity"]
        self.assertEqual(len(matches), 1)
        f = matches[0]
        self.assertEqual(set(f), {"path", "line", "rule", "severity", "message"})
        self.assertEqual(f["severity"], "fail")
        self.assertEqual(data["summary"]["failures"], 1)
        self.assertEqual(data["summary"]["total"], 1)
        self.assertEqual(data["summary"]["by_rule"].get("parity-plural-quantity"), 1)

    def test_extra_plural_quantity_warn_non_strict(self):
        self.write_plurals(
            "values",
            [("msgs", [("one", "%d message"), ("other", "%d messages")])],
        )
        self.write_plurals(
            "values-de",
            [
                ("msgs", [("one", "%d Nachricht"), ("other", "%d Nachrichten"),
                          ("few", "%d wenige")]),
            ],
        )
        r = run_checker(self.root)
        self.assertEqual(r.returncode, 0, r.stdout)
        self.assertIn("parity-extra", r.stdout)
        self.assertIn("failures=0", r.stdout)

    def test_extra_plural_quantity_strict_fails(self):
        self.write_plurals(
            "values",
            [("msgs", [("one", "%d message"), ("other", "%d messages")])],
        )
        self.write_plurals(
            "values-de",
            [
                ("msgs", [("one", "%d Nachricht"), ("other", "%d Nachrichten"),
                          ("few", "%d wenige")]),
            ],
        )
        r = run_checker(self.root, "--strict")
        self.assertEqual(r.returncode, 1, r.stdout)
        self.assertIn("parity-extra", r.stdout)
        self.assertIn("failures=1", r.stdout)

    def test_plural_quantities_match_clean(self):
        self.write_plurals(
            "values",
            [("msgs", [("one", "%d message"), ("other", "%d messages")])],
        )
        self.write_plurals(
            "values-de",
            [("msgs", [("one", "%d Nachricht"), ("other", "%d Nachrichten")])],
        )
        r = run_checker(self.root)
        self.assertEqual(r.returncode, 0, r.stdout)
        self.assertNotIn("parity-plural-quantity", r.stdout)
        self.assertNotIn("parity-extra", r.stdout)


class FormatArgTests(Case):
    def _write_both(self, base_val, loc_val, key="fmt"):
        self.write_strings("values", [(key, base_val)])
        self.write_strings("values-de", [(key, loc_val)])

    def test_format_type_mismatch_fails(self):
        self._write_both("Hello %1$s, %2$d messages", "Hallo %1$s, %2$s Nachrichten")
        r = run_checker(self.root)
        self.assertEqual(r.returncode, 1, r.stdout)
        self.assertIn("parity-format-args", r.stdout)

    def test_sequential_count_mismatch_fails(self):
        self._write_both("%s and %s", "%s und anders")
        r = run_checker(self.root)
        self.assertEqual(r.returncode, 1, r.stdout)
        self.assertIn("parity-format-args", r.stdout)

    def test_sequential_count_match_clean(self):
        self._write_both("%s and %s", "%s und %s")
        r = run_checker(self.root)
        self.assertEqual(r.returncode, 0, r.stdout)
        self.assertNotIn("parity-format-args", r.stdout)

    def test_positional_reorder_accepted(self):
        self._write_both("%2$s and %1$s", "%2$s und %1$s")
        r = run_checker(self.root)
        self.assertEqual(r.returncode, 0, r.stdout)
        self.assertNotIn("parity-format-args", r.stdout)

    def test_positional_true_reorder_accepted(self):
        # Genuine reordering across locales must compare as a multiset.
        self._write_both("%1$s has %2$d messages", "%2$d Nachrichten fuer %1$s")
        r = run_checker(self.root)
        self.assertEqual(r.returncode, 0, r.stdout)
        self.assertNotIn("parity-format-args", r.stdout)

    def test_percent_escape_not_counted(self):
        # %% is an escape, not an argument; base has 1 arg, locale must too.
        self._write_both("100%% %1$s", "100%% %1$s erledigt")
        r = run_checker(self.root)
        self.assertEqual(r.returncode, 0, r.stdout)
        self.assertNotIn("parity-format-args", r.stdout)

    def test_percent_literal_before_word_is_not_argument(self):
        # Regression (#188 follow-up): "50% off" — the space after a
        # literal % must not be consumed as the space flag, which
        # turned 'o' into a phantom %o format argument.
        self._write_both("50% off today", "Heute 50% Rabatt")
        r = run_checker(self.root)
        self.assertEqual(r.returncode, 0, r.stdout)
        self.assertNotIn("parity-format-args", r.stdout)

    def test_percent_done_literal_is_not_argument(self):
        self._write_both("100% done", "100% erledigt")
        r = run_checker(self.root)
        self.assertEqual(r.returncode, 0, r.stdout)
        self.assertNotIn("parity-format-args", r.stdout)

    def test_missing_base_values_dir_is_io_error_not_crash(self):
        # Regression (#188 follow-up): locale dirs without a base
        # values/ crashed with KeyError: 'values'. Must be a clean
        # usage/IO error (exit 2), no traceback.
        import shutil

        shutil.rmtree(self.root / "app/src/main/res/values")
        r = run_checker(self.root)
        self.assertEqual(r.returncode, 2, r.stdout + r.stderr)
        self.assertIn("missing base values", r.stderr)
        self.assertNotIn("Traceback", r.stderr)
        self.assertNotIn("KeyError", r.stderr)

    def test_percent_escape_mismatch_fails(self):
        # Base has a real %2$s; locale dropped it and only kept %% escapes.
        self._write_both("100%% %2$s %1$s", "100%% erledigt")
        r = run_checker(self.root)
        self.assertEqual(r.returncode, 1, r.stdout)
        self.assertIn("parity-format-args", r.stdout)

    def test_format_args_json_shape(self):
        self._write_both("Hello %1$s %2$d", "Hallo %1$s %2$s")
        r = run_checker(self.root, "--json")
        self.assertEqual(r.returncode, 1, r.stdout)
        data = json.loads(r.stdout)
        matches = [f for f in data["findings"] if f["rule"] == "parity-format-args"]
        self.assertEqual(len(matches), 1)
        f = matches[0]
        self.assertEqual(set(f), {"path", "line", "rule", "severity", "message"})
        self.assertEqual(f["severity"], "fail")
        self.assertEqual(data["summary"]["failures"], 1)
        self.assertEqual(data["summary"]["total"], 1)

    def test_plurals_item_format_args_mismatch_fails(self):
        self.write_plurals(
            "values",
            [("msgs", [("one", "%d message"), ("other", "%d messages")])],
        )
        self.write_plurals(
            "values-de",
            [("msgs", [("one", "%s Nachricht"), ("other", "%d Nachrichten")])],
        )
        r = run_checker(self.root)
        self.assertEqual(r.returncode, 1, r.stdout)
        self.assertIn("parity-format-args", r.stdout)


class HardcodedTests(Case):
    def test_pure_hardcoded_fails(self):
        self.write(MAIN_KT, 'fun F() { Text("Hello") }\n')
        r = run_checker(self.root)
        self.assertEqual(r.returncode, 1, r.stdout)
        self.assertIn("hardcoded-pure", r.stdout)
        self.assertIn("Hello", r.stdout)

    def test_allowlisted_pure_passes(self):
        self.write(MAIN_KT, 'fun F() { Text("Hello") }\n')
        self.write_allowlist([f"{MAIN_KT}:Hello # intentional test string"])
        r = run_checker(self.root)
        self.assertEqual(r.returncode, 0, r.stdout)
        self.assertNotIn("hardcoded-pure", r.stdout)
        self.assertNotIn("allowlist-stale", r.stdout)

    def test_interpolated_warn_only_exit0(self):
        self.write(MAIN_KT, 'fun F(name: String) { Text("Hello $name") }\n')
        r = run_checker(self.root)
        self.assertEqual(r.returncode, 0, r.stdout)
        self.assertIn("hardcoded-interpolated", r.stdout)
        self.assertIn("failures=0", r.stdout)

    def test_toast_pure_literal_fails(self):
        self.write(
            MAIN_KT,
            'fun F(ctx: Context) { Toast.makeText(ctx, "Saved", '
            "Toast.LENGTH_SHORT).show() }\n",
        )
        r = run_checker(self.root)
        self.assertEqual(r.returncode, 1, r.stdout)
        self.assertIn("hardcoded-pure", r.stdout)
        self.assertIn("Saved", r.stdout)

    def test_comment_and_log_lines_excluded(self):
        self.write(
            MAIN_KT,
            '// Text("Hidden") is in a comment\n'
            'val y = 1 // Text("AlsoHidden") trailing comment\n'
            'fun F() { Log.d("TAG", Text("Logged")) }\n'
            'fun G() { println(Text("Printed")) }\n'
            'fun H() { Text(text = stringResource(R.string.hello)) }\n',
        )
        r = run_checker(self.root)
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertNotIn("hardcoded-", r.stdout)

    def test_stale_allowlist_entry_warns_not_crashes(self):
        self.write_allowlist([f"{MAIN_KT}:NoSuchLiteral # stale"])
        r = run_checker(self.root)
        self.assertEqual(r.returncode, 0, r.stdout)
        self.assertIn("allowlist-stale", r.stdout)
        self.assertIn("failures=0", r.stdout)


class RtlTests(Case):
    def test_rtl_attr_fails(self):
        self.write(
            MAIN_KT,
            "fun F() { val m = Modifier.paddingLeft(4.dp) }\n",
        )
        r = run_checker(self.root)
        self.assertEqual(r.returncode, 1, r.stdout)
        self.assertIn("rtl-attr", r.stdout)
        self.assertIn("paddingLeft", r.stdout)

    def test_ltr_pin_warns_exit0(self):
        self.write(
            MAIN_KT,
            "fun F() { val s = MaterialTheme.typography.bodySmall.copy("
            "textDirection = TextDirection.Ltr) }\n",
        )
        r = run_checker(self.root)
        self.assertEqual(r.returncode, 0, r.stdout)
        self.assertIn("rtl-ltr-pin", r.stdout)
        self.assertIn("failures=0", r.stdout)

    def test_manifest_without_localeconfig_warns(self):
        self.write(
            "app/src/main/AndroidManifest.xml",
            '<?xml version="1.0" encoding="utf-8"?>\n'
            '<manifest xmlns:android="http://schemas.android.com/apk/res/android">\n'
            '    <application android:supportsRtl="true" />\n'
            "</manifest>\n",
        )
        r = run_checker(self.root)
        self.assertEqual(r.returncode, 0, r.stdout)
        self.assertIn("manifest-locale-config", r.stdout)


class CliTests(Case):
    def test_missing_root_exit2(self):
        r = run_checker(Path(self._t.name) / "does-not-exist")
        self.assertEqual(r.returncode, 2, r.stdout + r.stderr)

    def test_json_output(self):
        r = run_checker(self.root, "--json")
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        data = json.loads(r.stdout)
        self.assertEqual(data["summary"]["failures"], 0)
        self.assertEqual(data["findings"], [])
        self.assertEqual(data["stats"]["modules"][0]["base_keys"], 2)


class RealTreeTests(unittest.TestCase):
    def test_real_tree_exit0(self):
        r = run_checker(ROOT)
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertIn("failures=0", r.stdout)
        # Parity clean, pure literals only via the shipped allowlist.
        self.assertNotIn("parity-", r.stdout)
        self.assertNotIn("hardcoded-pure", r.stdout)
        self.assertNotIn("rtl-attr", r.stdout)
        self.assertNotIn("allowlist-stale", r.stdout)


if __name__ == "__main__":
    unittest.main()
