#!/usr/bin/env python3
"""Build a release locally. Only --draft writes to GitHub. See RELEASING.md."""
import argparse
import hashlib
import io
import os
from pathlib import Path
import re
import subprocess
import tempfile
import xml.etree.ElementTree as ET
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
REPO = "findusl/java-refactoring-mcp-tools"
URL = f"https://github.com/{REPO}"
PLUGIN_ID = "io.github.findusl.java.refactoring.mcp"


def require(condition, message):
    if not condition:
        raise SystemExit(message)


def git(*args):
    return subprocess.check_output(["git", *args], text=True).strip()


def check_tag(tag):
    require(git("branch", "--show-current") == "main" and not git("status", "--porcelain"),
            "Draft from a clean main checkout.")
    head = git("rev-parse", "HEAD")
    require(git("rev-parse", tag + "^{commit}") == head, "Local tag must point to HEAD.")
    refs = git("ls-remote", URL + ".git", "refs/heads/main", f"refs/tags/{tag}^{{}}")
    remote = dict(line.split()[::-1] for line in refs.splitlines())
    require(remote.get("refs/heads/main") == remote.get(f"refs/tags/{tag}^{{}}") == head,
            "Push main and the annotated tag to the fork before drafting.")


def package_metadata(archive, props):
    with ZipFile(archive) as dist:
        require(dist.testzip() is None, "Damaged archive.")
        jar = dist.read(f"java-refactoring-mcp-tools/lib/{archive.stem}.jar")
    with ZipFile(io.BytesIO(jar)) as plugin:
        for source in ("LICENSE", "licenses/kotlinx-serialization.txt"):
            require(plugin.read("META-INF/licenses/" + Path(source).name) == Path(source).read_bytes(),
                    f"Incorrect license file for {source}.")
        root = ET.fromstring(plugin.read("META-INF/plugin.xml"))
    for key, expected in [("id", PLUGIN_ID), ("version", props["pluginVersion"]),
                          ("name", props["pluginName"]), ("vendor", "findusl")]:
        require(root.findtext(key) == expected, f"Unexpected plugin {key}.")
    require(root.find("idea-version").attrib == {
        "since-build": props["pluginSinceBuild"], "until-build": props["pluginUntilBuild"]
    }, "IDE compatibility mismatch.")
    return root


def prepare(archive, props, notes):
    descriptor = package_metadata(archive, props)
    version = props["pluginVersion"]
    release = ROOT / "build" / "release" / version
    release.mkdir(parents=True, exist_ok=True)
    url = f"{URL}/releases/download/v{version}/{archive.name}"
    feed = ET.Element("plugins")
    plugin = ET.SubElement(feed, "plugin", id=PLUGIN_ID, version=version, url=url)
    for element in descriptor:
        if element.tag in {"idea-version", "name", "description", "depends", "change-notes"}:
            plugin.append(element)
    ET.indent(feed)
    xml = release / "updatePlugins.xml"
    ET.ElementTree(feed).write(xml, encoding="utf-8", xml_declaration=True)
    checksum = release / "SHA256SUMS"
    digest = hashlib.sha256(archive.read_bytes()).hexdigest()
    checksum.write_text(f"{digest}  {archive.name}\n", encoding="utf-8")
    body = release / "notes.md"
    body.write_text(
        notes + f"\n\n### Install\n\n[Download the plugin ZIP]({url}) and select "
        "**Settings → Plugins → ⚙ → Install Plugin from Disk**. Keep the ZIP intact. "
        "This is an unsigned GitHub build.\n\n"
        f"[Setup and updates]({URL}/blob/v{version}/README.md#installation) · "
        f"[Tool reference]({URL}/blob/v{version}/TOOLS.md)\n\n"
        f"**SHA-256**  `{digest}`\n", encoding="utf-8")
    print(checksum.read_text(), body, xml, sep="\n")
    return body, [archive, checksum, xml]


def main():
    os.chdir(ROOT)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--draft", action="store_true", help="Upload and verify a new GitHub draft")
    parser.add_argument("--offline", action="store_true", help="Use cached Gradle dependencies")
    args = parser.parse_args()
    props = dict(line.split("=", 1) for line in Path("gradle.properties").read_text().splitlines()
                 if line.startswith("plugin") and "=" in line)
    version = props["pluginVersion"]
    require(re.fullmatch(r"(?:0|[1-9][0-9]*)(?:\.(?:0|[1-9][0-9]*)){2}", version), "Expected major.minor.patch")
    tag = "v" + version
    sections = re.split(r"^## ", Path("CHANGELOG.md").read_text(encoding="utf-8"), flags=re.M)
    require(len(sections) > 1 and sections[1].startswith(version + " — "), "Missing current changelog entry.")
    notes = sections[1].partition("\n")[2].strip()
    require(notes, "Empty changelog entry.")
    if args.draft:
        check_tag(tag)
    subprocess.run(["./gradlew", "--max-workers=4", "--console=plain",
                    *(["--offline"] if args.offline else []),
                    "test", "buildPlugin", "verifyPluginStructure"], check=True)
    archive = Path("build/distributions") / f"java-refactoring-mcp-tools-{version}.zip"
    body, assets = prepare(archive, props, notes)
    if not args.draft:
        return
    check_tag(tag)
    gh = ["gh", "release"]
    subprocess.run([*gh, "create", tag, "--repo", REPO, "--verify-tag", "--draft",
                    "--title", f"Java Refactoring MCP Tools {version}", "--notes-file", body,
                    *assets], check=True)
    with tempfile.TemporaryDirectory() as tmp:
        subprocess.run([*gh, "download", tag, "--repo", REPO, "--dir", tmp], check=True)
        for asset in assets:
            require((Path(tmp) / asset.name).read_bytes() == asset.read_bytes(),
                    f"Draft asset mismatch for {asset.name}. Do not publish.")
    print(f"Verified {tag} draft. Review the notes and assets before publishing.")


if __name__ == "__main__":
    main()
