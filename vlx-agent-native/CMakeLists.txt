cmake_minimum_required(VERSION 3.20)
project(vlx_agent CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

if(NOT CMAKE_BUILD_TYPE)
    set(CMAKE_BUILD_TYPE Release)
endif()

# The agent runs inside the target JVM process where failures can impact the application,
# so keep compiler warnings strict.
#
# MSVC uses different flag names from GCC/Clang (`-Wall` is invalid in cl.exe),
# so configure each toolchain separately with equivalent intent: enable standard warnings,
# allow unused parameters, and retain debug symbols and frame pointers in release builds.
if(MSVC)
    add_compile_options(/W4 /wd4100)
    set(CMAKE_CXX_FLAGS_RELEASE "/O2 /Oy- /Zi /DNDEBUG")
    set(CMAKE_CXX_FLAGS_DEBUG "/Od /Zi")
else()
    add_compile_options(-Wall -Wextra -Wno-unused-parameter)
    set(CMAKE_CXX_FLAGS_RELEASE "-O2 -g -fno-omit-frame-pointer")
    set(CMAKE_CXX_FLAGS_DEBUG "-O0 -g")
endif()

# Locate JDK headers. Prefer JAVA_HOME if set; otherwise fall back to CMake's FindJNI.
if(DEFINED ENV{JAVA_HOME})
    set(JAVA_HOME_DIR $ENV{JAVA_HOME})
else()
    find_package(JNI REQUIRED)
    get_filename_component(JAVA_HOME_DIR "${JAVA_INCLUDE_PATH}/.." ABSOLUTE)
endif()

message(STATUS "Using JDK: ${JAVA_HOME_DIR}")

if(NOT EXISTS "${JAVA_HOME_DIR}/include/jvmti.h")
    message(FATAL_ERROR "jvmti.h not found under ${JAVA_HOME_DIR}/include; point JAVA_HOME to a JDK (not a JRE)")
endif()

set(PLATFORM_INCLUDE_DIR "")
if(APPLE)
    set(PLATFORM_INCLUDE_DIR "${JAVA_HOME_DIR}/include/darwin")
elseif(UNIX)
    set(PLATFORM_INCLUDE_DIR "${JAVA_HOME_DIR}/include/linux")
elseif(WIN32)
    set(PLATFORM_INCLUDE_DIR "${JAVA_HOME_DIR}/include/win32")
endif()

# zlib compresses all snapshot sections except raw heap data.
#
# Linux and macOS provide system zlib; Windows does not, so fetch and build zlib from source
# when unavailable. Pass -DVLX_USE_SYSTEM_ZLIB=OFF to exercise the bundled build path on
# machines that have system zlib installed.
option(VLX_USE_SYSTEM_ZLIB "Prefer system-installed zlib when available" ON)
set(VLX_ZLIB_VERSION 1.3.1)
set(VLX_ZLIB_SHA256 9a93b2b7dfdac77ceba5a558a580e74667dd6fede4585b91eefb60f03b72df23)

if(VLX_USE_SYSTEM_ZLIB)
    find_package(ZLIB QUIET)
endif()

if(ZLIB_FOUND)
    message(STATUS "Using system zlib: ${ZLIB_VERSION_STRING}")
    set(VLX_ZLIB_LINK_TARGET ZLIB::ZLIB)
else()
    if(VLX_USE_SYSTEM_ZLIB)
        message(STATUS "System zlib not found; building bundled zlib ${VLX_ZLIB_VERSION} (downloading source if not cached locally)")
    else()
        message(STATUS "VLX_USE_SYSTEM_ZLIB=OFF; building bundled zlib ${VLX_ZLIB_VERSION}")
    endif()

    # zlib is written in C while this project only declares CXX; enable the C compiler.
    enable_language(C)

    include(FetchContent)
    FetchContent_Declare(vlxzlib
        URL      "https://github.com/madler/zlib/releases/download/v${VLX_ZLIB_VERSION}/zlib-${VLX_ZLIB_VERSION}.tar.gz"
        URL_HASH "SHA256=${VLX_ZLIB_SHA256}"
        DOWNLOAD_EXTRACT_TIMESTAMP TRUE
        # Fetch source files only without importing zlib's own CMakeLists.txt, which would
        # add example binaries, shared libraries, and install rules using our warning flags.
        # Pointing SOURCE_SUBDIR at a subdirectory without CMakeLists.txt makes FetchContent
        # download and extract without configuring a subproject.
        SOURCE_SUBDIR contrib
    )
    # For offline builds, pre-populate the zlib source directory and pass
    # -DFETCHCONTENT_SOURCE_DIR_VLXZLIB=<path-to-zlib-src> to skip downloading.
    FetchContent_MakeAvailable(vlxzlib)

    # Compile only the deflate/inflate core needed for snapshot sections; omit the gz*
    # gzip file wrappers.
    set(VLX_ZLIB_SOURCES
        adler32.c compress.c crc32.c deflate.c infback.c
        inffast.c inflate.c inftrees.c trees.c uncompr.c zutil.c)
    list(TRANSFORM VLX_ZLIB_SOURCES PREPEND "${vlxzlib_SOURCE_DIR}/")

    add_library(vlx_zlib STATIC ${VLX_ZLIB_SOURCES})
    target_include_directories(vlx_zlib PUBLIC "${vlxzlib_SOURCE_DIR}")
    # Suppress warnings in third-party zlib sources so our own warnings stay visible.
    if(MSVC)
        # Clear directory-level /W4 inherited from add_compile_options above before adding /w,
        # avoiding MSVC D9025 override warnings on every file.
        set_property(TARGET vlx_zlib PROPERTY COMPILE_OPTIONS "")
        target_compile_options(vlx_zlib PRIVATE /w)
        target_compile_definitions(vlx_zlib PRIVATE _CRT_SECURE_NO_WARNINGS _CRT_NONSTDC_NO_DEPRECATE)
    else()
        target_compile_options(vlx_zlib PRIVATE -w)
    endif()

    set(VLX_ZLIB_LINK_TARGET vlx_zlib)
endif()

set(AGENT_SOURCES
    src/vlx_agent.cpp
    src/profiler.cpp
    src/options.cpp
    src/triggers.cpp
    src/trigger_engine.cpp
    src/dictionary.cpp
    src/sampler_jvmti.cpp
    src/sampler_stats.cpp
    src/heap_dumper.cpp
    src/heap_spill.cpp
    src/telemetry.cpp
    src/live_channel.cpp
    src/mbean_bridge.cpp
    src/snapshot_writer.cpp
    src/probe_bridge.cpp
    src/trace_bridge.cpp
    src/instrument_bridge.cpp
    src/thread_registry.cpp
    src/log.cpp
)

# Signal-based sampling is Unix-only; Windows lacks POSIX signals and uses JVMTI sampling.
if(UNIX)
    list(APPEND AGENT_SOURCES src/sampler_signal.cpp)
endif()

# Mach exception guard is macOS-only.
if(APPLE)
    list(APPEND AGENT_SOURCES src/mach_exception_guard.cpp)
endif()

add_library(vlxagent SHARED ${AGENT_SOURCES})

target_include_directories(vlxagent PRIVATE
    src
    "${JAVA_HOME_DIR}/include"
    "${PLATFORM_INCLUDE_DIR}"
)

target_link_libraries(vlxagent PRIVATE ${VLX_ZLIB_LINK_TARGET})
if(WIN32)
    target_link_libraries(vlxagent PRIVATE ws2_32)
endif()

if(APPLE)
    # JVM symbols (such as AsyncGetCallTrace) are provided by the host process at runtime.
    target_link_options(vlxagent PRIVATE -undefined dynamic_lookup)
    set_target_properties(vlxagent PROPERTIES SUFFIX ".dylib")
elseif(UNIX)
    # Notes on Linux linker flags:
    #
    # --no-undefined-version rejects version script nodes without matching symbols. We do not
    # use a version script (and recent binutils enables this by default), so keeping it is harmless.
    #
    # No Linux equivalent of macOS `-undefined dynamic_lookup` is needed because libvlxagent.so
    # has zero undefined JVM symbol references: AsyncGetCallTrace is resolved at runtime via
    # dlsym(RTLD_DEFAULT), and all JVMTI/JNI calls go through jvmtiEnv/JNIEnv function tables.
    #
    # pthread and dl were merged into libc in glibc 2.34, where linking them resolves to empty
    # stub libraries, but older glibc versions still require them explicitly.
    target_link_options(vlxagent PRIVATE -Wl,--no-undefined-version)
    target_link_libraries(vlxagent PRIVATE pthread dl)
endif()

# Platform macros used for conditional compilation.
if(APPLE)
    target_compile_definitions(vlxagent PRIVATE VLX_MACOS=1 VLX_UNIX=1)
elseif(UNIX)
    target_compile_definitions(vlxagent PRIVATE VLX_LINUX=1 VLX_UNIX=1)
elseif(WIN32)
    target_compile_definitions(vlxagent PRIVATE VLX_WINDOWS=1)
endif()

if(MSVC)
    # Suppress MSVC C4996 deprecation warnings on standard C functions such as getenv and fopen
    # so portable standard calls compile cleanly across all platforms.
    target_compile_definitions(vlxagent PRIVATE _CRT_SECURE_NO_WARNINGS)
endif()

# Place build artifacts directly in ../dist for convenient consumption.
set_target_properties(vlxagent PROPERTIES
    LIBRARY_OUTPUT_DIRECTORY "${CMAKE_SOURCE_DIR}/../dist"
    RUNTIME_OUTPUT_DIRECTORY "${CMAKE_SOURCE_DIR}/../dist"
)
