#!/usr/bin/env bash
#
# Build all project artifacts into dist/.
#
# Usage:
#   ./build.sh          Build all default targets (native, java, web)
#   ./build.sh native   Build native agent only
#   ./build.sh java     Build Java modules only
#   ./build.sh web      Build web frontend only
#   ./build.sh ide      Build both IDE plugins (IntelliJ and VS Code)
#   ./build.sh idea     Build IntelliJ plugin only
#   ./build.sh vscode   Build VS Code extension only
#
# The ide, idea, and vscode targets are excluded from the default build and must
# be requested explicitly: each downloads its own toolchain and SDK dependencies
# (Gradle distribution, IntelliJ Platform artifacts, npm packages) on first run.

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DIST="$ROOT/dist"
TARGET="${1:-all}"

mkdir -p "$DIST"

info() { printf '\033[36m==>\033[0m %s\n' "$1"; }
fail() { printf '\033[31mERROR:\033[0m %s\n' "$1" >&2; exit 1; }

# Allow verification and CI jobs to use an isolated local repository so parallel
# installs do not overwrite SNAPSHOT artifacts from other runs.
maven() {
    local args=()
    [ -n "${VLX_MAVEN_REPO:-}" ] && args+=("-Dmaven.repo.local=$VLX_MAVEN_REPO")
    mvn "${args[@]+"${args[@]}"}" "$@"
}

# Detect Cygwin / MSYS2 / Git Bash on Windows. These provide a POSIX shell on
# Windows, where native compilation must be delegated to MSVC.
is_windows_host() {
    case "$(uname -s)" in
        CYGWIN* | MINGW* | MSYS*) return 0 ;;
        *) return 1 ;;
    esac
}

find_jdk() {
    # On Windows, JAVA_HOME is typically formatted as C:\Program Files\...,
    # which must be converted to a POSIX path before bash file checks.
    if is_windows_host && [ -n "${JAVA_HOME:-}" ]; then
        case "$JAVA_HOME" in
            [A-Za-z]:[\\/]*) JAVA_HOME="$(cygpath -u "$JAVA_HOME")" && export JAVA_HOME ;;
        esac
    fi
    if [ -n "${JAVA_HOME:-}" ] && [ -f "$JAVA_HOME/include/jvmti.h" ]; then
        return
    fi
    # Use the system JDK locator on macOS when available.
    if command -v /usr/libexec/java_home >/dev/null 2>&1; then
        JAVA_HOME="$(/usr/libexec/java_home -v 21 2>/dev/null || /usr/libexec/java_home)"
        export JAVA_HOME
    fi
    # Probe common JDK installation directories on Windows.
    if is_windows_host && [ ! -f "${JAVA_HOME:-}/include/jvmti.h" ]; then
        local candidate
        for candidate in /cygdrive/[a-z]/Program\ Files/Zulu/*/ \
                         /cygdrive/[a-z]/Program\ Files/Java/*/ \
                         /cygdrive/[a-z]/Program\ Files/Eclipse\ Adoptium/*/ \
                         /[a-z]/Program\ Files/Zulu/*/ \
                         /[a-z]/Program\ Files/Java/*/ \
                         /[a-z]/Program\ Files/Eclipse\ Adoptium/*/; do
            if [ -f "${candidate}include/jvmti.h" ]; then
                JAVA_HOME="${candidate%/}"
                export JAVA_HOME
                break
            fi
        done
    fi
    [ -f "${JAVA_HOME:-}/include/jvmti.h" ] || \
        fail "JDK headers (include/jvmti.h) not found. Point JAVA_HOME to a JDK (not a JRE) and retry."
}

# ---------------- Windows: compile with MSVC ----------------
#
# The output must be a native MSVC DLL. Binaries produced by Cygwin GCC depend
# on the cygwin1.dll POSIX emulation layer and cannot be loaded by a Windows JVM
# via -agentpath. See docs/windows-build.md for details.

