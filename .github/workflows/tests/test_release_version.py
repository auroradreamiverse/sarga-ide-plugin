import unittest

from git_release_fixture import GitReleaseFixture, published
from sarga_ci.release.version import ReleaseVersion


class ReleaseVersionTest(GitReleaseFixture, unittest.TestCase):
    def setUp(self) -> None:
        super().setUp()
        self.version = ReleaseVersion(self.git, lambda: self.published_releases)

    def test_first_release_ignores_drafts_prereleases_and_unpublished_tags(self) -> None:
        self.git.git("tag", "v9.0.0", self.root)
        self.published_releases.extend([published("v8.0.0", draft=True),
                                        published("v7.0.0-rc.1", prerelease=True)])
        head = self.commit("feat(authoring)!: introduce typed project manifests")
        decision = self.version.plan(head, self.root)
        self.assertEqual(str(decision.version), "1.0.0")
        self.assertEqual(decision.outputs(), f"commit={head}\nbefore={self.root}\nversion=1.0.0\n")

    def test_deferred_breaking_footer_returns_before_contacting_the_provider(self) -> None:
        head = self.commit("fix(contracts): tighten builder validation",
                           "BREAKING CHANGE: remove an ambiguous builder\nRelease: no-release")

        def unavailable():
            raise OSError("the published-release provider is unavailable")

        decision = ReleaseVersion(self.git, unavailable).plan(head)
        self.assertIsNone(decision.version)
        self.assertIn("Release deferred", decision.summary())

    def test_deferred_breaking_change_is_included_in_the_next_eligible_release(self) -> None:
        self.mark_published("v1.2.3", self.root)
        self.commit("fix(contracts): tighten builder validation",
                    "BREAKING CHANGE: remove an ambiguous builder\nRelease: no-release")
        head = self.commit("fix(catalogue): repair a completion import")
        self.assertEqual(str(self.version.plan(head).version), "2.0.0")

    def test_feature_and_catalogue_fix_produce_minor_and_patch_versions(self) -> None:
        self.mark_published("v1.0.1", self.root)
        fix = self.commit("fix(catalogue): repair a completion import")
        self.assertEqual(str(self.version.plan(fix).version), "1.0.2")
        feature = self.commit("feat(completion): add pipeline support")
        self.assertEqual(str(self.version.plan(feature).version), "1.1.0")

    def test_maintenance_head_only_releases_if_same_push_contains_an_eligible_change(self) -> None:
        self.mark_published("v1.0.0", self.root)
        fix = self.commit("fix(catalogue): repair a completion import")
        head = self.commit("docs(readme): describe catalogue generation")
        self.assertIsNone(self.version.plan(head, fix).version)
        self.assertIsNone(self.version.plan(head).version)
        self.assertEqual(str(self.version.plan(head, self.root).version), "1.0.1")

    def test_catalogue_only_uses_the_published_bundle_baseline(self) -> None:
        self.mark_published("v1.0.0", self.root)
        fix = self.commit("fix(catalogue): refresh authoring templates")
        decision = self.version.plan(fix)
        self.assertTrue(decision.catalogue_only)
        self.assertEqual(decision.published_commit, self.root)
        self.assertEqual(str(decision.version), "1.0.1")

        self.commit("fix(completion): correct scope selection", "Release: no-release")
        next_fix = self.commit("fix(catalogue): refresh highlighting")
        self.assertFalse(self.version.plan(next_fix).catalogue_only)

    def test_head_trailer_defers_all_changes_in_same_push(self) -> None:
        self.mark_published("v1.0.0", self.root)
        self.commit("feat(completion): add pipeline support")
        head = self.commit("fix(compile): defer the new provider", "Release: no-release")
        self.assertIsNone(self.version.plan(head, self.root).version)

    def test_already_published_revision_does_not_dispatch_again(self) -> None:
        head = self.commit("fix(catalogue): repair a completion import")
        self.mark_published("v1.0.1", head)
        self.assertIsNone(self.version.plan(head, self.root).version)

    def test_published_baseline_must_be_on_main(self) -> None:
        self.git.git("switch", "-c", "experiment")
        branch = self.commit("feat(preview): try another renderer")
        self.mark_published("v1.0.0", branch)
        self.git.git("switch", "main")
        head = self.commit("fix(catalogue): repair a completion import")
        with self.assertRaisesRegex(ValueError, "outside the checked main history"):
            self.version.plan(head)

    def test_candidate_requests_count_since_stable_and_retry_from_the_same_commit(self) -> None:
        self.mark_published("v1.2.3", self.root)
        self.commit("feat(authoring): offer pipeline completions", "Release: no-release")
        first = self.commit("fix(authoring): refresh available exports", "Release: release-candidate")
        second = self.commit("fix(authoring): retain the selected syntax", "Release: release-candidate")
        self.assertEqual(self.version.plan(first).candidate_version, "1.3.0-rc.1")
        decision = self.version.plan(second)
        self.assertEqual(decision.candidate_version, "1.3.0-rc.2")
        self.assertEqual(decision, self.version.plan(second))
        self.assertIsNone(decision.version)
        self.assertIn("version=\ncandidate-version=1.3.0-rc.2\n", decision.outputs())

        stable = self.commit("fix(runtime): retain local receipts")
        self.assertEqual(str(self.version.plan(stable).version), "1.3.0")
        self.mark_published("v1.3.0", stable)
        third = self.commit("fix(runtime): keep the selected role", "Release: release-candidate")
        self.assertEqual(self.version.plan(third).candidate_version, "1.3.1-rc.1")

    def test_candidate_footer_earlier_in_a_push_cannot_dispatch_stable(self) -> None:
        self.commit("feat(authoring): offer pipeline completions", "Release: release-candidate")
        head = self.commit("docs(readme): describe supported syntax")
        decision = self.version.plan(head, self.root)
        self.assertIsNone(decision.version)
        self.assertIsNone(decision.candidate_version)

    def test_candidate_footer_spelling_position_and_sdk_digest_are_strict(self) -> None:
        for footer in ("release: release-candidate", "Release:  release-candidate",
                       "Release: release-candidate\nRelease: no-release",
                       "Release: release-candidate\n\n   Additional prose.",
                       "Release: release-candidate\nSarga-SDK-Digest: stable"):
            with self.subTest(footer=footer):
                revision = self.commit("fix(authoring): refresh the catalogue", footer)
                with self.assertRaisesRegex(ValueError, "canonical|Sarga-SDK-Digest"):
                    self.git.change(revision)
        digest = "sha256:" + "ab" * 32
        valid = self.commit("fix(authoring): refresh the catalogue",
                            f"Release: release-candidate\nSarga-SDK-Digest: {digest}")
        self.assertEqual(self.git.change(valid).sdk_candidate, digest)
