cmake_minimum_required(VERSION 3.31)
project(tippi C)

# Nobody publishes an official Android build, so it is built here from the signed source.
include(FetchContent)
FetchContent_Declare(libsodium
    URL https://download.libsodium.org/libsodium/releases/libsodium-1.0.23.tar.gz
    URL_HASH SHA256=7a43b97568d3a6b6dbfe1ccef8f13a7a0a04d8ec06499c0353014d5bfe47adf4)
FetchContent_MakeAvailable(libsodium)

# It has no CMake build of its own. This does what its build.zig does for Linux: every C file, without the
# assembly, which is only for processors that phones don't have.
set(sodium ${libsodium_SOURCE_DIR}/src/libsodium)
file(GLOB_RECURSE sodium_sources CONFIGURE_DEPENDS ${sodium}/*.c)
configure_file(${libsodium_SOURCE_DIR}/builds/msvc/version.h ${CMAKE_BINARY_DIR}/sodium/version.h COPYONLY)

add_library(sodium STATIC ${sodium_sources})
target_include_directories(sodium
    PUBLIC ${sodium}/include ${sodium}/include/sodium ${CMAKE_BINARY_DIR} ${CMAKE_BINARY_DIR}/sodium)
target_compile_definitions(sodium
    PUBLIC SODIUM_STATIC
    PRIVATE
        _GNU_SOURCE CONFIGURED DEV_MODE NATIVE_LITTLE_ENDIAN ASM_HIDE_SYMBOL=.hidden TLS=_Thread_local
        HAVE_ATOMIC_OPS HAVE_C11_MEMORY_FENCES HAVE_GCC_MEMORY_FENCES HAVE_INLINE_ASM HAVE_INTTYPES_H
        HAVE_STDINT_H HAVE_CATCHABLE_ABRT HAVE_CATCHABLE_SEGV HAVE_CLOCK_GETTIME HAVE_GETAUXVAL
        HAVE_GETPID HAVE_MADVISE HAVE_MLOCK HAVE_MMAP HAVE_MPROTECT HAVE_NANOSLEEP HAVE_POSIX_MEMALIGN
        HAVE_PTHREAD HAVE_PTHREAD_PRIO_INHERIT HAVE_RAISE HAVE_SYSCONF HAVE_SYS_AUXV_H
        HAVE_SYS_MMAN_H HAVE_SYS_PARAM_H HAVE_SYS_RANDOM_H HAVE_WEAK_SYMBOLS
        $<$<EQUAL:${CMAKE_SIZEOF_VOID_P},8>:HAVE_TI_MODE>)
target_compile_options(sodium PRIVATE -fvisibility=hidden -fno-strict-aliasing -fno-strict-overflow -w)
# With debug info, NDK 30's compiler takes minutes and over 12 GB for this one file on 32-bit ARM, which
# is more than CI has.
set_source_files_properties(${sodium}/crypto_core/keccak1600/ref/keccak1600_ref.c
    PROPERTIES COMPILE_OPTIONS -g0)

add_library(tippi SHARED sodium.c)
target_compile_options(tippi PRIVATE -Wall -Wextra -Werror -fvisibility=hidden)
target_link_libraries(tippi PRIVATE sodium)
