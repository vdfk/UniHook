cmake_minimum_required(VERSION 3.22)
project(unihook_native LANGUAGES C CXX ASM)

set(UNIHOOK_CXX_FLAGS
    -Wall -Wextra -Werror -fvisibility=hidden -fno-exceptions -fno-rtti
    -ffunction-sections -fdata-sections)

# ---------------------------------------------------------------------------
# 1. Generic core (ELF / XZ / Dart AOT / process utils — zero HyperOS deps)
# ---------------------------------------------------------------------------
add_library(unihook_xz STATIC
    core/xz/xz_crc32.c
    core/xz/xz_crc64.c
    core/xz/xz_dec_lzma2.c
    core/xz/xz_dec_stream.c
)
target_compile_definitions(unihook_xz PRIVATE XZ_DEC_SINGLE XZ_USE_CRC64)
target_compile_options(unihook_xz PRIVATE -fvisibility=hidden -ffunction-sections -fdata-sections)
set_target_properties(unihook_xz PROPERTIES POSITION_INDEPENDENT_CODE ON)

add_library(unihook_core_resolver STATIC
    core/dart_aot.cpp
    core/elf_resolver.cpp
    core/process_util.cpp
    core/safe_mode_guard.cpp
)
target_compile_features(unihook_core_resolver PUBLIC cxx_std_17)
target_compile_definitions(unihook_core_resolver PRIVATE XZ_USE_CRC64)
target_compile_options(unihook_core_resolver PRIVATE ${UNIHOOK_CXX_FLAGS})
set_target_properties(unihook_core_resolver PROPERTIES POSITION_INDEPENDENT_CODE ON)
target_link_libraries(unihook_core_resolver PUBLIC unihook_xz ${CMAKE_DL_LIBS})

# ---------------------------------------------------------------------------
# 2. Isolated resolver layers (HyperOS system apps vs standard Android apps)
# ---------------------------------------------------------------------------
add_library(unihook_hyperos_resolver STATIC
    hyperos/hyos_runtime.cpp
    hyperos/miuihome/miuihome_resolver.cpp
)
target_compile_features(unihook_hyperos_resolver PUBLIC cxx_std_17)
target_compile_options(unihook_hyperos_resolver PRIVATE ${UNIHOOK_CXX_FLAGS})
set_target_properties(unihook_hyperos_resolver PROPERTIES POSITION_INDEPENDENT_CODE ON)
target_link_libraries(unihook_hyperos_resolver PUBLIC unihook_core_resolver)

add_library(unihook_apps_resolver STATIC
    apps/casiowac/casiowac_resolver.cpp
)
target_compile_features(unihook_apps_resolver PUBLIC cxx_std_17)
target_compile_options(unihook_apps_resolver PRIVATE ${UNIHOOK_CXX_FLAGS})
set_target_properties(unihook_apps_resolver PROPERTIES POSITION_INDEPENDENT_CODE ON)
target_link_libraries(unihook_apps_resolver PUBLIC unihook_core_resolver)

if(NOT ANDROID)
    add_executable(unihook_miuihome_test ../../test/cpp/miuihome_native_test.cpp)
    target_compile_features(unihook_miuihome_test PRIVATE cxx_std_17)
    target_compile_options(unihook_miuihome_test PRIVATE -Wall -Wextra -Werror)
    target_link_libraries(unihook_miuihome_test PRIVATE unihook_hyperos_resolver m)

    add_executable(unihook_casiowac_test ../../test/cpp/casiowac_native_test.cpp)
    target_compile_features(unihook_casiowac_test PRIVATE cxx_std_17)
    target_compile_options(unihook_casiowac_test PRIVATE -Wall -Wextra -Werror)
    target_link_libraries(unihook_casiowac_test PRIVATE unihook_apps_resolver m)
    return()
endif()

if(NOT ANDROID_ABI STREQUAL "arm64-v8a")
    message(FATAL_ERROR "UniHook native entry requires Android arm64-v8a")
endif()

foreach(target IN ITEMS unihook_xz unihook_core_resolver unihook_hyperos_resolver unihook_apps_resolver)
    target_compile_options(${target} PRIVATE -mbranch-protection=standard)
endforeach()

set(UNIHOOK_ANDROID_CXX_FLAGS
    ${UNIHOOK_CXX_FLAGS} -fno-threadsafe-statics -mbranch-protection=standard)

# ---------------------------------------------------------------------------
# 3. Android runtime layers linked into the single libunihook_native.so
# ---------------------------------------------------------------------------
add_library(unihook_core_android STATIC
    core/dart_observer.S
    core/flutter_app_host.cpp
    core/native_hook_backend.cpp
)
target_compile_features(unihook_core_android PUBLIC cxx_std_17)
target_compile_options(unihook_core_android PRIVATE ${UNIHOOK_ANDROID_CXX_FLAGS})
set_target_properties(unihook_core_android PROPERTIES POSITION_INDEPENDENT_CODE ON)
target_link_libraries(unihook_core_android PUBLIC unihook_core_resolver log dl)

add_library(unihook_hyperos STATIC
    hyperos/miuihome/miuihome_hook.cpp
)
target_compile_features(unihook_hyperos PUBLIC cxx_std_17)
target_compile_options(unihook_hyperos PRIVATE ${UNIHOOK_ANDROID_CXX_FLAGS})
set_target_properties(unihook_hyperos PROPERTIES POSITION_INDEPENDENT_CODE ON)
target_link_libraries(unihook_hyperos PUBLIC unihook_hyperos_resolver unihook_core_android)

add_library(unihook_apps STATIC
    apps/casiowac/casiowac_hook.cpp
    apps/casiowac/casiowac_trampoline.S
)
target_compile_features(unihook_apps PUBLIC cxx_std_17)
target_compile_options(unihook_apps PRIVATE ${UNIHOOK_ANDROID_CXX_FLAGS})
set_target_properties(unihook_apps PROPERTIES POSITION_INDEPENDENT_CODE ON)
target_link_libraries(unihook_apps PUBLIC unihook_apps_resolver unihook_core_android)

add_library(unihook_native SHARED
    native_entry.cpp
)
target_compile_features(unihook_native PRIVATE cxx_std_17)
target_compile_options(unihook_native PRIVATE ${UNIHOOK_ANDROID_CXX_FLAGS})
target_link_options(unihook_native PRIVATE
    "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/exports.map"
    -Wl,--gc-sections -Wl,--no-undefined -Wl,-z,max-page-size=16384 -Wl,-z,relro -Wl,-z,now)
target_link_libraries(unihook_native PRIVATE unihook_hyperos unihook_apps unihook_core_android)
