# Git workflow for the Sarga IDE plugin

## 1. Inspect the current checkout

Use the plugin repository root for Git operations. Check the branch, working tree, and staging area before changing them.

```sh
git status --short --branch
git diff
git diff --cached
```

Keep unrelated user edits and their staging intact. Verify which repository and branch will receive the work. Use the branch specified by the user. Put the catalogue design and workflow policy on `main` for review. Create the implementation branch from the reviewed `main` after the user approves it. Use the `codex/` prefix when the user gives no branch name.

## 2. Prepare the intended commit

Stage the paths that belong to the requested change. Review the staged diff and check it for whitespace errors before committing.

```sh
git diff --cached --stat
git diff --cached --check
git diff --cached
```

Ensure the staged changes match the requested scope. Generated Gradle output, dependency installations, local runner configuration, and credentials belong outside the commit. The Sarga input checkout is read-only and stays outside the plugin repository history. In CI, `update-catalogue` creates that checkout in the job workspace and passes it to the plugin's generator. Only the validated catalogue files and manifest can enter the plugin's release commit.

## 3. Write and validate the message

Use **Conventional Commits for every commit**, including the final message that lands on `main` when squash merging. Use `type(scope): description` with a meaningful scope when it helps locate the change. Use `fix` for corrections, `feat` for additions, and `docs` for documentation changes. Mark breaking changes using `!` or the `BREAKING CHANGE` footer.

After the subject, add a blank line and a body that covers every important change. Write each change as one line starting with two spaces, a hyphen, and a space. Separate the bullets with blank lines. Describe the behavior, artefact, or check that changed so a reviewer can understand the commit from its message.

Until the user explicitly authorizes a release, include **exactly one** `Release: no-release` trailer at the end of every commit message. Separate the footer from the subject or body with a blank line. Apply it to fixes, features, breaking changes, catalogue updates, and maintenance. Keep the trailer in the final squash commit.

### Example commit message

```text
fix(completion): handle a missing catalogue entry

  - Keep legal SDK suggestions available when a catalogue entry is missing.

  - Verify completion with a missing entry using behavioral tests.

Release: no-release
```

For local verification, put the message in a temporary file outside the checkout and set `COMMIT_MESSAGE_FILE` to its absolute path. From the repository root, validate with the same locked Commitlint configuration used by CI and check the parsed Git footer.

```sh
(
  cd .github/workflows/commitlint
  npm ci --ignore-scripts
  ./node_modules/.bin/commitlint --config .commitlintrc.json < "$COMMIT_MESSAGE_FILE"
)
git interpret-trailers --parse < "$COMMIT_MESSAGE_FILE"
```

Confirm that the parsed footer contains `Release: no-release` once. When committing is within the request, use the validated message with `git commit --file "$COMMIT_MESSAGE_FILE"`.

## 4. Push or merge with CI enabled

Push the requested branch when the user has authorized the push. Review the final squash message before merging and retain the commit subject and trailer rules. Preserve existing commit history unless the user expressly requests a history change.

Keep normal CI enabled on `main`. Implementation-branch pushes and pull requests stay outside the CI triggers. `Release: no-release` defers release and allows CI on `main` to finish at `build`. Never use `[skip ci]`, `skip-checks`, or changes to workflow triggers to defer a release. Review the CI result for the actual revision when the task includes confirming the run.

## 5. Release and qualify candidates only with explicit authorization

A request to commit, push, merge, or run CI does not authorize a release. Wait for the user to explicitly authorize release before omitting the trailer for a release-triggering commit, dispatching release, creating a release tag, or publishing release artefacts. Apply that authorization to the specified release. Keep earlier commits and their trailers intact and use the repository's release flow for the approved release.

Use `Release: release-candidate` only when the user explicitly authorizes private
qualification for that landed main commit. A Sarga candidate dependency also
requires the immutable `Sarga-SDK-Digest` commit footer. Authorization to qualify
a candidate applies to that candidate only. Stable publication requires separate
authorization.
