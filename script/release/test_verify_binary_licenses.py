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

import io
from pathlib import Path
import tarfile
import tempfile
import unittest
import zipfile

from verify_binary_licenses import inspect_archive


def jar_bytes(coordinates=(), legal_files=(), nested=False):
    data = io.BytesIO()
    with zipfile.ZipFile(data, "w") as jar:
        jar.writestr("example.txt", "fixture")
        for group, artifact, version in coordinates:
            jar.writestr("META-INF/maven/{}/{}/pom.properties".format(group, artifact),
                         "groupId={}\nartifactId={}\nversion={}\n".format(group, artifact, version))
        for name in legal_files:
            jar.writestr(name, "license fixture")
        if nested:
            jar.writestr("BOOT-INF/lib/embedded.jar", jar_bytes())
    return data.getvalue()


class BinaryLicenseTest(unittest.TestCase):
    def inspect(self, changes=None, extra=()):
        files = {"release/" + name: b"legal fixture" for name in ("LICENSE", "NOTICE", "DISCLAIMER")}
        for component in ("seata-server", "seata-namingserver"):
            for name in ("LICENSE", "NOTICE"):
                files["release/" + component + "/" + name] = b"legal fixture"
            files["release/" + component + "/lib/example-1.0.jar"] = jar_bytes()
        for name, content in (changes or {}).items():
            if content is None:
                files.pop(name, None)
            else:
                files[name] = content
        with tempfile.TemporaryDirectory() as directory:
            archive = Path(directory) / "binary.tar.gz"
            with tarfile.open(archive, "w:gz") as tar:
                for name, content in list(files.items()) + list(extra):
                    entry = tarfile.TarInfo(name)
                    entry.size = len(content)
                    tar.addfile(entry, io.BytesIO(content))
            return inspect_archive(archive)

    def test_valid_package_records_unknown_metadata_without_guessing(self):
        report = self.inspect()
        self.assertEqual([], report["errors"])
        self.assertEqual(2, len(report["jars"]))
        self.assertEqual([], report["jars"][0]["maven_coordinates"])
        self.assertEqual(128, len(report["sha512"]))

    def test_missing_root_legal_files_are_not_satisfied_by_component_files(self):
        report = self.inspect({"release/LICENSE": None, "release/NOTICE": b" "})
        self.assertEqual(2, len(report["errors"]))

    def test_references_are_relative_to_each_component(self):
        report = self.inspect({
            "release/seata-namingserver/LICENSE": b"see:licenses/mcp-json-jackson-MIT",
            "release/licenses/mcp-json-jackson-MIT": b"root copy",
            "release/seata-namingserver/licenses/mcp-json-jackson2-MIT": b"actual text",
        })
        self.assertEqual(1, len(report["errors"]))
        self.assertIn("missing or empty licenses/mcp-json-jackson-MIT", report["errors"][0])

    def test_empty_referenced_license_is_not_treated_as_present(self):
        report = self.inspect({
            "release/seata-namingserver/LICENSE": b"see:licenses/dva-core-MIT",
            "release/seata-namingserver/licenses/dva-core-MIT": b"  ",
        })
        self.assertEqual(1, len(report["errors"]))

    def test_reference_with_whitespace_and_nonempty_copy(self):
        report = self.inspect({
            "release/seata-namingserver/LICENSE": b"see: licenses/mcp-json-jackson2-MIT",
            "release/seata-namingserver/licenses/mcp-json-jackson2-MIT": b"actual text",
        })
        self.assertEqual([], report["errors"])

    def test_shaded_metadata_is_all_reported_without_exempting_other_asf_projects(self):
        report = self.inspect({"release/seata-server/lib/example-1.0.jar": jar_bytes([
            ("org.apache.seata", "seata-core", "2.8.0"),
            ("org.apache.commons", "commons-lang3", "3.12.0"),
            ("io.netty", "netty-buffer", "4.1.0"),
        ], ["META-INF/NOTICE", "META-INF/licenses/example-MIT"], nested=True)})
        jar = next(j for j in report["jars"] if "/seata-server/" in j["path"])
        self.assertEqual(3, len(jar["maven_coordinates"]))
        self.assertEqual(2, len(jar["coordinates_not_listed"]))
        self.assertEqual(2, len(jar["embedded_legal_files"]))
        self.assertEqual(["BOOT-INF/lib/embedded.jar"], jar["nested_jars_not_inspected"])
        self.assertEqual([], report["errors"])

    def test_declared_coordinate_matches_exact_version(self):
        report = self.inspect({
            "release/seata-server/LICENSE": b"io.netty:netty-buffer 4.1.0 Apache-2.0",
            "release/seata-server/lib/example-1.0.jar": jar_bytes([("io.netty", "netty-buffer", "4.1.0")]),
        })
        jar = next(j for j in report["jars"] if "/seata-server/" in j["path"])
        self.assertEqual([], jar["coordinates_not_listed"])

    def test_corrupt_dependency_jar_fails(self):
        report = self.inspect({"release/seata-server/lib/example-1.0.jar": b"not a jar"})
        self.assertTrue(any("Unreadable JAR" in error for error in report["errors"]))

    def test_duplicate_and_traversal_paths_fail_without_extraction(self):
        report = self.inspect(extra=[("release/LICENSE", b"duplicate"), ("../outside", b"bad")])
        self.assertEqual(2, len(report["errors"]))
        self.assertTrue(any("Unsafe archive path" in error for error in report["errors"]))


if __name__ == "__main__":
    unittest.main()
