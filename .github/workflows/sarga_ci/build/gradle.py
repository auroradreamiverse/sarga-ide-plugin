from dataclasses import dataclass
from enum import Enum
from hashlib import file_digest
from pathlib import Path
import re
import subprocess


class GradleStage(Enum):
    COMPILE = ("classes", "testClasses", "integrationTestClasses")
    UNIT = ("coverageInputs", "test")
    INTEGRATION = ("coverageInputs", "integrationTest")
    COVERAGE_INPUTS = ("coverageInputs",)
    COMBINED_COVERAGE = ("jacocoCombinedReport",)
    QUALITY = ("coverageInputs", ":build-logic:stageQualityTools")
    SECURITY_INPUTS = ("securityInputs", ":build-logic:securityToolInputs")
    BUILD = ("assemble",)


@dataclass(frozen=True)
class GradleWrapper:
    directory: Path

    def verify(self) -> None:
        wrapper_directory = self.directory / "gradle/wrapper"
        jar = wrapper_directory / "gradle-wrapper.jar"
        record = jar.with_suffix(".jar.sha256").read_text(encoding="utf-8").split()
        if len(record) != 2 or record[1] != "gradle/wrapper/gradle-wrapper.jar":
            raise ValueError("Invalid Gradle wrapper checksum file")
        with jar.open("rb") as stream:
            actual = file_digest(stream, "sha256").hexdigest()
        if actual != record[0]:
            raise ValueError("Gradle wrapper JAR checksum mismatch")

        properties = dict(
            line.split("=", 1)
            for line in (wrapper_directory / "gradle-wrapper.properties")
            .read_text(encoding="utf-8")
            .splitlines()
            if "=" in line and not line.startswith(("#", "!"))
        )
        distribution_url = properties.get("distributionUrl", "").replace(r"\:", ":")
        if not re.fullmatch(
            r"https://services\.gradle\.org/distributions/gradle-[\d.]+-bin\.zip",
            distribution_url,
        ):
            raise ValueError("Expected an official, versioned Gradle binary distribution")
        if not re.fullmatch(r"[a-f0-9]{64}", properties.get("distributionSha256Sum", "")):
            raise ValueError("Missing or invalid Gradle distribution SHA-256")


@dataclass(frozen=True)
class GradleBuild:
    wrapper: GradleWrapper

    def run(self, stage: GradleStage, *, offline: bool = False) -> None:
        self.wrapper.verify()
        arguments = ["./gradlew", "--console=plain", "--no-daemon"]
        if offline:
            arguments.append("--offline")
        subprocess.run(
            [*arguments, *stage.value],
            cwd=self.wrapper.directory,
            check=True,
        )
