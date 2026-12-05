# simrelayd — SIM Relay host audio daemon (GPL-3.0-or-later). Build: ./build.sh (NDK, arm64-v8a + armeabi-v7a).
cmake_minimum_required(VERSION 3.22)
project(simrelayd C)
set(CMAKE_C_STANDARD 11)

# libopus 1.5.2 (BSD) — voice codec. Fixed-point build is fastest on phones without FPU concerns; we
# keep float (arm64 and NEON-era armv7 have good FPUs) and NEON intrinsics enabled by opus's own detection.
set(OPUS_BUILD_PROGRAMS OFF CACHE BOOL "" FORCE)
set(OPUS_BUILD_TESTING OFF CACHE BOOL "" FORCE)
set(OPUS_BUILD_SHARED_LIBRARY OFF CACHE BOOL "" FORCE)
set(OPUS_INSTALL_PKG_CONFIG_MODULE OFF CACHE BOOL "" FORCE)
set(OPUS_INSTALL_CMAKE_CONFIG_MODULE OFF CACHE BOOL "" FORCE)
add_subdirectory(third_party/opus-1.5.2 opus EXCLUDE_FROM_ALL)

# PCM I/O: the phone's own libtinyalsa.so (lib64, or lib for the 32-bit build), loaded at runtime (see audio.c ta_load).

add_executable(simrelayd simrelayd.c audio.c box.c)
# 16 KB-aligned segments: Android 15+ phones may run 16 KB-page kernels, where a 4 KB-aligned binary won't start (no call
# audio, box mode or charge limit on that host). 16 KB alignment also runs on 4 KB kernels.
target_link_options(simrelayd PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,-z,common-page-size=16384")
target_compile_options(simrelayd PRIVATE -Wall -Wextra -Werror)
target_link_libraries(simrelayd PRIVATE opus log m dl)

# The control handling against a made-up kernel (test/controls_test.c). Built and run by ./test.sh on a phone or an
# emulator; never part of the module (build.sh builds the simrelayd target only).
add_executable(controls_test EXCLUDE_FROM_ALL test/controls_test.c audio.c box.c)
target_compile_options(controls_test PRIVATE -Wall -Wextra -Werror)
target_link_libraries(controls_test PRIVATE opus log m dl)

# The stepped route (MediaTek's older audio driver) against a model of that driver: the daemon's control side and the
# audio pump, both compiled in (test/stepped_test.c, test/stepped_audio.c). Built and run by ./test.sh as well.
add_executable(stepped_test EXCLUDE_FROM_ALL test/stepped_test.c test/stepped_audio.c box.c)
target_compile_options(stepped_test PRIVATE -Wall -Wextra -Werror)
target_link_libraries(stepped_test PRIVATE opus log m dl)
