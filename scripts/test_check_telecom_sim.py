"""Tests for check_telecom_sim.py (#17 slice).

Hermetic: tempfile copies of the real settings, Gradle files and sources
are mutated only inside the copy; the real tree is also checked read-only.
"""

import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
CHK = HERE / "check_telecom_sim.py"
sys.path.insert(0, str(HERE))
import check_telecom_sim as core  # noqa: E402

GUARD = "telecom-sim/src/main/kotlin/org/evensteven/phone/telecom/CallerIdentityLookupGuard.kt"
SCREENING = "telecom-sim/src/main/kotlin/org/evensteven/phone/telecom/CallScreeningDecision.kt"
COMPOSER = "telecom-sim/src/main/kotlin/org/evensteven/phone/telecom/CellularSnapshotComposer.kt"
DTMF = "telecom-sim/src/main/kotlin/org/evensteven/phone/telecom/CellularDtmf.kt"
ACTION = "telecom-sim/src/main/kotlin/org/evensteven/phone/telecom/CellularActionTarget.kt"
BINDING = "telecom-sim/src/main/kotlin/org/evensteven/phone/telecom/InCallBinding.kt"
CONTACTS = "telecom-sim/src/main/kotlin/org/evensteven/phone/telecom/CallContacts.kt"
DUPLICATE_GUARD = "telecom-sim/src/main/kotlin/org/evensteven/phone/telecom/ScreeningDuplicateGuard.kt"
RESPOND_ONCE = "telecom-sim/src/main/kotlin/org/evensteven/phone/telecom/ScreeningRespondOnce.kt"
NOTIF = "telecom-sim/src/main/kotlin/org/evensteven/phone/telecom/CellularNotificationIdentity.kt"
SNAPSHOT = "telecom-sim/src/main/kotlin/org/evensteven/phone/telecom/CellularCallsSnapshot.kt"
PRESENTATION = "telecom-sim/src/main/kotlin/org/evensteven/phone/telecom/TelecomPresentation.kt"
PHASE = "telecom-sim/src/main/kotlin/org/evensteven/phone/telecom/TelecomCallPhase.kt"
AUDIO = "telecom-sim/src/main/kotlin/org/evensteven/phone/telecom/CellularAudioAssertPolicy.kt"
ROUTE = "telecom-sim/src/main/kotlin/org/evensteven/phone/telecom/TelecomAudioRoute.kt"
SCREENING_ACTION = "telecom-sim/src/main/kotlin/org/evensteven/phone/telecom/ScreeningRoleAction.kt"
MODELS = "telecom-sim/src/main/kotlin/org/evensteven/phone/telecom/CellularCallModels.kt"


def copy_tree(dest):
    dest = Path(dest)
    for rel in ("settings.gradle.kts", "app/build.gradle.kts"):
        target = dest / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(ROOT / rel, target)
    shutil.copytree(
        ROOT / "telecom-sim", dest / "telecom-sim",
        ignore=shutil.ignore_patterns("build"),
    )
    shutil.copytree(
        ROOT / "app/src/main/java/org/evensteven/phone/telecom",
        dest / "app/src/main/java/org/evensteven/phone/telecom",
    )
    return dest