# Locate vcvars64.bat, which configures compiler, include, and library paths in
# the environment required by cl.exe.
find_vcvars() {
    if [ -n "${VLX_VCVARS:-}" ]; then
        printf '%s' "$VLX_VCVARS"
        return
    fi
    # Query vswhere.exe first when Visual Studio is installed.
    local vswhere root
    for vswhere in "/cygdrive/c/Program Files (x86)/Microsoft Visual Studio/Installer/vswhere.exe" \
                   "/c/Program Files (x86)/Microsoft Visual Studio/Installer/vswhere.exe"; do
        [ -x "$vswhere" ] || continue
        root="$("$vswhere" -latest -products '*' \
                -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 \
                -property installationPath 2>/dev/null | tr -d '\r' | head -1)"
        [ -n "$root" ] || continue
        root="$(cygpath -u "$root")"
        if [ -f "$root/VC/Auxiliary/Build/vcvars64.bat" ]; then
            printf '%s' "$root/VC/Auxiliary/Build/vcvars64.bat"
            return
        fi
    done
    # Fall back to common Visual Studio installation paths.
    local guess
    for guess in /cygdrive/[a-z]/Program\ Files*/Microsoft\ Visual\ Studio/*/*/VC/Auxiliary/Build/vcvars64.bat \
                 /[a-z]/Program\ Files*/Microsoft\ Visual\ Studio/*/*/VC/Auxiliary/Build/vcvars64.bat; do
        if [ -f "$guess" ]; then
            printf '%s' "$guess"
            return
        fi
    done
}

# Run a command inside an initialized MSVC command environment.
#
# vcvars64.bat populates environment variables only inside its own cmd.exe
# process, so invoking it separately from bash would discard its environment.
# Both the vcvars64.bat call and the target command are written into a single
# temporary batch file executed in one cmd.exe invocation.
msvc_run() {
    local cmdline="$1"
    local tmpdir bat rc=0
    tmpdir="$(mktemp -d)"
    bat="$tmpdir/vlx-msvc.bat"
    {
        printf '@echo off\r\n'
        printf 'call "%s" >nul\r\n' "$VLX_VCVARS_WIN"
        printf 'if errorlevel 1 exit /b 1\r\n'
        printf 'set "JAVA_HOME=%s"\r\n' "$VLX_JAVA_HOME_WIN"
        printf '%s\r\n' "$cmdline"
    } > "$bat"
    cmd.exe /c "$(cygpath -w "$bat")" || rc=$?
    rm -rf "$tmpdir"
    return $rc
}

