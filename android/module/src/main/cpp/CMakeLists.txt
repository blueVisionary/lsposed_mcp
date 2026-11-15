cmake_minimum_required(VERSION 3.22.1)
project(runtime_channel)
add_library(runtime_channel SHARED analysis.cpp)
target_link_libraries(runtime_channel log dl)
target_link_options(runtime_channel PRIVATE
    "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/exports.map")
if(CMAKE_BUILD_TYPE STREQUAL "Debug")
    add_library(runtime_fixture SHARED ../../debug/cpp/fixture.cpp)
endif()
