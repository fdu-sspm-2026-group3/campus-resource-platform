"""Compile and execute the actual Spring lifecycle adapter against existing Maven jars."""
import os
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]


def main():
    with tempfile.TemporaryDirectory(prefix="csp-pit-context-", dir=os.getenv("TMPDIR", "/private/tmp")) as temp:
        directory = Path(temp)
        cpfile = directory / "classpath"
        mk = directory / "classpath.mk"
        mk.write_text("pit-context-classpath:\n\t@./mvnw -B -ntp -pl services/d-identity "
                      "dependency:build-classpath -Dmdep.outputFile=$(CP_FILE)\n")
        subprocess.run(["make", "-f", str(mk), "pit-context-classpath", "CP_FILE=" + str(cpfile)],
                       cwd=ROOT, check=True)
        classpath = cpfile.read_text().strip()
        sources = [ROOT / "tests/quality/PitContextIsolationProbe.java"]
        listener = ROOT / "tests/quality/PitContextIsolationListener.java"
        if listener.exists():
            sources.append(listener)
        subprocess.run(["javac", "-cp", classpath, "-d", str(directory), *map(str, sources)], check=True)
        subprocess.run(["java", "-cp", str(directory) + os.pathsep + classpath,
                        "com.fudan.csp.quality.PitContextIsolationProbe"], check=True)


if __name__ == "__main__":
    main()
