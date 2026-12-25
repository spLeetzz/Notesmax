cmake_minimum_required(VERSION 3.21)

# Single-source version: derived at configure time from `git describe`.
# pkgbuild/PKGBUILD `pkgver=` stays manual-sync -- bump it alongside each tag.
# Tarball/no-git/no-tag builds fall back to 0.1.0 with no behaviour change.
set(_notesmax_fallback_version "0.1.0")
set(_notesmax_derived_version "${_notesmax_fallback_version}")
set(_notesmax_git_describe "")
find_package(Git QUIET)
if(GIT_FOUND)
  execute_process(
    COMMAND "${GIT_EXECUTABLE}" -C "${CMAKE_CURRENT_LIST_DIR}" describe --tags --always
    OUTPUT_VARIABLE _notesmax_git_describe
    OUTPUT_STRIP_TRAILING_WHITESPACE
    ERROR_QUIET
    RESULT_VARIABLE _notesmax_git_describe_result)
  if("${_notesmax_git_describe_result}" STREQUAL "0" AND _notesmax_git_describe)
    # vX.Y.Z, vX.Y.Z-N-gSHA, and ...-dirty all map to the X.Y.Z core.
    if("${_notesmax_git_describe}" MATCHES "^v?([0-9]+\\.[0-9]+\\.[0-9]+)")
      set(_notesmax_derived_version "${CMAKE_MATCH_1}")
    endif()
  endif()
endif()

project(notesmax VERSION ${_notesmax_derived_version} LANGUAGES CXX)
message(STATUS "notesmax version: ${PROJECT_VERSION} (git describe: '${_notesmax_git_describe}', derived: ${_notesmax_derived_version})")

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_AUTOMOC ON)
set(CMAKE_AUTORCC ON)
if(NOT CMAKE_BUILD_TYPE)
  set(CMAKE_BUILD_TYPE Release)
endif()

# Widgets and PrintSupport are for the system print dialog, which is why the
# app runs a QApplication rather than a QGuiApplication.
find_package(Qt6 REQUIRED COMPONENTS
  Core Gui Concurrent Network Widgets PrintSupport Qml Quick QuickControls2 DBus Test GuiPrivate)

# Everything but main.cpp, shared by the app and the tests, so each source
# compiles once and a new file in src/ needs no line here. An OBJECT library
# links every member into both binaries, so QML type registrations in static
# startup hooks (DeviceLink) are not dropped as unreferenced archive members.
file(GLOB notesmax_sources CONFIGURE_DEPENDS src/*.cpp src/*.h)
list(REMOVE_ITEM notesmax_sources ${CMAKE_SOURCE_DIR}/src/main.cpp)
add_library(notesmax_core OBJECT ${notesmax_sources})
target_include_directories(notesmax_core PUBLIC src)
target_link_libraries(notesmax_core PUBLIC
  Qt6::Core Qt6::Gui Qt6::Concurrent Qt6::Network Qt6::Widgets Qt6::PrintSupport
  Qt6::Qml Qt6::Quick Qt6::QuickControls2 Qt6::DBus)
target_compile_options(notesmax_core PUBLIC -Wall -Wextra)

add_executable(notesmax src/main.cpp src/resources.qrc)
target_link_libraries(notesmax PRIVATE notesmax_core)

include(GNUInstallDirs)
install(TARGETS notesmax RUNTIME DESTINATION "${CMAKE_INSTALL_BINDIR}")
install(FILES "${CMAKE_CURRENT_SOURCE_DIR}/pkgbuild/notesmax.desktop"
        DESTINATION "${CMAKE_INSTALL_DATADIR}/applications")
install(FILES "${CMAKE_CURRENT_SOURCE_DIR}/pkgbuild/notesmax.svg"
        DESTINATION "${CMAKE_INSTALL_DATADIR}/icons/hicolor/scalable/apps")

# The tests read the QML they drive straight from src/.
enable_testing()
add_executable(notesmax_tests tests/omawrite_tests.cpp)
target_link_libraries(notesmax_tests PRIVATE notesmax_core Qt6::Test Qt6::GuiPrivate)
add_test(NAME notesmax_tests COMMAND notesmax_tests)
# An empty platform theme keeps tests independent of the host desktop theme.
set_tests_properties(notesmax_tests PROPERTIES
  ENVIRONMENT "QT_QPA_PLATFORM=offscreen;QT_QPA_PLATFORMTHEME=")
