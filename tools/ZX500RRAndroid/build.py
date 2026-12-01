"""Build with Python 3.10+, JDK 17 and Android SDK 36.

The module's compile-only API comes from Maven Central. Offline builds may set
ZX500RR_XPOSED_API_AAR to the identical pinned AAR or reuse the local build cache.
"""
import argparse
import hashlib
from pathlib import Path
import os
import secrets
import shutil
import subprocess
import sys
import tempfile
import urllib.request
import xml.etree.ElementTree as ET
import zipfile


APP = Path(__file__).resolve().parent
DEFAULT_OUT = APP.parents[1] / "results" / "ZX500RR-Roadbook-Root-0.8.0-beta.2.apk"
ANDROID = "{http://schemas.android.com/apk/res/android}"
EXE = ".exe" if os.name == "nt" else ""
PASSWORD_ENV = "ZX500RR_BUILD_KEY_PASSWORD"
XPOSED_AAR = "api-102.0.0.aar"
XPOSED_URL = "https://repo.maven.apache.org/maven2/io/github/libxposed/api/102.0.0/" + XPOSED_AAR
XPOSED_SHA256 = "423484a6e1807e7a423c4b88fcd8176d104318259d91791877fed88fe91479d0"


def locate_dir(candidates, member, hint):
    for path in candidates:
        if path and (Path(path) / member).is_file():
            return Path(path)
    raise SystemExit(f"Missing {member}. {hint}")


def tool_dirs():
    user_data = Path(os.environ.get("LOCALAPPDATA") or Path.home() / ".cache")
    sdk = locate_dir([
        os.environ.get("ANDROID_HOME"), os.environ.get("ANDROID_SDK_ROOT"),
        user_data / "Android/Sdk", Path.home() / "Android/Sdk",
        Path.home() / "Library/Android/sdk",
        Path(os.environ.get("ProgramFiles(x86)", "C:/Program Files (x86)")) / "Android/android-sdk",
    ], "platforms/android-36/android.jar", "Install Android SDK Platform 36 and set ANDROID_HOME.")
    tools = locate_dir([
        os.environ.get("ZX500RR_BUILD_TOOLS"), sdk / "build-tools/36.0.0",
        user_data / "ZX500RR/android-build-tools/36.0.0",
    ], "aapt2" + EXE, "Install Android Build Tools 36.0.0 or set ZX500RR_BUILD_TOOLS.")
    javac = shutil.which("javac")
    bundled_jdks = []
    if os.name == "nt":
        for prefix in (Path(os.environ["ProgramFiles"]), Path(APP.anchor) / "Program Files"):
            bundled_jdks.append(prefix / "Android/Android Studio/jbr/bin")
            bundled_jdks.extend(sorted((prefix / "JetBrains").glob("IntelliJ IDEA */jbr/bin"),
                                       reverse=True))
    jdk = locate_dir([
        Path(os.environ["JAVA_HOME"]) / "bin" if os.environ.get("JAVA_HOME") else None,
        Path(javac).parent if javac else None,
        *bundled_jdks,
    ], "javac" + EXE, "Set JAVA_HOME to a JDK 17 installation.")
    return sdk / "platforms/android-36/android.jar", tools, jdk


def run(*args, env=None):
    subprocess.run([os.fspath(arg) for arg in args], check=True, env=env)


def xposed_api(work):
    cache = Path(os.environ.get("LOCALAPPDATA") or Path.home() / ".cache") / "ZX500RR" / "maven"
    override = os.environ.get("ZX500RR_XPOSED_API_AAR")
    path = Path(override) if override else cache / XPOSED_AAR
    if not override and not path.exists():
        cache.mkdir(parents=True, exist_ok=True)
        with urllib.request.urlopen(XPOSED_URL, timeout=45) as response:
            data = response.read()
        if hashlib.sha256(data).hexdigest() != XPOSED_SHA256:
            raise SystemExit("Maven Central returned an unexpected libxposed API digest.")
        with tempfile.TemporaryDirectory(dir=cache) as tmp:
            staged = Path(tmp) / XPOSED_AAR
            staged.write_bytes(data)
            staged.replace(path)
    if not path.is_file() or hashlib.sha256(path.read_bytes()).hexdigest() != XPOSED_SHA256:
        raise SystemExit(f"Expected SHA-256 {XPOSED_SHA256} for {path}.")
    with zipfile.ZipFile(path) as aar:
        jar = work / "libxposed-api.jar"
        jar.write_bytes(aar.read("classes.jar"))
    return jar


