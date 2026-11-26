"""Create an external Maven overlay and lifecycle jar; business source/tests stay byte-identical."""
import os
from pathlib import Path
import subprocess
import xml.etree.ElementTree as ET
import argparse
import shlex

NS = "http://maven.apache.org/POM/4.0.0"
ET.register_namespace("", NS)


def tag(name):
    return "{" + NS + "}" + name


def child(parent, name, text=None):
    element = parent.find(tag(name))
    if element is None:
        element = ET.SubElement(parent, tag(name))
    if text is not None:
        element.text = text
    return element


def prepare(root, service, evidence, mvn):
    """All build/run commands remain beneath the caller's Make activity."""
    cpfile = evidence / "classpath.txt"
    subprocess.run(mvn + ["-B", "-ntp", "-pl", "services/" + service, "dependency:build-classpath",
                          "-Dmdep.outputFile=" + str(cpfile)], cwd=root, check=True)
    repository = Path.home() / ".m2/repository"
    jars = [repository / "org/pitest/pitest/1.15.3/pitest-1.15.3.jar",
            repository / "org/pitest/pitest-junit5-plugin/1.2.1/pitest-junit5-plugin-1.2.1.jar",
            repository / "org/junit/platform/junit-platform-launcher/1.10.2/junit-platform-launcher-1.10.2.jar"]
    cp = cpfile.read_text().strip() + os.pathsep + os.pathsep.join(map(str, jars))
    classes = evidence / "lifecycle-classes"
    classes.mkdir()
    sources = ["PitClassTestUnit.java", "PitClassPluginFactory.java", "PitContextIsolationListener.java"]
    subprocess.run(["javac", "-cp", cp, "-d", str(classes),
                    *[str(root / "tests/quality" / source) for source in sources]], check=True)
    spi = classes / "META-INF/services"
    spi.mkdir(parents=True)
    (spi / "org.pitest.testapi.TestPluginFactory").write_text("com.fudan.csp.quality.PitClassPluginFactory\n")
    (classes / "META-INF/spring.factories").write_text(
        "org.springframework.test.context.TestExecutionListener="
        "com.fudan.csp.quality.PitContextIsolationListener\n")
    jar = evidence / "pit-class-lifecycle.jar"
    manifest = evidence / "lifecycle-manifest"
    manifest.write_text("Manifest-Version: 1.0\nImplementation-Title: CSP PIT Class Lifecycle\n"
                        "Implementation-Version: 0.1-local\nImplementation-Vendor: CSP Quality\n\n")
    subprocess.run(["jar", "cfm", str(jar), str(manifest), "-C", str(classes), "."], check=True)
    subprocess.run(mvn + ["-B", "-ntp", "install:install-file", "-Dfile=" + str(jar),
                          "-DgroupId=com.fudan.csp.quality", "-DartifactId=pit-class-lifecycle",
                          "-Dversion=0.1-local", "-Dpackaging=jar", "-DgeneratePom=true"], cwd=root, check=True)
    module = root / "services" / service
    tree = ET.parse(module / "pom.xml")
    project = tree.getroot()
    child(child(project, "parent"), "relativePath", os.path.relpath(root / "pom.xml", evidence))
    build = child(project, "build")
    child(build, "sourceDirectory", str(module / "src/main/java"))
    child(build, "testSourceDirectory", str(module / "src/test/java"))
    for name, folder in [("resources", "src/main/resources"), ("testResources", "src/test/resources")]:
        existing = build.find(tag(name))
        if existing is not None:
            build.remove(existing)
        resources = ET.SubElement(build, tag(name))
        resource = ET.SubElement(resources, tag("resource" if name == "resources" else "testResource"))
        child(resource, "directory", str(module / folder))
    plugins = child(build, "plugins")
    plugin = ET.SubElement(plugins, tag("plugin"))
    child(plugin, "groupId", "org.pitest")
    child(plugin, "artifactId", "pitest-maven")
    child(plugin, "version", "1.15.3")
    dependency = ET.SubElement(child(plugin, "dependencies"), tag("dependency"))
    child(dependency, "groupId", "com.fudan.csp.quality")
    child(dependency, "artifactId", "pit-class-lifecycle")
    child(dependency, "version", "0.1-local")
    config = child(plugin, "configuration")
    child(config, "mutationUnitSize", "1")
    # One JVM per mutant avoids static @AfterAll shutdown affecting a later mutant.
    child(config, "timeoutConstant", "60000")
    child(config, "threads", os.environ.get("PIT_THREADS", "1"))
    child(config, "mutationThreshold", "80")
    extra = child(config, "additionalClasspathElements")
    child(extra, "param", str(jar))
    output = evidence / "pom.xml"
    tree.write(output, encoding="utf-8", xml_declaration=True)
    return output


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--service", required=True)
    parser.add_argument("--evidence", type=Path, required=True)
    parser.add_argument("--mvn", required=True)
    args = parser.parse_args()
    prepare(Path(__file__).resolve().parents[2], args.service, args.evidence, shlex.split(args.mvn))
