#!/usr/bin/env python3
"""بناء APK يدوي v4.0 مع دمج مكتبات AndroidX/Car App Library (Android Auto)
بدون Gradle: تنزيل AAR/JAR مثبتة الإصدارات بـcurl من Google Maven/Maven Central،
دمج الموارد والمانيفستات بـaapt2، توليد R للمكتبات، ترجمة Kotlin، d8، توقيع."""
import os, re, shutil, subprocess, sys, zipfile
import xml.etree.ElementTree as ET

ROOT = os.path.dirname(os.path.abspath(__file__))
TOOLS = os.environ.get("TOOLS", os.path.expanduser("~/workspace/.android-build"))
JAVA_HOME = os.environ.get("JAVA_HOME", os.path.join(TOOLS, "jdk17"))
ANDROID_HOME = os.environ.get("ANDROID_HOME", os.path.join(TOOLS, "sdk"))
KOTLINC = os.environ.get("KOTLINC", os.path.join(TOOLS, "kotlinc/bin/kotlinc"))
BT = os.path.join(ANDROID_HOME, "build-tools/34.0.0")
ANDROID_JAR = os.path.join(ANDROID_HOME, "platforms/android-34/android.jar")
OUT = os.path.join(ROOT, "app/build/manual")
DEPS = os.path.join(OUT, "deps")
os.makedirs(DEPS, exist_ok=True)
ENV = dict(os.environ, JAVA_HOME=JAVA_HOME, PATH=JAVA_HOME + "/bin:" + os.environ["PATH"])

# (group, artifact, version, ext) — اعتماديات androidx.car.app:app:1.4.0 الفعلية
LIBRARIES = [
    ("androidx.car.app", "app", "1.4.0", "aar"),
    ("androidx.car.app", "app-projected", "1.4.0", "aar"),
    ("androidx.activity", "activity", "1.2.0", "aar"),
    ("androidx.annotation", "annotation", "1.2.0", "jar"),
    ("androidx.annotation", "annotation-experimental", "1.3.1", "aar"),
    ("androidx.arch.core", "core-common", "2.1.0", "jar"),
    ("androidx.arch.core", "core-runtime", "2.1.0", "aar"),
    ("androidx.collection", "collection", "1.0.0", "jar"),
    ("androidx.concurrent", "concurrent-futures", "1.1.0", "jar"),
    ("androidx.core", "core", "1.7.0", "aar"),
    ("androidx.customview", "customview", "1.0.0", "aar"),
    ("androidx.fragment", "fragment", "1.3.0", "aar"),
    ("androidx.lifecycle", "lifecycle-common", "2.2.0", "jar"),
    ("androidx.lifecycle", "lifecycle-common-java8", "2.2.0", "jar"),
    ("androidx.lifecycle", "lifecycle-livedata", "2.0.0", "aar"),
    ("androidx.lifecycle", "lifecycle-livedata-core", "2.3.0", "aar"),
    ("androidx.lifecycle", "lifecycle-runtime", "2.2.0", "aar"),
    ("androidx.lifecycle", "lifecycle-viewmodel", "2.2.0", "aar"),
    ("androidx.lifecycle", "lifecycle-viewmodel-savedstate", "2.3.0", "aar"),
    ("androidx.loader", "loader", "1.0.0", "aar"),
    ("androidx.media", "media", "1.6.0", "aar"),
    ("androidx.savedstate", "savedstate", "1.1.0", "aar"),
    ("androidx.tracing", "tracing", "1.0.0", "aar"),
    ("androidx.versionedparcelable", "versionedparcelable", "1.1.1", "aar"),
    ("androidx.viewpager", "viewpager", "1.0.0", "aar"),
    ("com.google.guava", "guava", "31.1-android", "jar"),
    ("com.google.guava", "failureaccess", "1.0.1", "jar"),
    ("com.google.zxing", "core", "3.5.3", "jar"),
]
REPOS = ["https://dl.google.com/dl/android/maven2", "https://repo.maven.apache.org/maven2"]
NS = "http://schemas.android.com/apk/res/android"

# مصدر الإصدار الواحد: app/build.gradle — الـAPK وBuildConfig بيقروا منه،
# فما في رقم إصدار مكتوب يدويًا في أي مكان تاني.
_gradle = open(os.path.join(ROOT, "app/build.gradle")).read()
VERSION_CODE = re.search(r"versionCode\s+(\d+)", _gradle).group(1)
VERSION_NAME = re.search(r"versionName\s+'([^']+)'", _gradle).group(1)
ET.register_namespace("android", NS)

def run(cmd, **kw):
    print("+", " ".join(cmd[:6]), "..." if len(cmd) > 6 else "")
    r = subprocess.run(cmd, env=ENV, capture_output=True, text=True, **kw)
    if r.returncode != 0:
        print(r.stdout[-3000:]); print(r.stderr[-3000:]); sys.exit(r.returncode)
    return r

