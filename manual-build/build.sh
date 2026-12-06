#!/bin/bash
# YKBrowser v2.0 — manual build (aapt2 + kotlinc/kapt + d8), no Gradle.
# Mirrors ~/workspace/tractorhisab/build.sh, extended for AAR dependencies.
# Usage: bash build.sh [output.apk]   (default: /home/hatch/workspace/ykbrowser_v2_redesign.apk)
set -euo pipefail
source ~/workspace/apklab/env.sh
# Full JDK (not the JRE) — kapt's annotation processing needs javac.
export JAVA_HOME=/home/hatch/jdk17
export PATH="$JAVA_HOME/bin:$PATH"
cd ~/workspace/ykbrowser-manual-build

SRC=/home/hatch/workspace/ykbrowser
AJ="$ANDROID_HOME/platforms/android-34/android.jar"
export AJ
KOTLINC=/home/hatch/kotlin/kotlinc/bin/kotlinc
KOTLIN_HOME=/home/hatch/kotlin/kotlinc
STDLIB="$KOTLIN_HOME/lib/kotlin-stdlib.jar"
OUT="${1:-/home/hatch/workspace/ykbrowser_v2_redesign.apk}"
export JAVA_OPTS="-Xmx3g"

rm -rf work
mkdir -p work/aar work/compiled work/gen work/classes work/dex work/kapt-gen work/kapt-stubs work/kapt-classes

echo "== 1. unpack AARs =="
python3 - <<'PYEOF'
import json, os, zipfile, shutil
resolved=json.load(open('resolved.json'))
os.makedirs('work/aar', exist_ok=True)
pkgs=[]
for coord, info in sorted(resolved.items()):
    if info['packaging']!='aar': continue
    path=info['file']
    key=os.path.basename(path)[:-4]  # strip .aar
    dest=f'work/aar/{key}'
    os.makedirs(dest, exist_ok=True)
    z=zipfile.ZipFile(path)
    names=z.namelist()
    for n in ('AndroidManifest.xml','classes.jar'):
        if n in names:
            z.extract(n, dest)
    if any(n.startswith('res/') for n in names):
        z.extractall(dest, [n for n in names if n.startswith('res/')])
    # package name from the AAR manifest (text XML)
    import xml.etree.ElementTree as ET
    mp=os.path.join(dest,'AndroidManifest.xml')
    pkg=None
    if os.path.exists(mp):
        pkg=ET.parse(mp).getroot().get('package')
    has_res=os.path.isdir(os.path.join(dest,'res'))
    has_classes=os.path.exists(os.path.join(dest,'classes.jar'))
    pkgs.append((key,pkg,has_res,has_classes))
    print(f'{key}: pkg={pkg} res={has_res} classes={has_classes}')
json.dump(pkgs, open('work/aar-pkgs.json','w'))
print('AARs unpacked:', len(pkgs))
PYEOF

echo "== 2. merge manifests =="
python3 merge_manifest.py "$SRC/app/src/main/AndroidManifest.xml" work/AndroidManifest.xml \
    $(find work/aar -name AndroidManifest.xml | sort) | tail -40 || true

echo "== 3. aapt2 compile (app res + AAR res) =="
aapt2 compile --dir "$SRC/app/src/main/res" -o work/compiled/app.zip
python3 - <<'PYEOF'
import json, subprocess, os
pkgs=json.load(open('work/aar-pkgs.json'))
for key,pkg,has_res,has_classes in pkgs:
    if not has_res: continue
    out=f'work/compiled/{key}.zip'
    subprocess.run(['aapt2','compile','--dir',f'work/aar/{key}/res','-o',out],
                   check=True, capture_output=True, text=True)
print('compiled res zips:', len([f for f in os.listdir('work/compiled') if f.endswith('.zip')]))
PYEOF