build_native_windows() {
    find_jdk
    info "Building native agent (JDK: ${JAVA_HOME})"

    local vcvars
    vcvars="$(find_vcvars)"
    [ -n "$vcvars" ] || fail "vcvars64.bat not found. Install Visual Studio 2022 with the 'Desktop development with C++' workload, or set VLX_VCVARS to its path."
    info "MSVC environment: $vcvars"

    # Prefer the CMake and Ninja bundled with the Visual Studio 2022 C++ workload.
    local vsroot="${vcvars%/VC/Auxiliary/Build/vcvars64.bat}"
    local vscmake="$vsroot/Common7/IDE/CommonExtensions/Microsoft/CMake"
    local cmake_exe="" ninja_exe=""
    [ -x "$vscmake/CMake/bin/cmake.exe" ] && cmake_exe="$vscmake/CMake/bin/cmake.exe"
    [ -x "$vscmake/Ninja/ninja.exe" ] && ninja_exe="$vscmake/Ninja/ninja.exe"
    if [ -z "$cmake_exe" ]; then
        # Fall back to cmake.exe on PATH. Must be a native Windows cmake.exe,
        # not a Cygwin package build that targets Cygwin GCC.
        cmake_exe="$(command -v cmake.exe 2>/dev/null || true)"
    fi
    [ -n "$cmake_exe" ] || fail "cmake.exe not found. Install the Visual Studio 2022 C++ workload (expected under $vscmake\\CMake\\bin)."
    info "CMake: $cmake_exe"

    VLX_VCVARS_WIN="$(cygpath -w "$vcvars")"
    VLX_JAVA_HOME_WIN="$(cygpath -w "$JAVA_HOME")"

    # Use a distinct build directory on Windows because Windows and Unix CMake
    # caches are incompatible when sharing a working tree.
    local builddir="$ROOT/vlx-agent-native/build-win"
    mkdir -p "$builddir"

    local gen_args="-G Ninja"
    if [ -n "$ninja_exe" ]; then
        gen_args="-G Ninja -DCMAKE_MAKE_PROGRAM=\"$(cygpath -w "$ninja_exe")\""
    elif ! command -v ninja.exe >/dev/null 2>&1; then
        # Fall back to the multi-config Visual Studio generator if Ninja is
        # unavailable; artifacts land under Release\ and are moved up below.
        gen_args=""
    fi

    local extra_args="${VLX_CMAKE_ARGS:-}"
    local logfile="$builddir/configure.log"
    if ! msvc_run "\"$(cygpath -w "$cmake_exe")\" -S \"$(cygpath -w "$ROOT/vlx-agent-native")\" -B \"$(cygpath -w "$builddir")\" $gen_args -DCMAKE_BUILD_TYPE=Release $extra_args" > "$logfile" 2>&1; then
        cat "$logfile" >&2
        fail "CMake configure failed (full output in ${logfile})"
    fi

    msvc_run "\"$(cygpath -w "$cmake_exe")\" --build \"$(cygpath -w "$builddir")\" --config Release" \
        || fail "CMake build failed"

    # Multi-config generators emit binaries into dist\Release\; move them to
    # dist\ for consistency across platforms.
    if [ -f "$DIST/Release/vlxagent.dll" ]; then
        mv -f "$DIST/Release/vlxagent.dll" "$DIST/vlxagent.dll"
        [ -f "$DIST/Release/vlxagent.pdb" ] && mv -f "$DIST/Release/vlxagent.pdb" "$DIST/vlxagent.pdb"
        rmdir "$DIST/Release" 2>/dev/null || true
    fi
    [ -f "$DIST/vlxagent.dll" ] || fail "Build finished, but dist/vlxagent.dll was not found"

    info "Native agent written to dist/vlxagent.dll"
}

build_native() {
    if is_windows_host; then
        build_native_windows
        return
    fi
    find_jdk
    info "Building native agent (JDK: ${JAVA_HOME})"
    command -v cmake >/dev/null 2>&1 || fail "cmake is not installed"

    local builddir="$ROOT/vlx-agent-native/build"
    # Pass extra CMake options via VLX_CMAKE_ARGS, e.g. to verify the bundled
    # zlib fallback path without system zlib:
    #   VLX_CMAKE_ARGS=-DVLX_USE_SYSTEM_ZLIB=OFF ./build.sh native
    # Remove vlx-agent-native/build before changing cached configuration flags.
    local extra_args=()
    [ -n "${VLX_CMAKE_ARGS:-}" ] && read -r -a extra_args <<< "$VLX_CMAKE_ARGS"
    cmake -S "$ROOT/vlx-agent-native" -B "$builddir" \
          -DCMAKE_BUILD_TYPE=Release ${NINJA:+-G Ninja} "${extra_args[@]+"${extra_args[@]}"}" >/dev/null

    if command -v ninja >/dev/null 2>&1 && [ -f "$builddir/build.ninja" ]; then
        (cd "$builddir" && ninja)
    else
        cmake --build "$builddir" --config Release
    fi
    # On Linux, an unstripped .so with -g debug sections is ~17 MB; when mounted
    # into a profiled container, the entire file enters page cache and counts
    # toward the container memory limit. Split DWARF debug sections into a
    # separate .debug file linked via .gnu_debuglink while keeping the symbol
    # table intact for signal-path scanning and stack symbolization. Skip if
    # already stripped during an incremental build, and avoid grep -q so readelf
    # does not receive SIGPIPE under pipefail.
    local lib="$DIST/libvlxagent.so"
    if [ "$(uname -s)" = Linux ] && [ -f "$lib" ] && command -v objcopy >/dev/null 2>&1 \
            && readelf -S "$lib" 2>/dev/null | grep '\.debug_info' >/dev/null; then
        objcopy --only-keep-debug "$lib" "$lib.debug" \
            && objcopy --strip-debug --add-gnu-debuglink="$lib.debug" "$lib" \
            || fail "Failed to split debug info for native agent"
    fi
    info "Native agent written to dist/"
}

