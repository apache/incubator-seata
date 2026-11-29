#!/usr/bin/env python3
# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements. See the NOTICE file distributed with
# this work for additional information regarding copyright ownership.
# The ASF licenses this file to You under the Apache License, Version 2.0
# (the "License"); you may not use this file except in compliance with
# the License. You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

"""Check legal-file packaging and inventory JAR evidence in a Seata binary tarball."""

import argparse
import hashlib
import io
import json
from pathlib import Path, PurePosixPath
import re
import tarfile
import zipfile


COMPONENTS = ("seata-server", "seata-namingserver")
REFERENCE = re.compile(r"see:\s*(licenses/[\w.+-]+)")
COORDINATE = re.compile(r"^\s*([\w.-]+):([\w.-]+)\s+([\w.+-]+)(?:\s|$)", re.MULTILINE)
POM_PROPERTIES = re.compile(r"META-INF/maven/[^/]+/[^/]+/pom\.properties")


def jar_evidence(data, path):
    """Report all embedded metadata, including shaded dependencies; never guess a GAV."""
    with zipfile.ZipFile(io.BytesIO(data)) as jar:
        names = jar.namelist()
        coordinates = set()
        for name in names:
            if POM_PROPERTIES.fullmatch(name):
                properties = {}
                for line in jar.read(name).decode("utf-8", "replace").splitlines():
                    if line.strip() and not line.lstrip().startswith(("#", "!")) and "=" in line:
                        key, value = line.split("=", 1)
                        properties[key.strip()] = value.strip()
                gav = tuple(properties.get(key) for key in ("groupId", "artifactId", "version"))
                if all(gav):
                    coordinates.add(gav)
        return {
            "path": path,
            "maven_coordinates": [list(gav) for gav in sorted(coordinates)],
            "embedded_legal_files": sorted(
                name for name in names
                if PurePosixPath(name).name.upper() in
                ("LICENSE", "LICENSE.TXT", "LICENSE.MD", "NOTICE", "NOTICE.TXT", "NOTICE.MD")
                or (name.startswith("META-INF/licenses/") and not name.endswith("/"))
            ),
            "nested_jars_not_inspected": sorted(name for name in names if name.endswith(".jar")),
        }


def inspect_archive(archive):
    archive = Path(archive)
    digest = hashlib.sha512()
    with archive.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    report = {"archive": archive.name, "sha512": digest.hexdigest(),
              "errors": [], "review_notes": [], "legal_files": [], "jars": []}
    errors = report["errors"]
    entries, roots, texts = set(), set(), {}
    # Read once, without extracting archive paths to the filesystem.
    with tarfile.open(archive, "r|gz") as tar:
        for member in tar:
            path = PurePosixPath(member.name)
            if path.is_absolute() or ".." in path.parts or not path.parts:
                errors.append("Unsafe archive path: " + member.name)
                continue
            roots.add(path.parts[0])
            if not member.isfile():
                continue
            name = path.as_posix()
            if name in entries:
                errors.append("Duplicate archive file: " + name)
                continue
            entries.add(name)
            if path.name in ("LICENSE", "NOTICE", "DISCLAIMER") or "licenses" in path.parts:
                data = tar.extractfile(member).read()
                texts[name] = data.decode("utf-8", "replace")
                report["legal_files"].append(name)
            elif path.suffix == ".jar":
                try:
                    report["jars"].append(jar_evidence(tar.extractfile(member).read(), name))
                except (zipfile.BadZipFile, RuntimeError, OSError) as exc:
                    errors.append("Unreadable JAR {}: {}".format(name, exc))
    if len(roots) != 1:
        errors.append("Expected a single archive root, found: " + ", ".join(sorted(roots)))
    else:
        root = next(iter(roots))
        required = [root + "/" + name for name in ("LICENSE", "NOTICE", "DISCLAIMER")]
        for component in COMPONENTS:
            required.extend(root + "/" + component + "/" + name for name in ("LICENSE", "NOTICE"))
            if not any(jar["path"].startswith(root + "/" + component + "/lib/")
                       for jar in report["jars"]):
                errors.append("No readable dependency JARs in " + component + "/lib")
        for name in required:
            if not texts.get(name, "").strip():
                errors.append("Missing or empty legal file: " + name)
        for name, text in sorted(texts.items()):
            if PurePosixPath(name).name == "LICENSE":
                for reference in sorted(set(REFERENCE.findall(text))):
                    target = str(PurePosixPath(name).parent / reference)
                    if not texts.get(target, "").strip():
                        errors.append("{}: missing or empty {}".format(name, reference))
        for jar in report["jars"]:
            parts = PurePosixPath(jar["path"]).parts
            component = parts[1] if len(parts) > 1 and parts[1] in COMPONENTS else None
            license_path = root + ("/" + component if component else "") + "/LICENSE"
            declarations = set(COORDINATE.findall(texts.get(license_path, "")))
            jar["license_file"] = license_path
            jar["coordinates_not_listed"] = [
                gav for gav in jar["maven_coordinates"]
                if gav[0] not in ("org.apache.seata", "io.seata") and tuple(gav) not in declarations
            ]
    report["jars"].sort(key=lambda jar: jar["path"])
    report["legal_files"].sort()
    report["review_notes"] = [
        "Coordinate differences and absent Maven metadata need human review, not an automatic license verdict.",
        "All pom.properties entries are recorded; shaded metadata may describe embedded dependencies.",
        "JARs without pom.properties and nested JARs are listed for manual inspection; filenames are not proof of coordinates.",
        "Review actual license terms, Category B conditions, third-party notices and bundled frontend assets separately.",
        "The SHA-512 identifies the inspected bytes; verify it and the release signature against ASF sidecars separately.",
    ]
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path, help="Combined Seata *-incubating-bin.tar.gz")
    parser.add_argument("--json", type=Path, required=True, help="Evidence report destination")
    args = parser.parse_args()
    try:
        report = inspect_archive(args.archive)
    except (OSError, tarfile.TarError, EOFError) as exc:
        report = {"archive": args.archive.name, "errors": [str(exc)], "jars": []}
    args.json.parent.mkdir(parents=True, exist_ok=True)
    args.json.write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print("Inspected {} JARs; {} packaging errors. Report: {}".format(
        len(report["jars"]), len(report["errors"]), args.json))
    for error in report["errors"]:
        print(error)
    return 1 if report["errors"] else 0


if __name__ == "__main__":
    raise SystemExit(main())
