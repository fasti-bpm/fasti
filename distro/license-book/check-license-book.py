#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright Fasti BPM contributors
"""Checks that the license book lists every third-party jar a distribution ships, in that version.

Usage: check-license-book.py <license-book.txt> <distribution.zip|.tar.gz|sbom.spdx.json> [...]

Reads the Maven coordinates of each jar (from META-INF/maven/*/*/pom.properties, also inside
nested jars such as the Spring Boot application of Run) and compares them with the
"groupId:artifactId:jar:version" lines of the license book. Fasti's own artifacts
(dev.fasti.*) are skipped. Exits with 1 and lists the differences when a jar is missing or
listed with another version.
"""
import io
import re
import sys
import tarfile
import zipfile

OWN = re.compile(r"^dev\.fasti(\.|$)")
# files of the Java runtime of the image, not libraries
RUNTIME = {"jrt-fs"}


def coordinates(data, name, found):
    """Adds the coordinates of the jar (and of the jars nested in it) to found."""
    try:
        jar = zipfile.ZipFile(io.BytesIO(data))
    except zipfile.BadZipFile:
        return
    own = None
    for entry in jar.namelist():
        if entry.startswith("META-INF/maven/") and entry.endswith("/pom.properties"):
            props = dict(
                line.split("=", 1)
                for line in jar.read(entry).decode("utf-8", "replace").splitlines()
                if "=" in line and not line.startswith("#")
            )
            group, artifact, version = (props.get(k, "").strip() for k in ("groupId", "artifactId", "version"))
            # a shaded jar carries the pom.properties of what it shades: take the one that
            # matches the file name
            if group and artifact and version and name.rsplit("/", 1)[-1].startswith(artifact + "-" + version):
                own = (group, artifact, version)
    if own is None:
        # no pom.properties of its own (GraalVM, some shaded jars): artifact and version from
        # the file name; the group is matched by artifact id alone
        match = re.match(r"^(.+?)-(\d[\w.\-]*)\.jar$", name.rsplit("/", 1)[-1])
        if match:
            own = ("*", match.group(1), match.group(2))
    if own:
        found.setdefault(own[:2], set()).add(own[2])
    for entry in jar.namelist():
        if entry.endswith(".jar"):
            coordinates(jar.read(entry), entry, found)


def sbom_jars(path, found):
    """The Maven packages of an SPDX JSON SBOM (the one the release attaches for the image)."""
    import json
    with open(path, encoding="utf-8") as handle:
        document = json.load(handle)
    for package in document.get("packages", []):
        for ref in package.get("externalRefs", []):
            locator = ref.get("referenceLocator", "")
            match = re.match(r"^pkg:maven/([^/]+)/([^@]+)@([^?#]+)", locator)
            if match:
                # SBOM tools guess the group from the jar (often wrongly): match by artifact id
                found.setdefault(("*", match.group(2)), set()).add(match.group(3))


def distribution_jars(path, found):
    if path.endswith(".json"):
        sbom_jars(path, found)
    elif path.endswith(".zip"):
        with zipfile.ZipFile(path) as archive:
            for entry in archive.namelist():
                if entry.endswith(".jar"):
                    coordinates(archive.read(entry), entry, found)
    else:
        with tarfile.open(path) as archive:
            for member in archive.getmembers():
                if member.isfile() and member.name.endswith(".jar"):
                    coordinates(archive.extractfile(member).read(), member.name, found)


def main(argv):
    if len(argv) < 3:
        print(__doc__)
        return 2
    listed = {}
    with open(argv[1], encoding="utf-8") as book:
        for line in book:
            match = re.match(r"^([\w.\-]+):([\w.\-]+):jar:(\S+)$", line.strip())
            if match:
                listed.setdefault((match.group(1), match.group(2)), set()).add(match.group(3))
    shipped = {}
    for path in argv[2:]:
        distribution_jars(path, shipped)
    by_artifact = {}
    for (group, artifact), versions in listed.items():
        by_artifact.setdefault(artifact, {}).setdefault(group, set()).update(versions)
    problems = []
    for (group, artifact), versions in sorted(shipped.items()):
        if OWN.match(group) or artifact.startswith("fasti-") or artifact in RUNTIME:
            continue
        if group == "*":
            groups = by_artifact.get(artifact, {})
            if len(groups) == 1:
                group = next(iter(groups))
            elif not groups:
                for version in sorted(versions):
                    problems.append(f"missing:  ?:{artifact}:jar:{version} (no pom.properties; find its group)")
                continue
            else:
                # several groups list this artifact id: accept a version any of them lists
                known = set().union(*groups.values())
                for version in sorted(versions - known):
                    problems.append(f"version:  ?:{artifact}:jar:{version} (license book: {', '.join(sorted(known))})")
                continue
        for version in sorted(versions):
            if (group, artifact) not in listed:
                problems.append(f"missing:  {group}:{artifact}:jar:{version}")
            elif version not in listed[(group, artifact)]:
                problems.append(f"version:  {group}:{artifact}:jar:{version} "
                                f"(license book: {', '.join(sorted(listed[(group, artifact)]))})")
    print(f"{sum(len(v) for v in shipped.values())} jars checked against {len(listed)} entries")
    for problem in problems:
        print(problem)
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