# Copy the built JAR of a Maven module into dist/.
#
# Arguments: module target directory, JAR filename prefix, destination path.
# Pass the prefix with a trailing hyphen (e.g. "vlx-server-") so original-*.jar
# backups left by maven-shade-plugin are not matched.
#
# Both zero matches (Maven failed to package the JAR) and multiple matches
# (stale artifacts in target/) fail loudly rather than leaving outdated JARs in
# dist/. Classifier JARs (-shaded, -sources, -javadoc, -tests) are excluded:
# on Windows hosts, maven-shade-plugin (ShadeMojo.replaceFile) writes
# -shaded.jar and renames it over the main JAR, falling back to a byte-identical
# copy without deleting -shaded.jar when File.renameTo fails. Only the primary
# <prefix><version>.jar is considered a candidate.
collect_jar() {
    local dir="$1" prefix="$2" dest="$3"
    local matches=() f
    for f in "$dir/$prefix"*.jar; do
        [ -f "$f" ] || continue
        case "$f" in
            *-shaded.jar | *-sources.jar | *-javadoc.jar | *-tests.jar) continue ;;
        esac
        matches+=("$f")
    done
    if [ "${#matches[@]}" -eq 0 ]; then
        fail "No $prefix*.jar found in $dir; Maven did not produce the module artifact"
    fi
    if [ "${#matches[@]}" -gt 1 ]; then
        printf '%s\n' "${matches[@]}" | sed 's/^/    /' >&2
        fail "Matched ${#matches[@]} $prefix*.jar files in $dir (listed above). Run 'mvn clean' before rebuilding."
    fi
    # Atomic replacement: any running JVM keeps reading the old inode instead of
    # seeing a partially overwritten JAR during lazy class loading.
    local staged
    staged="$(mktemp "${dest}.XXXXXX")" || fail "Failed to create temporary staging artifact"
    if ! cp -f "${matches[0]}" "$staged" || ! mv -f "$staged" "$dest"; then
        rm -f "$staged"
        fail "Failed to copy ${matches[0]} to $dest"
    fi
}

build_java() {
    find_jdk
    info "Building Java modules"
    command -v mvn >/dev/null 2>&1 || fail "maven is not installed"

    (cd "$ROOT" && maven -q package -DskipTests) || fail "mvn package failed"

    collect_jar "$ROOT/vlx-server/target" "vlx-server-" "$DIST/vlx-server.jar"
    collect_jar "$ROOT/vlx-cli/target" "vlx-cli-" "$DIST/vlx-cli.jar"
    collect_jar "$ROOT/vlx-agent-java/target" "vlx-agent-java-" "$DIST/vlx-agent.jar"
    # Custom probe annotation JAR: referenced at compile time only, not required on the runtime classpath.
    collect_jar "$ROOT/vlx-probe-api/target" "vlx-probe-api-" "$DIST/vlx-probe-api.jar"

    # Thin CLI wrapper scripts around vlx-cli.jar.
    cat > "$DIST/vprof" <<'WRAPPER'
#!/usr/bin/env bash
DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
exec java -jar "$DIR/vlx-cli.jar" "$@"
WRAPPER
    chmod +x "$DIST/vprof"

    printf '@echo off\r\njava -jar "%%~dp0vlx-cli.jar" %%*\r\n' > "$DIST/vprof.cmd"
    rm -f "$DIST/vlx"

    info "Java modules written to dist/"
}

