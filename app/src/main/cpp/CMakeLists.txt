cmake_minimum_required(VERSION 3.22.1)
project(localai)
include(FetchContent)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_MTMD ON CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_CUDA OFF CACHE BOOL "" FORCE)
set(GGML_VULKAN OFF CACHE BOOL "" FORCE)
set(GGML_METAL OFF CACHE BOOL "" FORCE)
FetchContent_Declare(llama_cpp
    GIT_REPOSITORY https://github.com/ggml-org/llama.cpp.git
    GIT_TAG b8185
    GIT_SHALLOW TRUE
)
FetchContent_MakeAvailable(llama_cpp)

# llama.cpp does not add tools/mtmd when the common/tools bundle is disabled.
# Build the standalone mtmd library explicitly and keep its CLI targets out of ALL.
add_subdirectory(${llama_cpp_SOURCE_DIR}/tools/mtmd ${CMAKE_CURRENT_BINARY_DIR}/llama-mtmd)
set_property(TARGET llama-llava-cli llama-gemma3-cli llama-minicpmv-cli llama-qwen2vl-cli llama-mtmd-cli PROPERTY EXCLUDE_FROM_ALL TRUE)
add_library(localai SHARED llama-jni.cpp)
find_library(android-log log)
target_link_libraries(localai PRIVATE llama mtmd ${android-log})
