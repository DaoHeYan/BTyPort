cmake_minimum_required(VERSION 3.12)
project(btyport_reply_tests LANGUAGES CXX)
enable_testing()
add_executable(reply_queue_test reply_queue_test.cpp)
target_compile_features(reply_queue_test PRIVATE cxx_std_17)
target_include_directories(reply_queue_test PRIVATE ../src)
target_compile_definitions(reply_queue_test PRIVATE
    BTYPORT_PROTOCOL_FIXTURE_DIR="${CMAKE_CURRENT_SOURCE_DIR}/../../../protocol/fixtures")
add_test(NAME reply_queue_faults COMMAND reply_queue_test)
add_executable(protocol_fixture_test protocol_fixture_test.cpp)
target_compile_features(protocol_fixture_test PRIVATE cxx_std_17)
target_include_directories(protocol_fixture_test PRIVATE ../src)
target_compile_definitions(protocol_fixture_test PRIVATE
    BTYPORT_PROTOCOL_FIXTURE_DIR="${CMAKE_CURRENT_SOURCE_DIR}/../../../protocol/fixtures")
add_test(NAME shared_protocol_contract COMMAND protocol_fixture_test)

# Only the full addon build has the SDK. The portable core tests remain standalone.
if(TARGET Fcitx5::Core AND CMAKE_SYSTEM_NAME STREQUAL "Linux")
    find_program(DBUS_RUN_SESSION dbus-run-session)
    if(NOT DBUS_RUN_SESSION)
        message(FATAL_ERROR "Adapter integration tests require dbus-run-session (package dbus-daemon)")
    endif()
    add_executable(adapter_event_test adapter_event_test.cpp ../src/BTyPortSpp.cpp)
    target_link_libraries(adapter_event_test PRIVATE Fcitx5::Core)
    target_include_directories(adapter_event_test PRIVATE ../src)
    target_compile_options(adapter_event_test PRIVATE -Wall -Wextra -Werror)
    target_compile_definitions(adapter_event_test PRIVATE
        BTYPORT_PROTOCOL_FIXTURE_DIR="${CMAKE_CURRENT_SOURCE_DIR}/../../../protocol/fixtures")
    file(STRINGS "${CMAKE_CURRENT_SOURCE_DIR}/../../../protocol/fixtures/sessions.tsv" SESSION_ROWS)
    set(ADAPTER_SCENARIOS fragmentation backpressure corruption no_focus focus_switch peer_error
        deadline replacement disconnect destruction overflow large_text staged_limit large_rejected edit_keys
        bluez_delayed_start bluez_race_before_query_reply)
    foreach(ROW IN LISTS SESSION_ROWS)
        if(NOT ROW MATCHES "^#" AND NOT ROW STREQUAL "")
            string(REGEX REPLACE "\t.*" "" SCENARIO "${ROW}")
            list(APPEND ADAPTER_SCENARIOS "${SCENARIO}")
        endif()
    endforeach()
    foreach(SCENARIO IN LISTS ADAPTER_SCENARIOS)
        add_test(NAME "adapter_${SCENARIO}"
            COMMAND "${DBUS_RUN_SESSION}" -- $<TARGET_FILE:adapter_event_test> "${SCENARIO}")
        set_tests_properties("adapter_${SCENARIO}" PROPERTIES TIMEOUT 10
            ENVIRONMENT "XDG_CONFIG_HOME=${CMAKE_CURRENT_BINARY_DIR}/isolated/${SCENARIO}/config;XDG_DATA_HOME=${CMAKE_CURRENT_BINARY_DIR}/isolated/${SCENARIO}/data;XDG_CACHE_HOME=${CMAKE_CURRENT_BINARY_DIR}/isolated/${SCENARIO}/cache")
    endforeach()
endif()
