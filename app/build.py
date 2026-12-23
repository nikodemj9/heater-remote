"""Builds HeaterRemote.apk without Gradle or Android Studio.

    python build.py JDK_FOLDER ANDROID_SDK_FOLDER

Needs a JDK (17 or newer), Android platform 36 and build tools 36.0.0.
The signing key (heater.keystore) is created once. Keep it: an update installs over
the old app only when it is signed with the same key.
"""
import os, pathlib, secrets, shutil, subprocess, sys, zipfile

here = pathlib.Path(__file__).resolve().parent
jdk, sdk = (pathlib.Path(p).resolve() for p in sys.argv[1:3])
tools, platform = sdk / "build-tools/36.0.0", sdk / "platforms/android-36/android.jar"
exe = ".exe" if os.name == "nt" else ""
java = str(jdk / "bin" / ("java" + exe))
out = here / "build"


def run(*command, **kw):
    subprocess.run([str(c) for c in command], check=True, cwd=here, **kw)


shutil.rmtree(out, ignore_errors=True)
(out / "classes").mkdir(parents=True)
run(tools / ("aapt2" + exe), "compile", "--dir", "res", "-o", out / "res.zip")
run(tools / ("aapt2" + exe), "link", "-I", platform, "--manifest", "AndroidManifest.xml",
    "--java", out / "gen", "-o", out / "base.apk", out / "res.zip")
sources = [*(here / "src").rglob("*.java"), *(out / "gen").rglob("*.java")]
run(jdk / "bin" / ("javac" + exe), "-Xlint:all,-options,-deprecation,-serial", "-Werror", "-encoding", "UTF-8",
    "--release", "11", "-cp", platform, "-d", out / "classes", *sources)
run(java, "-cp", tools / "lib/d8.jar", "com.android.tools.r8.D8", "--release", "--min-api", "26",
    "--lib", platform, "--output", out, *(out / "classes").rglob("*.class"))
with zipfile.ZipFile(out / "base.apk", "a", zipfile.ZIP_DEFLATED) as apk:
    apk.write(out / "classes.dex", "classes.dex")
run(tools / ("zipalign" + exe), "-f", "4", out / "base.apk", out / "aligned.apk")

key, password_file = here / "heater.keystore", here / "heater.keystore.password"
if not key.exists():
    password_file.write_text(secrets.token_hex(16))
    run(jdk / "bin" / ("keytool" + exe), "-genkeypair", "-keystore", key, "-alias", "heater",
        "-storepass:file", password_file, "-dname", "CN=Heater", "-keyalg", "RSA", "-keysize", "3072",
        "-validity", "10950")
target = here.parent / "HeaterRemote.apk"
run(java, "-jar", tools / "lib/apksigner.jar", "sign", "--ks", key, "--ks-pass", f"file:{password_file}",
    "--out", target, out / "aligned.apk")
run(java, "-jar", tools / "lib/apksigner.jar", "verify", "--min-sdk-version", "26", target)
(target.parent / (target.name + ".idsig")).unlink(missing_ok=True)
shutil.rmtree(out)
print("Built", target, round(target.stat().st_size / 1024), "KB")
