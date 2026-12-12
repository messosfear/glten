cmake_minimum_required(VERSION 3.22)
project(ptyexec C)

# ptyexec is a native executable, not a JNI library. It is named lib*.so so the
# Android build treats it as a native artifact and extracts it into the app's
# native library directory, where the exec bit is set.
add_executable(ptyexec ptyexec.c)
set_target_properties(ptyexec PROPERTIES
        OUTPUT_NAME "libptyexec"
        SUFFIX ".so"
        PREFIX "")
target_compile_options(ptyexec PRIVATE -O2 -Wall -Wextra)

# Android 15 devices may run 16 KB pages; executables aligned to 4 KB will not
# load there.
target_link_options(ptyexec PRIVATE -Wl,-z,max-page-size=16384)
