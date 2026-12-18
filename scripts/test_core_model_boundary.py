"""Tests for check_core_model.py (#11 slice 1).

Hermetic: tempfile copies of the real settings, Gradle and model sources are
mutated only inside the copy; the real tree is also checked read-only.
Mutation cases mirror test_feature_flags.py and must genuinely fail
`problems`.
"""

import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
CHK = HERE / "check_core_model.py"
sys.path.insert(0, str(HERE))
import check_core_model as core  # noqa: E402

CALL_LINE_ID = "core-model/src/main/kotlin/org/evensteven/phone/model/CallLineId.kt"


def copy_tree(dest):
    dest = Path(dest)
    for rel in ("settings.gradle.kts", "app/build.gradle.kts"):
        target = dest / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(ROOT / rel, target)
    shutil.copytree(ROOT / "core-model", dest / "core-model")
    shutil.copytree(
        ROOT / "app/src/main/java/org/evensteven/phone/model",
        dest / "app/src/main/java/org/evensteven/phone/model",
    )
    return dest


class CoreModelBoundary(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = copy_tree(self._tmp.name)

    def assert_problem(self, needle):
        found = core.problems(self.root)
        self.assertTrue(found, "mutation must fail the checker")
        self.assertTrue(any(needle in p for p in found), found)

    def append(self, rel, text):
        p = self.root / rel
        p.write_text(p.read_text() + text)

    def test_real_tree_is_green(self):
        self.assertEqual(core.problems(ROOT), [])

    def test_copied_tree_is_green(self):
        self.assertEqual(core.problems(self.root), [])

    def test_cli_exit_zero_on_real_tree(self):
        r = subprocess.run(
            [sys.executable, "-B", str(CHK), str(ROOT)],
            capture_output=True,
            text=True,
        )
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertIn("0 violation(s)", r.stdout)

    def test_android_import_fails(self):
        self.append(CALL_LINE_ID, "\nimport android.os.Build\n")
        self.assert_problem("Android import")

    def test_androidx_import_fails(self):
        self.append(CALL_LINE_ID, "\nimport androidx.compose.runtime.Immutable\n")
        self.assert_problem("AndroidX import")

    def test_app_r_reference_fails(self):
        self.append(CALL_LINE_ID, "\nval leaked = org.evensteven.phone.R.string.app_name\n")
        self.assert_problem("app R reference")

    def test_string_res_fails(self):
        self.append(CALL_LINE_ID, "\n@StringRes val leaked: Int = 0\n")
        self.assert_problem("@StringRes")

    def test_project_dependency_fails(self):
        self.append(
            "core-model/build.gradle.kts",
            '\ndependencies {\n    implementation(project(":feature-api"))\n}\n',
        )
        self.assert_problem("project(")

    def test_linphone_dependency_fails(self):
        self.append(
            "core-model/build.gradle.kts",
            "\ndependencies {\n    implementation(libs.linphone.sdk)\n}\n",
        )
        self.assert_problem("linphone")

    def test_android_library_plugin_fails(self):
        p = self.root / "core-model/build.gradle.kts"
        p.write_text(p.read_text().replace("`java-library`", "`com.android.library`"))
        self.assert_problem("java-library")

    def test_missing_app_dependency_fails(self):
        p = self.root / "app/build.gradle.kts"
        p.write_text(
            p.read_text().replace('implementation(project(":core-model"))', "")
        )
        self.assert_problem("core-model")

    def test_missing_settings_include_fails(self):
        p = self.root / "settings.gradle.kts"
        p.write_text(p.read_text().replace('", ":core-model"', '"'))
        self.assert_problem(":core-model")

    def test_resurrected_moved_file_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/model/AudioCodec.kt"
        p.write_text("package org.evensteven.phone.model\n")
        self.assert_problem("moved file still in app")

    def test_callline_redeclaration_fails(self):
        # App CallLine.kt was fully moved to :core-model (#14 extraction);
        # resurrecting it with a CallLineId declaration must fail.
        p = self.root / "app/src/main/java/org/evensteven/phone/model/CallLine.kt"
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(
            "package org.evensteven.phone.model\n\nsealed class CallLineId\n"
        )
        self.assert_problem("still declares CallLineId")

    def test_resurrected_moved_type_fails(self):
        # RecordState & friends moved to :core-model (#11 UnifiedCall leaf
        # slice); redeclaring one in app sources must fail.
        p = self.root / "app/src/main/java/org/evensteven/phone/model/UnifiedCall.kt"
        p.write_text(p.read_text() + "\nenum class RecordState { OFF }\n")
        self.assert_problem("moved type still declared in app")

    def test_missing_moved_type_in_core_model_fails(self):
        for p in (self.root / "core-model/src/main/kotlin").rglob("*.kt"):
            text = p.read_text()
            if "enum class RecordState" in text:
                p.write_text(text.replace(
                    "enum class RecordState", "enum class RecordStateRemoved"
                ))
        self.assert_problem("core-model no longer declares RecordState")

    def test_enum_reorder_fails(self):
        p = self.root / CALL_LINE_ID
        text = p.read_text().replace(
            "enum class ListTapBehavior {\n    SMART_REMEMBER,\n    ALWAYS_SELECTED_LINE,\n    ALWAYS_ASK\n}",
            "enum class ListTapBehavior {\n    ALWAYS_ASK,\n    SMART_REMEMBER,\n    ALWAYS_SELECTED_LINE\n}",
        )
        p.write_text(text)
        self.assert_problem("ListTapBehavior")

    def test_storage_prefix_change_fails(self):
        p = self.root / CALL_LINE_ID
        p.write_text(
            p.read_text().replace(
                'private const val SIM2_PREFIX = "sim2:"',
                'private const val SIM2_PREFIX = "sim3:"',
            )
        )
        self.assert_problem("SIM2_PREFIX")


    def test_resurrected_provider_preset_in_app_fails(self):
        # ProviderPreset moved to :core-model (#11 slice 2, de-resourced);
        # redeclaring it in app SipAccount.kt must fail.
        p = self.root / "app/src/main/java/org/evensteven/phone/model/SipAccount.kt"
        p.write_text(p.read_text() + "\nenum class ProviderPreset { CUSTOM }\n")
        self.assert_problem("moved type still declared in app")

    def test_provider_preset_entry_rename_fails(self):
        # ProviderPreset is persisted by .name (SipAccountRecords valueOf);
        # renaming an entry in core-model must fail the entry-order pin.
        target = self.root / "core-model/src/main/kotlin/org/evensteven/phone/model/SipEnums.kt"
        text = target.read_text()
        self.assertIn("    CUSTOM(\n", text)
        target.write_text(text.replace("    CUSTOM(\n", "    CUSTOM_REMOVED(\n", 1))
        self.assert_problem("ProviderPreset")

    def test_resurrected_signaling_proxy_type_in_app_sip_fails(self):
        # SignalingProxyType moved to :core-model out of app's sip package
        # (SignalingRoute.kt); redeclaring it there must fail even though
        # the model-package scan cannot see that directory.
        p = self.root / "app/src/main/java/org/evensteven/phone/sip/SignalingRoute.kt"
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(
            "package org.evensteven.phone.sip\n\nenum class SignalingProxyType { NONE }\n"
        )
        self.assert_problem("app sip package")


    def test_resurrected_sip_account_in_app_fails(self):
        # SipAccount/AccountStatus moved to :core-model (SipAccountData.kt);
        # redeclaring SipAccount in the app model package must fail. The
        # app SipAccount.kt label-extension remainder stays legitimate.
        p = self.root / "app/src/main/java/org/evensteven/phone/model/SipAccount.kt"
        p.write_text(p.read_text() + "\ndata class SipAccount(val id: String)\n")
        self.assert_problem("moved type still declared in app")


if __name__ == "__main__":
    unittest.main(verbosity=2)
