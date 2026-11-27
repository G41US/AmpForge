cmake_minimum_required(VERSION 3.22.1)
project(ampforge LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

find_package(oboe REQUIRED CONFIG)

file(GLOB NAM_SOURCES third_party/NAM/*.cpp third_party/NAM/wavenet/*.cpp)

# NAM registers its model types with static initialisers, so its sources are
# compiled straight into the library instead of a static archive.
add_library(ampforge SHARED engine.cpp chain.cpp ${NAM_SOURCES})

target_include_directories(ampforge PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${CMAKE_CURRENT_SOURCE_DIR}/third_party
    ${CMAKE_CURRENT_SOURCE_DIR}/third_party/NAM
    ${CMAKE_CURRENT_SOURCE_DIR}/third_party/nlohmann)
target_include_directories(ampforge SYSTEM PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/third_party/eigen)

target_compile_definitions(ampforge PRIVATE NAM_SAMPLE_FLOAT NAM_ENABLE_A2_FAST EIGEN_NO_DEBUG)
target_compile_options(ampforge PRIVATE -O3 -ffast-math -fno-finite-math-only -Wno-deprecated-declarations)
target_link_libraries(ampforge oboe::oboe log)
