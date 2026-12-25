cmake_minimum_required(VERSION 3.22.1)
project(mipayhce_nci LANGUAGES C CXX)

add_library(mipayhce_nci SHARED
    nci/nci_symbol_resolver.cpp
    nci/nci_uid_controller.cpp
    nci/nci_ats_controller.cpp
    jni/nci_jni_bridge.cpp
)

target_include_directories(mipayhce_nci PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
)

target_compile_options(mipayhce_nci PRIVATE -O2 -Wall -Wextra)

# Support 16 KB page-size devices on NDK r27 and earlier.
target_link_options(mipayhce_nci PRIVATE
    -Wl,-z,max-page-size=16384
    -Wl,-z,common-page-size=16384
)

find_library(log-lib log)
target_link_libraries(mipayhce_nci ${log-lib})
