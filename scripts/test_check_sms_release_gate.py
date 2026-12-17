import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from check_sms_release_gate import check, main


def write_tree(root: Path, *, build: str, manifest: str) -> None:
    (root / "app/src/main").mkdir(parents=True, exist_ok=True)
    (root / "app/build.gradle.kts").write_text(build, encoding="utf-8")
    (root / "app/src/main/AndroidManifest.xml").write_text(manifest, encoding="utf-8")


CLEAN_BUILD = """\
plugins {
    id("com.android.application")
}

val smsRoleProof = providers.gradleProperty("smsRoleProof").orNull == "true"

android {
    defaultConfig {
        buildConfigField("boolean", "SMS_ROLE_PROOF", smsRoleProof.toString())
    }

    if (smsRoleProof) {
        flavorDimensions += "smsRoleScope"
        productFlavors {
            create("smsRoleProof") {
                dimension = "smsRoleScope"
                applicationIdSuffix = ".smsroleproof"
            }
        }
    }
}

dependencies {
    implementation(project(":core-model"))
    if (smsRoleProof) {
        add("smsRoleProofImplementation", project(":sms-inbound"))
        add("smsRoleProofImplementation", project(":sms-persistence"))
        add("smsRoleProofImplementation", project(":sms-provider"))
    }
}

androidComponents.beforeVariants { variant ->
    if (smsRoleProof && variant.buildType != "debug") {
        variant.enable = false
    }
}
"""

CLEAN_MANIFEST = """\
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="org.evensteven.phone">
    <uses-permission android:name="android.permission.INTERNET" />
    <uses-permission android:name="android.permission.RECORD_AUDIO" />
    <application android:label="@string/app_name">
        <service
            android:name=".service.SipForegroundService"
            android:exported="false" />
    </application>
</manifest>
"""


class SmsReleaseGate(unittest.TestCase):
    def test_clean_tree_passes(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            write_tree(root, build=CLEAN_BUILD, manifest=CLEAN_MANIFEST)
            self.assertEqual(check(root), [])

    def test_default_on_fails(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            build = CLEAN_BUILD.replace(
                'val smsRoleProof = providers.gradleProperty("smsRoleProof").orNull == "true"',
                'val smsRoleProof = providers.gradleProperty("smsRoleProof").getOrElse("true") == "true"',
            )
            write_tree(root, build=build, manifest=CLEAN_MANIFEST)
            findings = check(root)
            self.assertTrue(any("sms-proof-default-on" in f for f in findings), findings)

    def test_default_true_literal_fails(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            build = CLEAN_BUILD.replace(
                'val smsRoleProof = providers.gradleProperty("smsRoleProof").orNull == "true"',
                "val smsRoleProof = true",
            )
            write_tree(root, build=build, manifest=CLEAN_MANIFEST)
            findings = check(root)
            self.assertTrue(any("default" in f for f in findings), findings)

    def test_manifest_sms_permission_fails(self):
        for perm in ("SEND_SMS", "RECEIVE_SMS", "READ_SMS", "RECEIVE_WAP_PUSH"):
            with self.subTest(perm=perm):
                with tempfile.TemporaryDirectory() as td:
                    root = Path(td)
                    manifest = CLEAN_MANIFEST.replace(
                        '    <uses-permission android:name="android.permission.INTERNET" />',
                        f'    <uses-permission android:name="android.permission.INTERNET" />\n'
                        f'    <uses-permission android:name="android.permission.{perm}" />',
                    )
                    write_tree(root, build=CLEAN_BUILD, manifest=manifest)
                    findings = check(root)
                    self.assertTrue(
                        any("sms-manifest-permission" in f and perm in f for f in findings),
                        findings,
                    )

    def test_manifest_smsroleproof_component_fails(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            manifest = CLEAN_MANIFEST.replace(
                "    </application>",
                """        <receiver
            android:name=".sms.SmsRoleProofReceiver"
            android:exported="true" />
    </application>""",
            )
            write_tree(root, build=CLEAN_BUILD, manifest=manifest)
            findings = check(root)
            self.assertTrue(any("sms-manifest-component" in f for f in findings), findings)

    def test_manifest_component_with_smsroleproof_name_attr_fails(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            manifest = CLEAN_MANIFEST.replace(
                "    </application>",
                """        <service
            android:name="org.evensteven.phone.smsRoleProof.InboundService"
            android:exported="false" />
    </application>""",
            )
            write_tree(root, build=CLEAN_BUILD, manifest=manifest)
            findings = check(root)
            self.assertTrue(any("sms-manifest-component" in f for f in findings), findings)

    def test_source_reference_outside_gate_fails(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            build = CLEAN_BUILD + """
dependencies {
    implementation(project(":sms-inbound"))
}
"""
            write_tree(root, build=build, manifest=CLEAN_MANIFEST)
            findings = check(root)
            self.assertTrue(any("sms-proof-source-outside-gate" in f for f in findings), findings)

    def test_ungated_implementation_call_fails(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            build = CLEAN_BUILD.replace(
                """    if (smsRoleProof) {
        add("smsRoleProofImplementation", project(":sms-inbound"))
        add("smsRoleProofImplementation", project(":sms-persistence"))
        add("smsRoleProofImplementation", project(":sms-provider"))
    }""",
                """    add("smsRoleProofImplementation", project(":sms-inbound"))""",
            )
            write_tree(root, build=build, manifest=CLEAN_MANIFEST)
            findings = check(root)
            self.assertTrue(any("sms-proof-source-outside-gate" in f for f in findings), findings)

    def test_comment_mentions_do_not_fail(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            build = CLEAN_BUILD.replace(
                'val smsRoleProof = providers.gradleProperty("smsRoleProof").orNull == "true"',
                'val smsRoleProof = providers.gradleProperty("smsRoleProof").orNull == "true"\n'
                '// NOTE: :sms-inbound :sms-persistence :sms-provider and smsRoleProofImplementation\n'
                '// are gated. Do not add SEND_SMS or SmsRoleProofReceiver to release manifest.',
            )
            manifest = CLEAN_MANIFEST.replace(
                "    </application>",
                "        <!-- smsRoleProof SmsRoleProofReceiver SEND_SMS would be bad but this is a comment -->\n"
                "    </application>",
            )
            write_tree(root, build=build, manifest=manifest)
            self.assertEqual(check(root), [])

    def test_main_exit_codes(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            write_tree(root, build=CLEAN_BUILD, manifest=CLEAN_MANIFEST)
            self.assertEqual(main(["--root", str(root)]), 0)

            bad = CLEAN_MANIFEST.replace(
                '    <uses-permission android:name="android.permission.INTERNET" />',
                '    <uses-permission android:name="android.permission.INTERNET" />\n'
                '    <uses-permission android:name="android.permission.SEND_SMS" />',
            )
            write_tree(root, build=CLEAN_BUILD, manifest=bad)
            self.assertEqual(main(["--root", str(root)]), 1)

        self.assertEqual(main(["--root", "/no/such/path/for-sms-gate-test"]), 2)

    def test_current_tree_is_clean(self):
        """The checker must pass on the real packet copies (acceptance criterion)."""
        # This test locates the packet root relative to this test file.
        here = Path(__file__).resolve()
        # files/scripts/test_check_sms_release_gate.py -> files/
        files_root = here.parents[1]
        # Only run if it looks like the packet layout.
        if (files_root / "app/build.gradle.kts").is_file():
            findings = check(files_root)
            self.assertEqual(findings, [], "current packet tree should be clean")


if __name__ == "__main__":
    unittest.main()
