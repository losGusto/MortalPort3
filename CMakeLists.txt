cmake_minimum_required(VERSION 3.18.1)
project(umk3native)

add_library(umk3native SHARED native-lib.cpp)
target_compile_options(umk3native PRIVATE -O2)
target_link_options(umk3native PRIVATE -Wl,-z,max-page-size=16384)
find_library(log-lib log)
target_link_libraries(umk3native ${log-lib} android dl)
