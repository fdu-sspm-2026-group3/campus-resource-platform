"""Build only tool probes; PIT adapter failure reporting is verified against real JUnit5."""
import os
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]


def main():
    with tempfile.TemporaryDirectory(prefix="csp-pit-classunit-", dir=os.getenv("TMPDIR", "/private/tmp")) as temp:
        folder = Path(temp)
        cpfile, mk = folder / "classpath", folder / "tools.mk"
        mk.write_text("classpath:\n\t@./mvnw -B -ntp -pl services/d-identity dependency:build-classpath "
                      "-Dmdep.outputFile=$(CP_FILE)\n")
        subprocess.run(["make", "-f", str(mk), "classpath", "CP_FILE=" + str(cpfile)], cwd=ROOT, check=True)
        jars = [Path.home() / ".m2/repository/org/pitest/pitest/1.15.3/pitest-1.15.3.jar",
                Path.home() / ".m2/repository/org/junit/platform/junit-platform-launcher/1.10.2/"
                "junit-platform-launcher-1.10.2.jar"]
        cp = cpfile.read_text().strip() + os.pathsep + os.pathsep.join(map(str, jars))
        sources = [ROOT / "tests/quality/PitClassUnitProbe.java"]
        unit = ROOT / "tests/quality/PitClassTestUnit.java"
        if unit.exists():
            sources.append(unit)
        subprocess.run(["javac", "-cp", cp, "-d", str(folder), *map(str, sources)], check=True)
        subprocess.run(["java", "-cp", str(folder) + os.pathsep + cp,
                        "com.fudan.csp.quality.PitClassUnitProbe"], check=True)


if __name__ == "__main__":
    main()
