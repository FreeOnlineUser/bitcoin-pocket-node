#!/usr/bin/env python3
"""The one change the app makes to Bitcoin Core: turn off fdsan's abort.

Android's fdsan aborts a process that closes a file descriptor it does not own
according to fdsan's tags. bitcoind trips it on GrapheneOS and is killed at
start. This sets the error level to 0 (off) at the top of AppInit(), on Android
only. dlsym is used because the function is missing below API 29.

Usage: fdsan.py path/to/src/bitcoind.cpp
"""
import sys

path = sys.argv[1]
src = open(path).read()
if "android_fdsan_set_error_level" in src:
    sys.exit("already patched: " + path)

include = "#include <compat/compat.h>\n"
if include not in src:
    sys.exit("include line not found in " + path)
src = src.replace(include, include + "#ifdef __ANDROID__\n#include <dlfcn.h>\n#endif\n", 1)

start = src.index("static bool AppInit(")
brace = src.index("{", start) + 1
src = src[:brace] + '''
#ifdef __ANDROID__
    {
        using fdsan_fn = void (*)(unsigned);
        auto set_level = reinterpret_cast<fdsan_fn>(
            dlsym(RTLD_DEFAULT, "android_fdsan_set_error_level"));
        if (set_level) set_level(0);
    }
#endif
''' + src[brace:]
open(path, "w").write(src)