def fetch(g, a, v, ext):
    dest = os.path.join(DEPS, f"{g}-{a}-{v}.{ext}")
    if os.path.exists(dest) and os.path.getsize(dest) > 0:
        return dest
    path = g.replace(".", "/") + f"/{a}/{v}/{a}-{v}.{ext}"
    for repo in REPOS:
        r = subprocess.run(["curl", "-sfL", "--max-time", "120", "-o", dest, f"{repo}/{path}"])
        if r.returncode == 0 and os.path.getsize(dest) > 0:
            return dest
    sys.exit(f"فشل تنزيل {g}:{a}:{v}")

def main():
    jars, res_dirs, lib_manifests, r_txts = [], [], [], []
    for g, a, v, ext in LIBRARIES:
        f = fetch(g, a, v, ext)
        if ext == "jar":
            jars.append(f); continue
        xdir = os.path.join(DEPS, f"{a}-{v}-x")
        if not os.path.exists(os.path.join(xdir, "classes.jar")):
            shutil.rmtree(xdir, ignore_errors=True); os.makedirs(xdir)
            with zipfile.ZipFile(f) as z: z.extractall(xdir)
        jars.append(os.path.join(xdir, "classes.jar"))
        # مكتبات داخلية داخل AAR
        libs = os.path.join(xdir, "libs")
        if os.path.isdir(libs):
            jars += [os.path.join(libs, j) for j in os.listdir(libs) if j.endswith(".jar")]
        if os.path.isdir(os.path.join(xdir, "res")):
            res_dirs.append(os.path.join(xdir, "res"))
        if os.path.exists(os.path.join(xdir, "AndroidManifest.xml")):
            lib_manifests.append(os.path.join(xdir, "AndroidManifest.xml"))
        if os.path.exists(os.path.join(xdir, "R.txt")):
            pkg = None
            man = os.path.join(xdir, "AndroidManifest.xml")
            if os.path.exists(man):
                pkg = ET.parse(man).getroot().get("package")
            r_txts.append((pkg, os.path.join(xdir, "R.txt")))

    # ---- دمج المانيفست ----
    main_man_path = os.path.join(ROOT, "app/src/main/AndroidManifest.xml")
    tree = ET.parse(main_man_path); root = tree.getroot()
    app = root.find("application")
    existing = set()
    for el in root.iter():
        name = el.get(f"{{{NS}}}name")
        if name: existing.add((el.tag, name))
    for man in lib_manifests:
        try: lroot = ET.parse(man).getroot()
        except Exception: continue
        lpkg = lroot.get("package") or ""
        for el in list(lroot):
            if el.tag in ("uses-permission", "uses-feature", "permission"):
                name = el.get(f"{{{NS}}}name")
                if (el.tag, name) not in existing:
                    root.insert(0, el); existing.add((el.tag, name))
            elif el.tag == "application":
                for child in list(el):
                    name = child.get(f"{{{NS}}}name") or ""
                    if name.startswith("."): child.set(f"{{{NS}}}name", lpkg + name)
                    auth = child.get(f"{{{NS}}}authorities")
                    if auth: child.set(f"{{{NS}}}authorities", auth.replace("${applicationId}", "com.benprado.obd"))
                    key = (child.tag, child.get(f"{{{NS}}}name"))
                    if key not in existing:
                        app.append(child); existing.add(key)
    merged_man = os.path.join(OUT, "AndroidManifest-merged.xml")
    tree.write(merged_man, encoding="utf-8", xml_declaration=True)

    # ---- aapt2 ----
    res_zips = []
    app_res = os.path.join(ROOT, "app/src/main/res")
    for i, rd in enumerate([app_res] + res_dirs):
        z = os.path.join(OUT, f"res-{i}.zip")
        run([os.path.join(BT, "aapt2"), "compile", "--dir", rd, "-o", z])
        res_zips.append(z)
    gen_dir = os.path.join(OUT, "gen"); shutil.rmtree(gen_dir, ignore_errors=True); os.makedirs(gen_dir)
    unsigned = os.path.join(OUT, "unsigned.apk")
    run([os.path.join(BT, "aapt2"), "link", "-o", unsigned, "-I", ANDROID_JAR,
         "--manifest", merged_man, "--rename-manifest-package", "com.benprado.obd",
         "-A", os.path.join(ROOT, "app/src/main/assets"),
         "--java", gen_dir, "--no-static-lib-packages",
         "--min-sdk-version", "21", "--target-sdk-version", "34",
         "--version-code", VERSION_CODE, "--version-name", VERSION_NAME] + res_zips)

    # ---- توليد R للمكتبات من R.txt وربطها بمعرّفات التطبيق ----
    r_java = None
    for dp, _, files in os.walk(gen_dir):
        if "R.java" in files: r_java = os.path.join(dp, "R.java")
    ids = {}
    cur = None
    for line in open(r_java):
        m = re.search(r"public static final class (\w+)", line)
        if m: cur = m.group(1)
        m = re.search(r"public static final int (\w+)=0x([0-9a-fA-F]+)", line)
        if m and cur: ids[(cur, m.group(1))] = int(m.group(2), 16)
        m = re.search(r"public static final int\[\] (\w+)=\{([^}]*)\}", line)
        if m and cur: ids[(cur, m.group(1))] = m.group(2)
    stub_dir = os.path.join(OUT, "rstubs"); shutil.rmtree(stub_dir, ignore_errors=True)
    stub_files = []
    for pkg, rtxt in r_txts:
        if not pkg: continue
        classes = {}
        for line in open(rtxt):
            parts = line.split()
            if len(parts) < 3: continue
            typ, cls, name = parts[0], parts[1], parts[2]
            if (cls, name) not in ids: continue
            classes.setdefault(cls, []).append((typ, name, ids[(cls, name)]))
        if not classes: continue
        pdir = os.path.join(stub_dir, *pkg.split(".")); os.makedirs(pdir, exist_ok=True)
        src = [f"package {pkg};", "public final class R {"]
        for cls, fields in classes.items():
            src.append(f"  public static final class {cls} {{")
            for typ, name, val in fields:
                if typ == "int[]":
                    src.append(f"    public static final int[] {name} = new int[]{{{val}}};")
                else:
                    src.append(f"    public static final int {name} = {val};")
            src.append("  }")
        src.append("}")
        f = os.path.join(pdir, "R.java"); open(f, "w").write("\n".join(src))
        stub_files.append(f)
    stub_jar = os.path.join(OUT, "rstubs.jar")
    if stub_files:
        run([os.path.join(JAVA_HOME, "bin/javac"), "-cp", ANDROID_JAR, "-d", os.path.join(OUT, "rstub-classes")] + stub_files)
        run([os.path.join(JAVA_HOME, "bin/jar"), "cf", stub_jar, "-C", os.path.join(OUT, "rstub-classes"), "."])
        jars.append(stub_jar)

    # ---- ترجمة Kotlin ----
    src_dir = os.path.join(ROOT, "app/src/main/java/com/benprado/obd")
    kt_files = [os.path.join(src_dir, f) for f in os.listdir(src_dir) if f.endswith(".kt")]
    # BuildConfig مولّد من نفس مصدر الإصدار (زي ما Gradle بيعمل)
    build_config = os.path.join(OUT, "BuildConfig.kt")
    open(build_config, "w").write(
        "package com.benprado.obd\n\n"
        "object BuildConfig {\n"
        "    const val DEBUG = false\n"
        "    const val APPLICATION_ID = \"com.benprado.obd\"\n"
        "    const val BUILD_TYPE = \"release\"\n"
        f"    const val VERSION_CODE = {VERSION_CODE}\n"
        f"    const val VERSION_NAME = \"{VERSION_NAME}\"\n"
        "}\n")
    kt_files.append(build_config)
    classes_jar = os.path.join(OUT, "classes.jar")
    run([KOTLINC, "-cp", ANDROID_JAR + ":" + ":".join(jars), "-jvm-target", "1.8",
         "-include-runtime", "-d", classes_jar] + kt_files)

    # ---- d8 ----
    dex_dir = os.path.join(OUT, "dex"); shutil.rmtree(dex_dir, ignore_errors=True); os.makedirs(dex_dir)
    run([os.path.join(BT, "d8"), "--lib", ANDROID_JAR, "--min-api", "21",
         "--output", dex_dir, classes_jar] + jars)

    with_dex = os.path.join(OUT, "with-dex.apk")
    shutil.copy(unsigned, with_dex)
    with zipfile.ZipFile(with_dex, "a", zipfile.ZIP_DEFLATED) as z:
        for f in sorted(os.listdir(dex_dir)):
            if f.endswith(".dex"): z.write(os.path.join(dex_dir, f), f)
    aligned = os.path.join(OUT, "aligned.apk")
    run([os.path.join(BT, "zipalign"), "-f", "4", with_dex, aligned])
    ks = os.path.join(OUT, "debug.keystore")
    if not os.path.exists(ks):
        run([os.path.join(JAVA_HOME, "bin/keytool"), "-genkeypair", "-keystore", ks,
             "-storepass", "android", "-keypass", "android", "-alias", "androiddebugkey",
             "-keyalg", "RSA", "-keysize", "2048", "-validity", "10000",
             "-dname", "CN=Ben Prado Debug,O=BenPrado,C=QA"])
    apk = os.path.join(OUT, "ben-prado.apk")
    run([os.path.join(BT, "apksigner"), "sign", "--ks", ks, "--ks-pass", "pass:android",
         "--key-pass", "pass:android", "--v1-signing-enabled", "true", "--v2-signing-enabled", "true", "--v3-signing-enabled", "true", "--out", apk, aligned])
    run([os.path.join(BT, "apksigner"), "verify", apk])
    print("تم:", apk, os.path.getsize(apk), "bytes")

if __name__ == "__main__":
    main()
