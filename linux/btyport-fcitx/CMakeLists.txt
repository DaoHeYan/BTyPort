cmake_minimum_required(VERSION 3.12)
project(btyport-fcitx VERSION 1.0.0)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -fPIC")

# 讓 FCITX_INSTALL_* 用系統絕對路徑（/usr/lib/<arch>/fcitx5、/usr/share/fcitx5），
# 不隨 CMAKE_INSTALL_PREFIX 跑掉 → 打包進 deb 才會落在 fcitx5 真正會找的目錄。
# 必須是 CACHE 變數，Fcitx5UtilsConfig 才看得到（普通 set() 不行）。
set(FCITX_INSTALL_USE_FCITX_SYS_PATHS ON CACHE BOOL "install into system fcitx5 dirs" FORCE)

find_package(PkgConfig REQUIRED)
find_package(Fcitx5Core REQUIRED)
find_package(Fcitx5Utils REQUIRED)

# Fcitx5 提供的編譯器設定（與 Fcitx5 ABI 對齊）。
include("${FCITX_INSTALL_CMAKECONFIG_DIR}/Fcitx5Utils/Fcitx5CompilerSettings.cmake")

# 注入核心：SPP 直收 + passthrough engine。dbus 在 Fcitx5::Utils 內建，不用另外連。
add_library(btyport MODULE
    src/BTyPortEngine.cpp
    src/BTyPortSpp.cpp)
target_link_libraries(btyport PRIVATE Fcitx5::Core)
set_target_properties(btyport PROPERTIES PREFIX "")
install(TARGETS btyport DESTINATION "${FCITX_INSTALL_LIBDIR}/fcitx5")

# addon 註冊檔（OnDemand=False → fcitx 開機就載，背景 SPP 一直在）。
configure_file(src/btyport-addon.conf.in btyport-addon.conf)
install(FILES "${CMAKE_CURRENT_BINARY_DIR}/btyport-addon.conf"
        RENAME btyport.conf
        DESTINATION "${FCITX_INSTALL_PKGDATADIR}/addon")

# 輸入法註冊檔（讓「BTyPort」出現在輸入法清單，可切過去）。
configure_file(src/btyport.conf.in btyport.conf)
install(FILES "${CMAKE_CURRENT_BINARY_DIR}/btyport.conf"
        DESTINATION "${FCITX_INSTALL_PKGDATADIR}/inputmethod")

# --- 打包成 .deb（給其他電腦一行安裝，進系統目錄、零環境變數）---
# install 規則已指向系統路徑（FCITX_INSTALL_LIBDIR、PKGDATADIR），CPack 直接收進 deb。
set(CPACK_GENERATOR "DEB")
set(CPACK_PACKAGE_NAME "btyport-fcitx")
set(CPACK_PACKAGE_VERSION "${PROJECT_VERSION}")
set(CPACK_PACKAGE_CONTACT "DaoHeYan <280325641+DaoHeYan@users.noreply.github.com>")
set(CPACK_PACKAGE_DESCRIPTION_SUMMARY
    "Inject phone text over Bluetooth SPP into the focused window via Fcitx5")
# bluez：執行時要呼叫 org.bluez.ProfileManager1 註冊 SPP profile，乾淨機器沒裝會停用直收。
set(CPACK_DEBIAN_PACKAGE_DEPENDS "fcitx5, bluez")
# 與 IBus 版互斥：兩者都向 BlueZ 註冊同一個 SPP UUID(1101) 的 server profile，
# 同機共存時誰收到連線不確定。套件層強制擇一安裝。
set(CPACK_DEBIAN_PACKAGE_CONFLICTS "ibus-btyport")
# btyport.so 硬連 libFcitx5Core.so.7 / libFcitx5Utils.so.2（帶版本 soname）。光靠上面的
# meta 套件 fcitx5 不會釘住這些 lib 的 ABI 版本，搬到 fcitx5 ABI 不同的機器會「裝得起來
# 但 addon 載不進去」。開 SHLIBDEPS 讓 dpkg-shlibdeps 自動補上精確的 libfcitx5core7 (>= …)
# 之類相依，與上面的 DEPENDS 合併。
set(CPACK_DEBIAN_PACKAGE_SHLIBDEPS ON)
set(CPACK_DEBIAN_PACKAGE_SECTION "utils")
set(CPACK_DEBIAN_FILE_NAME DEB-DEFAULT)
include(CPack)

include(CTest)
if(BUILD_TESTING)
    add_subdirectory(tests)
endif()
