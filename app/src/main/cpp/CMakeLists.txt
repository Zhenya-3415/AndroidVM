# Author: @Zhenya3415 (TG)
cmake_minimum_required(VERSION 3.22.1)
project(avmcore LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(AVM_CORE_SOURCES
    core/common.cpp
    core/log.cpp
    core/logstore.cpp
    core/fs.cpp
    core/json.cpp
    core/archive.cpp
    core/exec.cpp
    core/evidence.cpp
    core/session.cpp
    core/platform.cpp
    core/settings.cpp
    core/supervisor.cpp
    core/crash.cpp
    core/core.cpp
    modules/device.cpp
    modules/security.cpp
    modules/virt.cpp
    modules/support.cpp
)

option(AVM_BUILD_TESTS "Build host-side tests (not for Android)" OFF)

if(AVM_BUILD_TESTS)
    # cmake -S . -B build -DAVM_BUILD_TESTS=ON && cmake --build build && ./build/avm_tests
    find_package(ZLIB REQUIRED)
    find_package(Threads REQUIRED)
    add_executable(avm_tests tests/test_main.cpp ${AVM_CORE_SOURCES})
    target_compile_definitions(avm_tests PRIVATE AVM_HOST=1)
    target_compile_options(avm_tests PRIVATE -Wall -Wextra -Wno-unused-parameter)
    target_link_libraries(avm_tests PRIVATE ZLIB::ZLIB Threads::Threads ${CMAKE_DL_LIBS})
    add_executable(avmroot helper/avm_root.cpp)
    set_target_properties(avmroot PROPERTIES OUTPUT_NAME libavmroot.so)
    add_dependencies(avm_tests avmroot)
    # Стресс-тесты (отказоустойчивость, гонки, утечки): ./build/avm_stress [полный]
    add_executable(avm_stress tests/stress/stress_main.cpp ${AVM_CORE_SOURCES})
    target_compile_definitions(avm_stress PRIVATE AVM_HOST=1)
    target_compile_options(avm_stress PRIVATE -Wall -Wextra -Wno-unused-parameter)
    target_link_libraries(avm_stress PRIVATE ZLIB::ZLIB Threads::Threads ${CMAKE_DL_LIBS})
else()
    add_library(avmcore SHARED ${AVM_CORE_SOURCES} jni/jni_bridge.cpp)
    target_compile_options(avmcore PRIVATE -Wall -Wextra -Wno-unused-parameter -fvisibility=hidden)
    # 16 КБ страницы памяти (Android 15+): без этого флага на старых NDK библиотека не загрузится на таких устройствах
    target_link_options(avmcore PRIVATE -Wl,-z,max-page-size=16384 -Wl,--no-undefined)
    target_link_libraries(avmcore PRIVATE log z ${CMAKE_DL_LIBS})
    # Исполняемый helper под именем lib*.so: так он попадает в APK и распаковывается в nativeLibraryDir
    add_executable(avmroot helper/avm_root.cpp)
    set_target_properties(avmroot PROPERTIES OUTPUT_NAME libavmroot.so
        RUNTIME_OUTPUT_DIRECTORY ${CMAKE_LIBRARY_OUTPUT_DIRECTORY})
    target_link_options(avmroot PRIVATE -Wl,-z,max-page-size=16384)
endif()
