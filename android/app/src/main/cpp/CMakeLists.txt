cmake_minimum_required(VERSION 3.22.1)
project(ptyjni C)

add_library(ptyjni SHARED pty.c)
target_compile_options(ptyjni PRIVATE -Wall -O2)
target_link_libraries(ptyjni log)
# Android 15+ 16KB 页面对齐
target_link_options(ptyjni PRIVATE "-Wl,-z,max-page-size=16384")
