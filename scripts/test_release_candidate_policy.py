import itertools
import os
from pathlib import Path
import subprocess
import sys
import textwrap
import unittest
from scripts import release_candidate_policy as policy


class ReleaseCandidatePolicyTest(unittest.TestCase):
    def test_ordinary_public_and_private_builds_remain_allowed(self):
        for event in ('push', 'workflow_dispatch'):
            for publish in (False, True):
                policy.validate(event, publish, False, False, 'branch', policy.DEVELOPMENT_BRANCH)

    def test_push_publication_rejects_other_branches_and_missing_ref_context(self):
        for branch in ('master', 'codex/censor-pipeline-v2', 'codex/ui-v3', 'codex/p2p-sync',
                       'fix/launcher-shortcut-thread', 'dev/agp-9.5.0', ''):
            with self.subTest(branch=branch), self.assertRaises(ValueError):
                policy.validate('push', True, False, False, 'branch', branch)
        with self.assertRaises(ValueError):
            policy.validate('push', True, False, False)
        policy.validate('push', True, False, False, 'tag', 'v0.6.6')

    def test_real_cli_rejects_stale_branch_publication(self):
        common = [sys.executable, str(Path(policy.__file__)), '--event-name', 'push',
                  '--ref-type', 'branch', '--publish-release', 'true',
                  '--immediate-quality-experiment', 'false', '--replacement-lab-candidate', 'false']
        for branch, expected in ((policy.DEVELOPMENT_BRANCH, 0),
                                 ('fix/launcher-shortcut-thread', 2), ('dev/agp-9.5.0', 2),
                                 ('codex/censor-pipeline-v2', 2), ('codex/profile-journal', 2)):
            actual = subprocess.run(common + ['--ref-name', branch], capture_output=True)
            self.assertEqual(expected, actual.returncode, actual.stderr)

    def test_workflow_trigger_uses_only_the_development_branch(self):
        source = (Path(__file__).resolve().parents[1] / '.github/workflows/release.yml').read_text(encoding='utf-8')
        trigger = source.split('  workflow_dispatch:', 1)[0]
        self.assertEqual('dev', policy.DEVELOPMENT_BRANCH)
        branches = trigger.split('    branches:\n', 1)[1].split('    tags:', 1)[0]
        self.assertEqual(['- dev'], [line.strip() for line in branches.splitlines() if line.strip()])
        self.assertIn("DEV_BUILD: ${{ github.event_name == 'push' && github.ref == 'refs/heads/dev' }}", source)
        self.assertNotIn('branches-ignore:', trigger)
        self.assertIn('      - "!v*-rc*"', trigger)
        self.assertIn('--ref-type "$GITHUB_REF_TYPE"', source)
        self.assertIn('--ref-name "$GITHUB_REF_NAME"', source)

    def test_workflow_requires_prior_rc_for_stable_before_restoring_keys(self):
        source = (Path(__file__).resolve().parents[1] / '.github/workflows/release.yml').read_text(encoding='utf-8')
        guard = '      - name: Require a published release candidate before stable signing\n'
        qualification = '      - name: Require canonical CI for release content\n'
        signing = '      - name: Restore release signing key\n'
        self.assertLess(source.index(guard), source.index(qualification))
        self.assertLess(source.index(qualification), source.index(signing))
        stable = source.split(guard, 1)[1].split(qualification, 1)[0]
        self.assertIn("if: env.PUBLISH_RELEASE == 'true' && env.DEV_BUILD != 'true'", stable)
        self.assertIn('scripts/require_published_rc.py --repository "$GITHUB_REPOSITORY"', stable)
        self.assertIn('--run-id "$GITHUB_RUN_ID" --stable-tag "$RELEASE_TAG"', stable)
        ci = source.split(qualification, 1)[1].split('      - name:', 1)[0]
        self.assertIn('if [[ "$DEV_BUILD" == "true" ]]; then\n'
                      '            wait_args+=(--wait-for-dev-ci --allow-same-tree-pr-ci)\n'
                      '          fi', ci)

    def test_manual_private_flags_are_allowed(self):
        for immediate, replacement in itertools.product((False, True), repeat=2):
            policy.validate('workflow_dispatch', False, immediate, replacement)

    def test_active_rc_gate_checks_dev_pr_and_public_release_boundaries(self):
        root = Path(__file__).resolve().parents[1]
        ci = (root / '.github/workflows/android-ci.yml').read_text(encoding='utf-8')
        release = (root / '.github/workflows/release.yml').read_text(encoding='utf-8')
        guard = 'scripts/require_active_rc.py --repository "$GITHUB_REPOSITORY" --tag '
        preview = ci.split('      - name: Check the release tag for a dev merge\n', 1)[1].split('      - name:', 1)[0]
        self.assertIn("if: steps.scope.outputs.change_scope == 'android' && github.event_name == 'pull_request' && github.base_ref == 'dev'", preview)
        self.assertIn('BASE_REVISION: ${{ github.event.pull_request.base.sha }}', preview)
        self.assertIn('scripts/require_active_rc.py --repository "$GITHUB_REPOSITORY"', preview)
        self.assertIn('--resolve-dev-candidate --previous-revision "$BASE_REVISION"', preview)
        self.assertIn('--resolve-dev-candidate --previous-revision "$PUSH_BEFORE"', release)
        self.assertIn('--resolved-release-candidate "$RESOLVED_RC"', release)
        self.assertLess(release.index('      - name: Resolve publication identity'), release.index(guard))
        self.assertLess(release.index(guard), release.index('      - name: Restore release signing key'))
        signing = release.split('      - name: Enforce the active release candidate series\n', 1)[1].split('      - name:', 1)[0]
        self.assertIn("if: env.PUBLISH_RELEASE == 'true'", signing)
        self.assertIn(guard + '"$RELEASE_TAG"', signing)
        final = release.split(guard + '"$RELEASE_TAG"', 2)[2].split('gh release edit "${RELEASE_TAG}" --draft=false', 1)[0]
        self.assertIn('if [[ "$DEV_BUILD" != "true" ]]; then', final)
        self.assertIn('scripts/require_published_rc.py --repository "$GITHUB_REPOSITORY"', final)
        self.assertIn('--run-id "$GITHUB_RUN_ID" --stable-tag "$RELEASE_TAG"', final)

    def test_every_public_experimental_combination_is_rejected(self):
        for event in ('push', 'workflow_dispatch'):
            for flags in ((True, False), (False, True), (True, True)):
                with self.assertRaises(ValueError):
                    policy.validate(event, True, *flags)

    def test_automatic_private_experimental_build_is_also_rejected(self):
        for flags in ((True, False), (False, True), (True, True)):
            with self.assertRaises(ValueError):
                policy.validate('push', False, *flags)

    def test_strings_and_integers_do_not_become_booleans(self):
        for value in ('false', 'true', 0, 1, None):
            with self.assertRaises(ValueError):
                policy.validate('workflow_dispatch', value, False, False)
            with self.assertRaises(ValueError):
                policy.validate('workflow_dispatch', False, value, False)
            with self.assertRaises(ValueError):
                policy.validate('workflow_dispatch', False, False, value)

    def test_cli_spelling_is_strict(self):
        self.assertTrue(policy.boolean('true'))
        self.assertFalse(policy.boolean('false'))
        for value in ('True', 'FALSE', '1', '', ' true', 'false '):
            with self.assertRaises(ValueError):
                policy.boolean(value)

    def test_real_cli_exit_propagates_rejection(self):
        script = Path(policy.__file__)
        common = [sys.executable, str(script), '--event-name', 'workflow_dispatch',
                  '--immediate-quality-experiment', 'false', '--replacement-lab-candidate', 'true']
        accepted = subprocess.run(common + ['--publish-release', 'false'], capture_output=True)
        refused = subprocess.run(common + ['--publish-release', 'true'], capture_output=True)
        self.assertEqual(accepted.returncode, 0)
        self.assertNotEqual(refused.returncode, 0)
        self.assertNotIn(b'policy verified', refused.stdout)

    def test_workflow_wires_both_flag_and_verified_packaged_value(self):
        source = (Path(__file__).resolve().parents[1] / '.github/workflows/release.yml').read_text(encoding='utf-8')
        self.assertIn('replacement_lab_candidate:', source)
        self.assertIn("github.event_name == 'workflow_dispatch' && inputs.replacement_lab_candidate || false", source)
        self.assertIn('--replacement-lab-candidate "$REPLACEMENT_LAB_CANDIDATE"', source)
        self.assertIn('-PreplacementLabCandidate=${REPLACEMENT_LAB_CANDIDATE}', source)
        self.assertIn('REPLACEMENT_LAB_CANDIDATE = ${REPLACEMENT_LAB_CANDIDATE};', source)
        self.assertIn('"replacementLabCandidate": os.environ["REPLACEMENT_LAB_CANDIDATE"] == "true"', source)

    def test_workflow_private_provenance_records_actual_ci_identity(self):
        source = (Path(__file__).resolve().parents[1] / '.github/workflows/release.yml').read_text(encoding='utf-8')
        private = source.split('      - name: Record private signed-build provenance\n', 1)[1].split('      - name: Upload', 1)[0]
        self.assertIn('VERSION_CODE: ${{ steps.version.outputs.version_code }}', private)
        self.assertIn('"versionCode": int(os.environ["VERSION_CODE"])', private)
        self.assertIn('"ciRunNumber": int(os.environ["CI_RUN_NUMBER"])', private)
        self.assertIn('"sharedCiVersion": os.environ["REPLACEMENT_LAB_CANDIDATE"] == "true"', private)

    def test_actual_workflow_shell_keeps_metadata_and_gradle_ci_identity_aligned(self):
        # Exercise the actual shell blocks, replacing only external commands with inert functions.
        if sys.platform == 'win32':
            bash = Path('C:/Program Files/Git/bin/bash.exe')
            self.assertTrue(bash.is_file(), 'Git Bash is required for the workflow shell contract')
        else:
            bash = Path('/bin/bash')
        source = (Path(__file__).resolve().parents[1] / '.github/workflows/release.yml').read_text(encoding='utf-8')
        version = source.split('          if [[ "$DEV_BUILD" == "true" ]]; then\n', 1)[1].split('      - name: Resolve publication identity', 1)[0]
        version = textwrap.dedent('          if [[ "$DEV_BUILD" == "true" ]]; then\n' + version)
        build = source.split('          build_args=(', 1)[1].split('          if [[ "$PUBLISH_RELEASE" == "true" ]]; then', 1)[0]
        build = textwrap.dedent('          build_args=(' + build)
        for dev, publish, replacement, release_candidate, expected_ci in (
                (True, True, False, '', True), (True, True, False, '0.9-rc1', True),
                (False, True, False, '', True), (False, False, True, '', True),
                (False, False, False, '', False)):
            with self.subTest(dev=dev, publish=publish, replacement=replacement, rc=release_candidate):
                environment = dict(os.environ, DEV_BUILD=str(dev).lower(), PUBLISH_RELEASE=str(publish).lower(),
                    REPLACEMENT_LAB_CANDIDATE=str(replacement).lower(), CI_RUN_NUMBER='128', DEV_SEQUENCE='2',
                    RELEASE_TAG='v0.6.5', GITHUB_OUTPUT='unused', IMMEDIATE_QUALITY_EXPERIMENT='false',
                    RESOLVED_RC=release_candidate, RELEASE_CANDIDATE=release_candidate)
                code = 'set -euo pipefail\npython3() { printf "%s\\n" "$*"; }\ngit() { return 0; }\n' + version
                actual = subprocess.run([str(bash), '--noprofile', '--norc', '-c', code], env=environment, capture_output=True, text=True)
                self.assertEqual(actual.returncode, 0, actual.stderr)
                self.assertEqual('--ci-run-number 128' in actual.stdout, expected_ci)
                self.assertEqual('--dev-build' in actual.stdout, dev)
                self.assertEqual('--dev-sequence 2' in actual.stdout, dev)
                self.assertEqual('--resolved-release-candidate' in actual.stdout, dev)
                if dev and release_candidate:
                    self.assertIn('--resolved-release-candidate ' + release_candidate, actual.stdout)
                actual = subprocess.run([str(bash), '--noprofile', '--norc', '-c',
                    'set -euo pipefail\n' + build + '\nprintf "%s\\n" "${build_args[@]}" "$bundled_candidate"'],
                    env=environment, capture_output=True, text=True)
                self.assertEqual(actual.returncode, 0, actual.stderr)
                self.assertEqual('-PciRunNumber=128' in actual.stdout.splitlines(), expected_ci)
                self.assertEqual('-PdevSequence=2' in actual.stdout.splitlines(), dev)
                self.assertEqual('-PciReleaseCandidate=0.9-rc1' in actual.stdout.splitlines(),
                                 bool(release_candidate))
                self.assertEqual(actual.stdout.splitlines()[-1], str(bool(release_candidate)).lower())


if __name__ == '__main__':
    unittest.main()
