---
name: just-commit
description: >-
  Use this skill when the user triggers "just-commit" or asks to fix code,
  update the app version locally, and commit changes to git without pushing to
  GitHub or triggering any GitHub Actions workflows.
---

# Just Commit (Local Fix, Version Bump & Git Commit)

Follow this workflow to apply changes, bump the version in `app/build.gradle.kts`, and create a local git commit **without** pushing to GitHub or triggering CI/CD.

## Steps

1. **Make the requested code changes or fixes**
   - Implement the fix or feature in the relevant project files.
   - **Never** run `./gradlew` builds or tests locally (per `AGENTS.md`).

2. **Bump the version locally in `app/build.gradle.kts`**
   - Increment `versionCode` by `+1`.
   - Update `versionName` following semantic versioning:
     - Patch (`x.y.Z`) for bug fixes, tweaks, or non-feature updates.
     - Minor (`x.Y.0`) for new features.
     - Major (`X.0.0`) for breaking changes.

3. **Stage and commit to local git**
   - Check `git status` and `git diff` to verify all intended changes (including `app/build.gradle.kts`) are accurate.
   - Stage the files with `git add <files>`.
   - Commit locally with a clear, descriptive message:
     `git commit -m "<type>: <summary> (v<versionName>)"`

4. **Do NOT push or trigger GitHub Actions**
   - **Never** run `git push`, `git push origin ...`, or push any `v<versionName>` tags.
   - **Never** manually trigger or dispatch any GitHub Actions workflows (e.g., via `gh workflow run`).

5. **Verify local commit**
   - Run `git status -sb` and `git log -n 1 --stat` to confirm the commit succeeded locally and no unintended files remain untracked or unstaged.