echo "== 4. aapt2 link (sdk 24 / target 34) =="
# Overlay model (like AGP): every resource table via -R, LAST input wins a
# name conflict; the app goes last so its resources override libraries'.
# (Static libs were tried first: they keep packages separate, but aapt2 does
# NOT resolve unqualified app->library references across packages, so the
# app's themes.xml could not see Material/AppCompat styles. -R resolves.)
EXTRA_ARGS=()
while IFS= read -r pkg; do EXTRA_ARGS+=(--extra-packages "$pkg"); done < <(python3 -c "
import json
pkgs=json.load(open('work/aar-pkgs.json'))
seen=set()
for k,p,r,_ in pkgs:
    if r and p and p not in seen:
        seen.add(p); print(p)
")
aapt2 link -o work/base.apk -I "$AJ" --manifest work/AndroidManifest.xml \
  $(for z in $(ls work/compiled/*.zip | grep -v '/app.zip$' | sort); do echo -n "-R $z "; done) \
  -R work/compiled/app.zip -A "$SRC/app/src/main/assets" --java work/gen \
  --version-code 10 --version-name 2.0 \
  --min-sdk-version 24 --target-sdk-version 34 --auto-add-overlay "${EXTRA_ARGS[@]}"
echo "R.java files generated:"
find work/gen -name 'R.java' | sort | head -50 || true
echo "R.java count: $(find work/gen -name 'R.java' | wc -l)"

echo "== 5. Room (javac) + kotlinc =="
# kapt's stubsAndApt does NOT work here: kapt's processor discovery finds no
# processors in the apclasspath ("No annotation processors available, aborting")
# and then silently compiles nothing (exit 0, 0 classes) — even though
# RoomProcessor loads fine standalone. So do the three phases by hand:
#  (a) kotlinc aptMode=stubs -> Java stubs of the Kotlin sources
#  (b) javac -proc:only with RoomProcessor -> AppDatabase_Impl + Dao_Impls
#  (c) kotlinc (no kapt) on Kotlin + R.java + generated Java -> app classes
# classpath: android.jar + kotlin-stdlib + every dep jar + every AAR classes.jar
CP="$AJ:$STDLIB"
for j in deps/*.jar; do CP="$CP:$PWD/$j"; done
for c in work/aar/*/classes.jar; do CP="$CP:$PWD/$c"; done
KAPT_CP=$(ls kapt-deps/*.jar | sed "s|^|$PWD/|" | paste -sd: -)
# RoomProcessor is written in Kotlin: its classloader needs kotlin-stdlib
# (the resolver deliberately excludes stdlib from kapt-deps, so add it here).
KAPT_CP="$KAPT_CP:$STDLIB"
echo "classpath entries: $(echo "$CP" | tr ':' '\n' | wc -l)"
echo "kapt apclasspath entries: $(echo "$KAPT_CP" | tr ':' '\n' | wc -l)"
find "$SRC/app/src/main/java" -name '*.kt' > work/kotlin-sources.txt
find work/gen -name 'R.java' > work/rjava-sources.txt
echo "kotlin sources: $(wc -l < work/kotlin-sources.txt), R.java files: $(wc -l < work/rjava-sources.txt)"
rm -rf work/kapt-stubs work/kapt-gen work/kapt-classes
mkdir -p work/kapt-stubs work/kapt-gen work/kapt-classes
"$KOTLINC" @work/kotlin-sources.txt @work/rjava-sources.txt \
  -Xplugin="$KOTLIN_HOME/lib/kotlin-annotation-processing.jar" \
  -P plugin:org.jetbrains.kotlin.kapt3:apclasspath="$KAPT_CP" \
  -P plugin:org.jetbrains.kotlin.kapt3:aptMode=stubs \
  -P plugin:org.jetbrains.kotlin.kapt3:sources=work/kapt-gen \
  -P plugin:org.jetbrains.kotlin.kapt3:classes=work/kapt-classes \
  -P plugin:org.jetbrains.kotlin.kapt3:stubs=work/kapt-stubs \
  -cp "$CP" -d work/classes -jvm-target 17
echo "stubs generated: $(find work/kapt-stubs -name '*.java' | wc -l)"
find work/kapt-stubs -name '*.java' > work/kapt-stub-sources.txt
# -encoding UTF-8 is required: stubs carry Bengali text in KDoc comments.
javac -encoding UTF-8 -proc:only -processor androidx.room.RoomProcessor \
  -processorpath "$KAPT_CP" -cp "$CP" \
  -s work/kapt-gen -d work/kapt-classes @work/kapt-stub-sources.txt
echo "Room generated sources:"
find work/kapt-gen -name '*.java'
find work/kapt-gen -name '*.java' > work/kapt-gen-sources.txt
"$KOTLINC" @work/kotlin-sources.txt @work/rjava-sources.txt @work/kapt-gen-sources.txt \
  -cp "$CP" -d work/classes -jvm-target 17
# kotlinc uses .java sources for resolution only — it emits NO bytecode for
# them (not even R.class). The Room-generated Java MUST be compiled by javac
# (it needs the Kotlin DAO interfaces, now in work/classes, on its classpath).
javac -encoding UTF-8 -cp "$CP:work/classes" -d work/classes @work/kapt-gen-sources.txt
echo "Room impl classes compiled: $(find work/classes -name '*_Impl.class' | wc -l)"
echo "app classes compiled: $(find work/classes -name '*.class' | wc -l)"
# aapt2-generated R.java files MUST be compiled too (same kotlinc limitation):
# library code reads R$styleable int[] fields at RUNTIME (they are not
# compile-time constants, unlike R.id/R.layout ints which get inlined).
# Without the R classes in dex, AppCompatDelegateImpl.createSubDecor() dies
# with NoClassDefFoundError: androidx/appcompat/R$styleable the moment
# super.onCreate() runs — instant "keeps stopping" on launch (v1.5 crash,
# 2026-12-05). AGP compiles these automatically; the manual pipeline must
# do it by hand, like the Room impls above.
javac -encoding UTF-8 -d work/classes @work/rjava-sources.txt
echo "R classes compiled: $(find work/classes -name 'R.class' -o -name 'R$*.class' | wc -l)"

echo "== 6. dedupe + d8 =="
python3 - <<'PYEOF'
import json, os, zipfile, shutil
# Extract every dep jar + AAR classes.jar into work/allclasses (first wins).
os.makedirs('work/allclasses', exist_ok=True)
seen={}
dups=[]
def add_from_zip(zpath, label):
    try:
        z=zipfile.ZipFile(zpath)
    except Exception as e:
        print(f'  skip unreadable {zpath}: {e}'); return
    for n in z.namelist():
        if not n.endswith('.class') or n.endswith('module-info.class'):
            continue
        if n in seen:
            dups.append((n, seen[n], label)); continue
        seen[n]=label
        dest=os.path.join('work/allclasses', n)
        os.makedirs(os.path.dirname(dest), exist_ok=True)
        with open(dest,'wb') as f: f.write(z.read(n))
resolved=json.load(open('resolved.json'))
for coord, info in sorted(resolved.items()):
    if info['packaging']=='aar':
        key=os.path.basename(info['file'])[:-4]
        cj=f'work/aar/{key}/classes.jar'
        if os.path.exists(cj): add_from_zip(cj, coord)
    else:
        add_from_zip(info['file'], coord)
print(f'class files extracted: {len(seen)}')
print(f'duplicate classes skipped: {len(dups)}')
for n,a,b in dups[:20]:
    print(f'  DUP {n} (kept {a}, skipped {b})')
PYEOF
# d8 (R8 8.2.2) rejects bare directory inputs ("Unsupported source file type"),
# so jar the class dirs first (tractorhisab instead passes individual files).
rm -f work/app-classes.jar work/kapt-classes.jar work/allclasses.jar
(cd work/classes && jar cf ../app-classes.jar .)
(cd work/kapt-classes && jar cf ../kapt-classes.jar .)
(cd work/allclasses && jar cf ../allclasses.jar .)
d8 --lib "$AJ" --min-api 24 --output work/dex work/app-classes.jar work/allclasses.jar "$STDLIB"
ls -la work/dex/

echo "== 7. pack + sign =="
cp work/base.apk work/unsigned.apk
(cd work/dex && zip -q ../unsigned.apk classes*.dex)
signapk work/unsigned.apk "$OUT"

echo "== 8. verify =="
apksigner verify "$OUT" && echo "apksigner verify: OK"
aapt2 dump badging "$OUT" | head -8 || true
echo "--- R\$styleable classes present in dex? (must be > 0 per dex) ---"
tmpd=$(mktemp -d)
(cd "$tmpd" && unzip -o -q "$OUT" 'classes*.dex')
for dx in "$tmpd"/classes*.dex; do
  n=$("$ANDROID_HOME/build-tools/34.0.0/dexdump" "$dx" 2>/dev/null | grep "Class descriptor" | grep -c 'R\$styleable' || true)
  echo "  $(basename "$dx"): $n R\$styleable classes"
done
rm -rf "$tmpd"
echo "--- Room impl present in dex? ---"
tmpd2=$(mktemp -d)
(cd "$tmpd2" && unzip -o -q "$OUT" 'classes*.dex')
for dx in "$tmpd2"/classes*.dex; do
  "$ANDROID_HOME/build-tools/34.0.0/dexdump" "$dx" 2>/dev/null | grep -q "Lcom/yk/browser/data/AppDatabase_Impl;" && echo "  $(basename "$dx"): AppDatabase_Impl present"
done
rm -rf "$tmpd2"
ls -la "$OUT"