class TelecomSimBoundary(unittest.TestCase):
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
            capture_output=True, text=True,
        )
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertIn("0 violation(s)", r.stdout)

    def test_android_import_fails(self):
        self.append(GUARD, "\nimport android.telecom.TelecomManager\n")
        self.assert_problem("forbidden import")

    def test_app_layer_import_fails(self):
        self.append(GUARD, "\nimport org.evensteven.phone.service.UnifiedCallCoordinator\n")
        self.assert_problem("forbidden import")

    def test_sip_import_fails(self):
        self.append(GUARD, "\nimport org.evensteven.phone.sip.SipEngine\n")
        self.assert_problem("forbidden import")

    def test_project_dependency_fails(self):
        self.append(
            "telecom-sim/build.gradle.kts",
            '\ndependencies {\n    implementation(project(":feature-api"))\n}\n',
        )
        self.assert_problem("project(")

    def test_android_library_plugin_fails(self):
        p = self.root / "telecom-sim/build.gradle.kts"
        p.write_text(p.read_text().replace("`java-library`", "`com.android.library`"))
        self.assert_problem("build shape")

    def test_missing_app_dependency_fails(self):
        p = self.root / "app/build.gradle.kts"
        p.write_text(
            p.read_text().replace('implementation(project(":telecom-sim"))', "")
        )
        self.assert_problem("app dependency")

    def test_missing_settings_include_fails(self):
        p = self.root / "settings.gradle.kts"
        p.write_text(p.read_text().replace('include(":telecom-sim")\n', ""))
        self.assert_problem(":telecom-sim")

    def test_resurrected_moved_file_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/telecom/CallerIdentityLookupGuard.kt"
        p.write_text("package org.evensteven.phone.telecom\n")
        self.assert_problem("moved file still in app")

    def test_android_import_in_screening_fails(self):
        self.append(SCREENING, "\nimport android.telecom.TelecomManager\n")
        self.assert_problem("forbidden import")

    def test_android_import_in_composer_fails(self):
        self.append(COMPOSER, "\nimport android.telecom.TelecomManager\n")
        self.assert_problem("forbidden import")

    def test_resurrected_composer_file_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/telecom/CellularSnapshotComposer.kt"
        p.write_text("package org.evensteven.phone.telecom\n")
        self.assert_problem("moved file still in app")

    def test_android_import_in_dtmf_fails(self):
        self.append(DTMF, "\nimport android.telecom.TelecomManager\n")
        self.assert_problem("forbidden import")

    def test_resurrected_dtmf_file_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/telecom/CellularDtmf.kt"
        p.write_text("package org.evensteven.phone.telecom\n")
        self.assert_problem("moved file still in app")

    def test_android_import_in_action_target_fails(self):
        self.append(ACTION, "\nimport android.telecom.TelecomManager\n")
        self.assert_problem("forbidden import")

    def test_resurrected_action_target_file_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/telecom/CellularActionTarget.kt"
        p.write_text("package org.evensteven.phone.telecom\n")
        self.assert_problem("moved file still in app")

    def test_android_import_in_binding_fails(self):
        self.append(BINDING, "\nimport android.telecom.InCallService\n")
        self.assert_problem("forbidden import")

    def test_resurrected_binding_file_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/telecom/InCallBinding.kt"
        p.write_text("package org.evensteven.phone.telecom\n")
        self.assert_problem("moved file still in app")

    def test_android_import_in_contacts_fails(self):
        self.append(CONTACTS, "\nimport android.provider.ContactsContract\n")
        self.assert_problem("forbidden import")

    def test_resurrected_contacts_file_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/telecom/CallContacts.kt"
        p.write_text("package org.evensteven.phone.telecom\n")
        self.assert_problem("moved file still in app")

    def test_android_import_in_duplicate_guard_fails(self):
        self.append(DUPLICATE_GUARD, "\nimport android.telecom.Call\n")
        self.assert_problem("forbidden import")

    def test_resurrected_duplicate_guard_file_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/telecom/ScreeningDuplicateGuard.kt"
        p.write_text("package org.evensteven.phone.telecom\n")
        self.assert_problem("moved file still in app")

    def test_android_import_in_respond_once_fails(self):
        self.append(RESPOND_ONCE, "\nimport android.telecom.Call\n")
        self.assert_problem("forbidden import")

    def test_resurrected_respond_once_file_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/telecom/ScreeningRespondOnce.kt"
        p.write_text("package org.evensteven.phone.telecom\n")
        self.assert_problem("moved file still in app")

    def test_missing_screening_call_key_fails(self):
        p = self.root / DUPLICATE_GUARD
        p.write_text(p.read_text().replace("fun screeningCallKey(", "fun screeningCallKeyRemoved("))
        self.assert_problem("missing declaration")

    def test_missing_presentation_decision_fails(self):
        p = self.root / PRESENTATION
        p.write_text(p.read_text().replace("fun presentationDecision(", "fun presentationDecisionRemoved("))
        self.assert_problem("missing declaration")

    def test_android_import_in_notification_identity_fails(self):
        self.append(NOTIF, "\nimport android.telecom.Call\n")
        self.assert_problem("forbidden import")

    def test_resurrected_notification_identity_file_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/telecom/CellularNotificationIdentity.kt"
        p.write_text("package org.evensteven.phone.telecom\n")
        self.assert_problem("moved file still in app")

    def test_android_import_in_snapshot_fails(self):
        self.append(SNAPSHOT, "\nimport android.telecom.TelecomManager\n")
        self.assert_problem("forbidden import")

    def test_resurrected_snapshot_file_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/telecom/CellularCallsSnapshot.kt"
        p.write_text("package org.evensteven.phone.telecom\n")
        self.assert_problem("moved file still in app")

    def test_android_import_in_presentation_fails(self):
        self.append(PRESENTATION, "\nimport android.telecom.TelecomManager\n")
        self.assert_problem("forbidden import")

    def test_android_import_in_call_phase_fails(self):
        self.append(PHASE, "\nimport android.telecom.Call\n")
        self.assert_problem("forbidden import")

    def test_android_import_in_audio_route_fails(self):
        self.append(ROUTE, "\nimport android.telecom.CallAudioState\n")
        self.assert_problem("forbidden import")

    def test_missing_supported_routes_fails(self):
        p = self.root / ROUTE
        p.write_text(p.read_text().replace("fun supportedRoutes(", "fun supportedRoutesRemoved("))
        self.assert_problem("missing declaration")

    def test_resurrected_screening_file_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/telecom/CallScreeningDecision.kt"
        p.write_text("package org.evensteven.phone.telecom\n")
        self.assert_problem("moved file still in app")

    def test_android_import_in_audio_policy_fails(self):
        self.append(AUDIO, "\nimport android.telecom.CallAudioState\n")
        self.assert_problem("forbidden import")

    def test_resurrected_audio_policy_file_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/telecom/CellularAudioAssertPolicy.kt"
        p.write_text("package org.evensteven.phone.telecom\n")
        self.assert_problem("moved file still in app")

    def test_android_import_in_screening_role_action_fails(self):
        self.append(SCREENING_ACTION, "\nimport android.telecom.TelecomManager\n")
        self.assert_problem("forbidden import")

    def test_resurrected_screening_role_action_file_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/telecom/ScreeningRoleAction.kt"
        p.write_text("package org.evensteven.phone.telecom\n")
        self.assert_problem("moved file still in app")

    def test_android_import_in_call_models_fails(self):
        self.append(MODELS, "\nimport android.telecom.Call\n")
        self.assert_problem("forbidden import")

    def test_resurrected_call_models_file_fails(self):
        p = self.root / "app/src/main/java/org/evensteven/phone/telecom/CellularCallModels.kt"
        p.write_text("package org.evensteven.phone.telecom\n")
        self.assert_problem("moved file still in app")


if __name__ == "__main__":
    unittest.main()