build_web() {
    info "Building web frontend"
    command -v pnpm >/dev/null 2>&1 || fail "pnpm is not installed"
    [ -d "$ROOT/vlx-web" ] || fail "vlx-web directory not found"
    local source_sha="${VLX_BUILD_SOURCE_SHA:-}"
    local source_checker="$ROOT/tools/web-build-source.py" source_root="$ROOT"
    if is_windows_host; then
        source_checker="$(cygpath -m "$source_checker")"
        source_root="$(cygpath -m "$source_root")"
    fi
    if [ -z "$source_sha" ]; then
        [ -e "$ROOT/.git" ] || fail "Archive builds must set VLX_BUILD_SOURCE_SHA explicitly instead of reading an outer repository HEAD"
        source_sha="$(git -C "$source_root" rev-parse HEAD)" || fail "Failed to read build source commit"
    fi
    python3 "$source_checker" "$source_root" "$source_sha" || fail "Pinned web source verification failed"
    (cd "$ROOT/vlx-web" && pnpm install --frozen-lockfile) || fail "Frozen frontend dependency installation failed"
    (cd "$ROOT/vlx-web" && VITE_SOURCE_SHA="$source_sha" VITE_USE_MOCK=0 pnpm build) || fail "Web frontend build failed"
    info "Web frontend written to vlx-web/dist/"
}

# ---------------- IDE plugins ----------------
#
# Excluded from 'all' and built only when './build.sh ide' (or idea / vscode) is
# invoked explicitly, since the IntelliJ plugin downloads Gradle and IntelliJ
# Platform artifacts and the VS Code extension installs npm / TypeScript packages.

build_idea_plugin() {
    info "Building IntelliJ plugin"
    [ -d "$ROOT/vlx-idea-plugin" ] || fail "vlx-idea-plugin directory not found"
    # The plugin references the vlx-gate JAR (agent option builder) produced by Maven.
    ls "$ROOT"/vlx-gate/target/vlx-gate-*.jar > /dev/null 2>&1 \
        || fail "vlx-gate is not packaged yet. Run './build.sh java' first."

    find_jdk
    (cd "$ROOT/vlx-idea-plugin" && ./gradlew --quiet buildPlugin) \
        || fail "IntelliJ plugin build failed"

    # Select the distribution zip matching pluginVersion in gradle.properties so
    # older archives left in build/distributions are not picked up.
    local version zip
    version="$(sed -n 's/^pluginVersion=//p' "$ROOT/vlx-idea-plugin/gradle.properties")"
    zip="$ROOT/vlx-idea-plugin/build/distributions/vlx-idea-plugin-$version.zip"
    [ -f "$zip" ] || fail "Build finished, but build/distributions/vlx-idea-plugin-$version.zip was not found"
    cp -f "$zip" "$DIST/$(basename "$zip")"
    info "IntelliJ plugin written to dist/$(basename "$zip")"
}

build_vscode_plugin() {
    info "Building VS Code extension"
    [ -d "$ROOT/vlx-vscode-plugin" ] || fail "vlx-vscode-plugin directory not found"
    command -v npm > /dev/null 2>&1 || fail "npm is not installed"

    (cd "$ROOT/vlx-vscode-plugin" && npm install --no-audit --no-fund) \
        || fail "Failed to install VS Code extension dependencies"
    (cd "$ROOT/vlx-vscode-plugin" && npm run --silent compile) \
        || fail "VS Code extension compilation failed"
    [ -f "$ROOT/vlx-vscode-plugin/out/extension.js" ] \
        || fail "Compilation finished, but out/extension.js was not found"
    info "VS Code extension written to vlx-vscode-plugin/out/"
}

case "$TARGET" in
    native) build_native ;;
    java)   build_java ;;
    web)    build_web ;;
    ide)
        build_idea_plugin
        build_vscode_plugin
        ;;
    idea)   build_idea_plugin ;;
    vscode) build_vscode_plugin ;;
    all)
        build_native
        build_java
        if [ -f "$ROOT/vlx-web/package.json" ]; then
            build_web
        else
            info "Skipping web frontend (vlx-web/package.json not found)"
        fi
        ;;
    *) fail "Unknown target: ${TARGET} (available: all / native / java / web / ide / idea / vscode)" ;;
esac

echo
info "Build complete; artifacts in dist/"
ls -1 "$DIST" 2>/dev/null | sed 's/^/    /'
