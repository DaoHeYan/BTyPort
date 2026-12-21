FROM ubuntu:24.04
RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
    build-essential cmake pkg-config dbus-daemon libfcitx5core-dev libfcitx5utils-dev \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /workspace
COPY linux/btyport-fcitx linux/btyport-fcitx
COPY protocol/fixtures protocol/fixtures
CMD ["sh", "-c", "cmake -S linux/btyport-fcitx -B /tmp/fcitx-build -DCMAKE_BUILD_TYPE=Debug -DBUILD_TESTING=ON && cmake --build /tmp/fcitx-build --parallel 2 && ctest --test-dir /tmp/fcitx-build --output-on-failure"]
