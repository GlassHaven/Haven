cmake_minimum_required(VERSION 3.22.1)
project(pty_bridge)

add_library(pty_bridge SHARED pty_bridge.c)
target_link_libraries(pty_bridge log)

# Launcher for the UML guest transport: execs passt and the UML kernel
# wired over a socketpair. The kernel, stub and passt binaries are
# fetched (fetch-uml.sh); only the launcher is built here.
# The output name must stay libuml-net.so (hyphen) — NativeFeatures,
# buildLaunchCommand and the terminal-flavour jniLibs exclude all use it.
# It must be a statically linked executable (same pattern as libproot.so),
# not a SHARED library: PtyBridge execve's the file, and exec of an
# ET_DYN with no entry point dies with SIGILL on the first instruction.
add_executable(uml-net uml_net.c)
# -fno-emulated-tls: the Android triple defaults clang to emutls, which
# drops the TLS pad out of PT_TLS and trips bionic's static-init check
# ("TLS segment is underaligned") at exec time — same recipe as the
# prototype's probe build. uml_net.c itself uses no TLS; libc.a's does.
target_compile_options(uml-net PRIVATE -fno-emulated-tls)
target_link_options(uml-net PRIVATE -static -fno-emulated-tls)
set_target_properties(uml-net PROPERTIES PREFIX "lib" OUTPUT_NAME "uml-net" SUFFIX ".so")

# Static guest CLI client (#837) bind-mounted into PRoot at
# /usr/local/bin/shizuku and /usr/local/bin/rish. Connects to Haven's
# SO_PEERCRED-authenticated Unix socket in /tmp/.haven-shizuku.sock so any
# guest distro (Alpine musl, Debian glibc, etc.) gets an interactive Shizuku
# TTY shell without staging DEX files or calling Android Binder inside PRoot.
add_executable(haven-shizuku haven_shizuku.c)
target_compile_options(haven-shizuku PRIVATE -fno-emulated-tls)
target_link_options(haven-shizuku PRIVATE -static -fno-emulated-tls)
set_target_properties(haven-shizuku PROPERTIES PREFIX "lib" OUTPUT_NAME "haven-shizuku" SUFFIX ".so")

# Static guest CLI client (#863) bind-mounted into PRoot / chroot-ng at
# /usr/local/bin/haven-docker and /usr/local/bin/docker. Connects to Haven's
# SO_PEERCRED-authenticated Unix socket in /tmp/.haven-oci.sock so any guest
# distro can run daemonless `docker build` and `docker compose up -d`.
add_executable(haven-oci haven_oci.c)
target_compile_options(haven-oci PRIVATE -fno-emulated-tls)
target_link_options(haven-oci PRIVATE -static -fno-emulated-tls)
set_target_properties(haven-oci PROPERTIES PREFIX "lib" OUTPUT_NAME "haven-oci" SUFFIX ".so")
