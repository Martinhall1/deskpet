cmake_minimum_required(VERSION 3.18)
project(deskpet_llama_jni C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

if (NOT DEFINED LLAMA_SRC OR LLAMA_SRC STREQUAL "")
    message(FATAL_ERROR "LLAMA_SRC must point to llama.cpp source directory")
endif()

# Keep only the static inference libraries needed by the JNI wrapper.
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_UI OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
set(GGML_CPU_ALL_VARIANTS OFF CACHE BOOL "" FORCE)
# Official llama.cpp Android arm64-v8a recommendation: KleidiAI runtime-dispatched kernels.
set(GGML_CPU_KLEIDIAI ON CACHE BOOL "" FORCE)
# Target device is Snapdragon 8+ Gen1 (arm64-v8a with dotprod); keep a single slim CPU backend.
set(GGML_CPU_ARM_ARCH "armv8.2-a+dotprod" CACHE STRING "" FORCE)

add_subdirectory("${LLAMA_SRC}" llama-build EXCLUDE_FROM_ALL)

add_library(llama_jni SHARED llama_jni.cpp)
target_include_directories(llama_jni PRIVATE
        "${LLAMA_SRC}/include"
        "${LLAMA_SRC}/ggml/include")
target_link_libraries(llama_jni PRIVATE llama log)
set_target_properties(llama_jni PROPERTIES
        OUTPUT_NAME "llama_jni"
        LIBRARY_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/out")
