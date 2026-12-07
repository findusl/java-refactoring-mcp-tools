# Releasing the Git fork

This fork ships from `main` on [GitHub Releases](https://github.com/findusl/java-refactoring-mcp-tools/releases).
Use a patch release for bug fixes (1.1.0 → 1.1.1) and a minor release for new features
(1.1.1 → 1.2.0). Keep the plugin ID stable. There is no Marketplace upload or separate distribution branch.

## 1. Prepare

Use Python 3.9+, Git, GitHub CLI authenticated with write access to this fork, JDK 21 for Gradle
and a JDK 25 toolchain. Confirm that `origin` is this fork. Check both `git var GIT_AUTHOR_IDENT`
and `git var GIT_COMMITTER_IDENT` before committing or tagging. Configure identity locally if needed.

- Bump `pluginVersion` in `gradle.properties`. Add the newest `## 1.2.0 — YYYY-MM-DD` section at
  the top of [CHANGELOG.md](CHANGELOG.md). It becomes the GitHub release body. Include migration steps.
- Update the tool reference, compatibility range and README if their contracts changed.
- Run `python3 scripts/release.py`. This runs tests, packages the ZIP, checks the plugin structure,
  validates embedded metadata and licenses, then prepares release notes, SHA-256 and the IntelliJ
  update feed. Review warnings and `build/release/<version>/`. Use `--offline` for a populated Gradle cache.
- Check the ZIP in a disposable IDEA project. Follow the [MCP acceptance checklist](.agents/skills/java-refactor-e2e/SKILL.md)
  for changed tools. Check discovery, one successful write, a refusal, commit paths and diagnostics.
  For changes to Git or formatting, test a project with a real format task as well.
- Commit the reviewed changes. Keep the checkout clean. Never commit archives, signing keys or build output.

## 2. Tag and stage

Run from the repository root. Use an annotated tag and push without force.

```sh
tag="v$(sed -n 's/^pluginVersion=//p' gradle.properties)"
git tag -a "$tag" -m "Java Refactoring MCP Tools $tag"
git push --atomic origin main "$tag"
python3 scripts/release.py --draft
```

The script requires local and remote `main` and the tag to identify the same commit.
It creates a **draft**, downloads all three uploaded files again and compares their bytes.
Review the draft and make sure its ZIP digest matches the tested candidate before publishing.
If anything fails, leave it unpublished and inspect the draft. Never replace an existing public release.

## 3. Publish and verify

```sh
gh release edit "$tag" --repo findusl/java-refactoring-mcp-tools --draft=false --latest
gh release view "$tag" --repo findusl/java-refactoring-mcp-tools --web
```

Download `SHA256SUMS` and the versioned ZIP into an empty folder. Run `shasum -a 256 -c SHA256SUMS`.
Check that [the update feed](https://github.com/findusl/java-refactoring-mcp-tools/releases/latest/download/updatePlugins.xml)
returns the new ID, version, build range and working versioned ZIP URL. Mark only releases ready
for IDE users as latest. The feed follows that designation. If a release is defective, point latest
back to a compatible release if available and ship a fix with a higher version.

GitHub ZIPs are unsigned. Checksums detect corruption and identify the tested bytes. They do not
replace code signing. Revisit signing with a dedicated fork key before changing this policy.
