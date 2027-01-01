cmake_minimum_required(VERSION 3.22.1)
project(lyra_qnn LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(lyra_qnn SHARED
    lyra_qnn_jni.cpp
)

target_include_directories(lyra_qnn PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/qnn_include
    ${CMAKE_CURRENT_SOURCE_DIR}/qnn_include/QNN
)

target_compile_options(lyra_qnn PRIVATE
    -O3
    -ffast-math
    -fvisibility=hidden
    -Wall
    -Wextra
    -Wno-unused-parameter
)

# Android 15/16/17 16 KB page-size alignment guarantee
target_link_options(lyra_qnn PRIVATE
    "-Wl,-z,max-page-size=16384"
    "-Wl,-z,common-page-size=16384"
)

find_library(log-lib log)
target_link_libraries(lyra_qnn PRIVATE
    ${log-lib}
    dl
)
