cmake_minimum_required(VERSION 3.22.1)
project(synatools_bridge LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(ADRENOTOOLS_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/libadrenotools")
if(EXISTS "${ADRENOTOOLS_DIR}/CMakeLists.txt")
    add_subdirectory("${ADRENOTOOLS_DIR}" "${CMAKE_CURRENT_BINARY_DIR}/adrenotools_build")
else()
    include(FetchContent)
    FetchContent_Declare(libadrenotools
        GIT_REPOSITORY https://github.com/bylaws/libadrenotools.git
        GIT_TAG master
    )
    FetchContent_MakeAvailable(libadrenotools)
    set(ADRENOTOOLS_DIR "${libadrenotools_SOURCE_DIR}")
endif()

find_package(bytehook REQUIRED CONFIG)
find_package(shadowhook REQUIRED CONFIG)

add_library(synatools_bridge SHARED
    bridge.cpp
    hooks.cpp
    plt_hook.cpp
)

target_include_directories(synatools_bridge PRIVATE
    "${ADRENOTOOLS_DIR}/include"
    "${CMAKE_CURRENT_SOURCE_DIR}"
)

target_link_options(synatools_bridge PRIVATE
    "-Wl,-z,max-page-size=16384"
)

target_link_libraries(synatools_bridge PRIVATE
    adrenotools
    bytehook::bytehook
    shadowhook::shadowhook
    android
    log
    dl
)