def signing_identity(jdk):
    parent = Path.home() / ".android"
    parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    target = parent / "zx500rr-local-test"
    if not target.exists():
        with tempfile.TemporaryDirectory(dir=parent) as tmp:
            staged = Path(tmp) / "new"
            staged.mkdir(mode=0o700)
            password = secrets.token_hex(32)
            with (staged / "password").open("x", encoding="ascii") as writer:
                writer.write(password)
            (staged / "password").chmod(0o600)
            run(jdk / ("keytool" + EXE), "-genkeypair", "-noprompt", "-alias", "zx500rr-test",
                "-storetype", "PKCS12", "-keystore", staged / "signer.p12",
                "-storepass:env", PASSWORD_ENV, "-keypass:env", PASSWORD_ENV,
                "-keyalg", "RSA", "-keysize", "3072", "-validity", "7300",
                "-dname", "CN=ZX500RR Local Test",
                env={**os.environ, PASSWORD_ENV: password})
            (staged / "signer.p12").chmod(0o600)
            try:
                staged.rename(target)
            except OSError:
                if not (target / "signer.p12").is_file():
                    raise
    return target / "signer.p12", {
        **os.environ, PASSWORD_ENV: (target / "password").read_text(encoding="ascii").strip(),
    }


def build(project, out):
    platform, tools, jdk = tool_dirs()
    java = jdk / ("java" + EXE)
    manifest = project / "AndroidManifest.xml"
    sdk_decl = ET.parse(manifest).getroot().find("uses-sdk")
    if sdk_decl is None:
        raise SystemExit("AndroidManifest.xml must declare uses-sdk.")
    min_sdk = sdk_decl.attrib[ANDROID + "minSdkVersion"]
    int(min_sdk)
    sources = sorted((project / "src").rglob("*.java"))
    if not sources:
        raise SystemExit("No Java sources under src.")
    out.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=out.parent, prefix=".zx500rr-build-") as tmp:
        work = Path(tmp)
        classes = work / "classes"
        classes.mkdir()
        generated = work / "generated"
        generated.mkdir()
        linked = work / "resources.apk"
        link = [tools / ("aapt2" + EXE), "link", "-o", linked, "-I", platform,
                "--manifest", manifest, "--java", generated]
        if (project / "res").is_dir():
            resources = work / "res.zip"
            run(tools / ("aapt2" + EXE), "compile", "--dir", project / "res", "-o", resources)
            link.append(resources)
        if (project / "assets").is_dir():
            link.extend(["-A", project / "assets"])
        run(*link)
        bootclasspath = os.pathsep.join(map(str, [tools / "core-lambda-stubs.jar", platform]))
        entries = sorted((project / "module-src").rglob("*.java"))
        api = xposed_api(work) if entries else None
        run(jdk / ("javac" + EXE), "-encoding", "UTF-8", "-source", "8", "-target", "8",
            "-Xlint:-options", "-bootclasspath", bootclasspath, "-d", classes,
            *(["-classpath", api] if api else []), *sources, *entries, *sorted(generated.rglob("*.java")))
        classes_jar = work / "classes.jar"
        with zipfile.ZipFile(classes_jar, "w") as jar:
            for path in sorted(classes.rglob("*.class")):
                jar.write(path, path.relative_to(classes).as_posix())
        dex = work / "dex"
        dex.mkdir()
        run(java, "-cp", tools / "lib/d8.jar", "com.android.tools.r8.D8",
            "--release", "--lib", platform, *(["--classpath", api] if api else []),
            "--min-api", min_sdk, "--output", dex, classes_jar)
        with zipfile.ZipFile(linked, "a") as apk:
            for path in sorted(dex.glob("classes*.dex")):
                apk.writestr(zipfile.ZipInfo(path.name), path.read_bytes(),
                             compress_type=zipfile.ZIP_DEFLATED)
            if entries:
                for name in ("module.prop", "scope.list", "java_init.list"):
                    path = project / "META-INF" / "xposed" / name
                    apk.writestr(zipfile.ZipInfo(path.relative_to(project).as_posix()), path.read_bytes(),
                                 compress_type=zipfile.ZIP_DEFLATED)
        aligned = work / "aligned.apk"
        align = tools / ("zipalign" + EXE)
        run(align, "-f", "4", linked, aligned)
        key, sign_env = signing_identity(jdk)
        signer = [java, "-jar", tools / "lib/apksigner.jar"]
        signed = work / "signed.apk"
        run(*signer, "sign", "--ks", key, "--ks-key-alias", "zx500rr-test",
            "--ks-pass", "env:" + PASSWORD_ENV, "--v4-signing-enabled", "false",
            "--out", signed, aligned, env=sign_env)
        run(*signer, "verify", "--verbose", "--print-certs", signed)
        run(align, "-c", "4", signed)
        signed.replace(out)
    print(out)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--project", type=Path, default=APP)
    parser.add_argument("--out", type=Path, default=DEFAULT_OUT)
    args = parser.parse_args()
    try:
        build(args.project.resolve(), args.out.resolve())
    except subprocess.CalledProcessError as err:
        sys.exit(err.returncode)
